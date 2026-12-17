package dev.jvmmcp.core.spring;

import com.sun.tools.attach.VirtualMachine;
import dev.jvmmcp.core.util.SimpleJson;
import java.lang.System.Logger;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ActuatorProbe {

    private static final Logger LOGGER = System.getLogger(ActuatorProbe.class.getName());

    private static final long MAX_PAYLOAD_SIZE = 30L * 1024 * 1024;

    private static final Pattern COMMAND_LINE_PORT =
            Pattern.compile("(?:^|\\s)(?:--|-D)(management\\.server\\.port|server\\.port)=(\\S+)");

    private final HttpClient httpClient;
    private final ActuatorAuth auth;

    public ActuatorProbe() {
        this(ActuatorAuth.NONE);
    }

    public ActuatorProbe(ActuatorAuth auth) {
        this.auth = auth == null ? ActuatorAuth.NONE : auth;
        this.httpClient = buildHttpClient(this.auth);
    }

    public ActuatorProbe(HttpClient httpClient) {
        this(httpClient, ActuatorAuth.NONE);
    }

    public ActuatorProbe(HttpClient httpClient, ActuatorAuth auth) {
        this.httpClient = httpClient;
        this.auth = auth == null ? ActuatorAuth.NONE : auth;
    }

    private static HttpClient buildHttpClient(ActuatorAuth auth) {
        HttpClient.Builder builder =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(1500))
                        .followRedirects(HttpClient.Redirect.NEVER);

        if (auth.insecure()) {
            builder.sslContext(ActuatorTlsSupport.trustAllSslContext());
        }

        return builder.build();
    }

    private HttpRequest.Builder newRequest(String urlStr, Duration timeout, boolean sendAuth) {
        URI originalUri = validateUrl(urlStr);
        HttpRequest.Builder builder =
                HttpRequest.newBuilder()
                        .uri(originalUri)
                        .timeout(timeout)
                        .header("Accept", "application/json")
                        .header("Accept-Encoding", "gzip, deflate");

        if (sendAuth) {
            auth.authorizationHeader().ifPresent(value -> builder.header("Authorization", value));
        }

        return builder;
    }

    private static URI validateUrl(String url) {
        String trimmed = trimBaseUrl(url);
        final URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            // URI parsing exceptions include the input, which may contain credentials.
            throw new IllegalArgumentException("SSRF Protection: Malformed Actuator URL");
        }

        String scheme = uri.getScheme();
        if (scheme == null
                || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("SSRF Protection: URL scheme must be http or https");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: UserInfo not permitted in Actuator URL");
        }
        if (uri.getQuery() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Query parameters not permitted in Actuator URL");
        }
        if (uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: URI fragments not permitted in Actuator URL");
        }
        String host = uri.getHost();
        if (host == null) {
            throw new IllegalArgumentException("SSRF Protection: Malformed or missing host in URL");
        }
        ActuatorClient.validateLiteralOrLocalhostHost(host);
        ActuatorClient.validateLoopbackHost(host);
        return uri;
    }

    private static String trimBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Actuator URL cannot be null or blank");
        }
        return baseUrl.trim();
    }

    public Optional<ProbeResult> probe(VirtualMachine vm) {
        if (vm == null) {
            return Optional.empty();
        }

        Map<Integer, CandidatePort> candidatePorts = extractCandidatePorts(vm);

        for (Map.Entry<Integer, CandidatePort> entry : candidatePorts.entrySet()) {
            int port = entry.getKey();
            CandidatePort candidate = entry.getValue();
            Optional<ProbeHit> hit =
                    probePortInternal(port, candidate.preferHttps(), candidate.explicit(), true);

            if (hit.isPresent()) {
                return Optional.of(
                        new ProbeResult(
                                hit.get().scheme() + "://127.0.0.1:" + port + hit.get().path(),
                                hit.get().body()));
            }
        }

        return Optional.empty();
    }

    public Optional<String> probePort(int port) {
        return probePortInternal(port, false, true, false).map(ProbeHit::body);
    }

    private Optional<ProbeHit> probePortInternal(
            int port, boolean preferHttps, boolean allowAuth, boolean challengeAuthFirst) {
        String[] candidatePaths = {"/actuator/beans", "/beans"};
        List<String> schemes = preferHttps ? List.of("https", "http") : List.of("http", "https");

        for (String scheme : schemes) {
            for (String path : candidatePaths) {
                String url = scheme + "://127.0.0.1:" + port + path;

                try {
                    boolean sendAuth = allowAuth && !challengeAuthFirst;
                    HttpRequest request =
                            newRequest(url, Duration.ofMillis(1500), sendAuth).GET().build();
                    HttpResponse<String> response =
                            HttpPayloadHandlers.sendWithDeadline(
                                    httpClient,
                                    request,
                                    HttpPayloadHandlers.limitingStringHandler(MAX_PAYLOAD_SIZE));

                    if (allowAuth
                            && challengeAuthFirst
                            && auth.hasCredentials()
                            && (response.statusCode() == 401 || response.statusCode() == 403)) {
                        HttpRequest authRequest =
                                newRequest(url, Duration.ofMillis(1500), true).GET().build();
                        response =
                                HttpPayloadHandlers.sendWithDeadline(
                                        httpClient,
                                        authRequest,
                                        HttpPayloadHandlers.limitingStringHandler(
                                                MAX_PAYLOAD_SIZE));
                    }

                    if (response.statusCode() == 200
                            && response.body() != null
                            && isBeansPayload(response.body())) {
                        return Optional.of(new ProbeHit(scheme, path, response.body()));
                    }
                } catch (ConnectException e) {
                    return Optional.empty();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                } catch (Exception e) {
                    LOGGER.log(
                            Logger.Level.DEBUG,
                            "Probe attempt failed for {0}: {1}",
                            url,
                            e.getMessage());
                }
            }
        }

        return Optional.empty();
    }

    private static boolean isBeansPayload(String body) {
        if (!body.stripLeading().startsWith("{")) {
            return false;
        }
        Map<String, Object> root = SimpleJson.parseObject(body);
        if (root.get("contexts") instanceof Map<?, ?> contexts) {
            return contexts.values().stream()
                    .anyMatch(
                            context ->
                                    context instanceof Map<?, ?> data
                                            && data.get("beans") instanceof Map<?, ?>);
        }
        return root.get("beans") instanceof Map<?, ?>;
    }

    /**
     * Fetches beans from an explicit loopback HTTP(S) URL, trying the standard endpoint paths.
     *
     * @return the response body, or empty when no candidate endpoint is reachable
     * @throws IllegalArgumentException if the URL is malformed or rejected by SSRF validation
     */
    public Optional<String> fetchFromUrl(String baseUrl) {
        // Validate before modifying the URL so normalization cannot hide forbidden components.
        validateUrl(baseUrl);
        for (String targetUrl : candidateBeansUrls(baseUrl)) {
            HttpRequest request = newRequest(targetUrl, Duration.ofSeconds(3), true).GET().build();
            try {
                HttpResponse<String> response =
                        HttpPayloadHandlers.sendWithDeadline(
                                httpClient,
                                request,
                                HttpPayloadHandlers.limitingStringHandler(MAX_PAYLOAD_SIZE));

                if (response.statusCode() == 200 && response.body() != null) {
                    return Optional.of(response.body());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (Exception e) {
                LOGGER.log(
                        Logger.Level.DEBUG,
                        "Fetch attempt failed for {0}: {1}",
                        targetUrl,
                        e.getMessage());
            }
        }

        return Optional.empty();
    }

    static List<String> candidateBeansUrls(String baseUrl) {
        String base = trimBaseUrl(baseUrl).replaceAll("/+$", "");

        if (base.endsWith("/beans")) {
            return List.of(base);
        }

        if (base.endsWith("/actuator")) {
            return List.of(base + "/beans");
        }

        return List.of(base + "/actuator/beans", base + "/beans");
    }

    static String commandLineProperty(String command, String property) {
        if (command == null || command.isBlank()) {
            return null;
        }

        Pattern pattern =
                Pattern.compile("(?:^|\\s)(?:--|-D)" + Pattern.quote(property) + "=(\\S+)");
        Matcher matcher = pattern.matcher(command);
        String value = null;

        while (matcher.find()) {
            value = matcher.group(1);
        }

        return value;
    }

    private Map<Integer, CandidatePort> extractCandidatePorts(VirtualMachine vm) {
        Map<Integer, CandidatePort> ports = new LinkedHashMap<>();

        try {
            Properties sysProps = vm.getSystemProperties();
            Properties agentProps = vm.getAgentProperties();

            if (sysProps == null) {
                sysProps = new Properties();
            }

            if (agentProps == null) {
                agentProps = new Properties();
            }

            String command = sysProps.getProperty("sun.java.command");

            String serverSslValue = commandLineProperty(command, "server.ssl.enabled");
            if (serverSslValue == null) {
                serverSslValue = sysProps.getProperty("server.ssl.enabled");
            }
            boolean serverSsl = isTrue(serverSslValue);

            String mgmtSslValue = commandLineProperty(command, "management.server.ssl.enabled");
            if (mgmtSslValue == null) {
                mgmtSslValue = sysProps.getProperty("management.server.ssl.enabled");
            }
            boolean mgmtSsl = mgmtSslValue != null ? isTrue(mgmtSslValue) : serverSsl;

            addPortFromProperty(ports, sysProps.getProperty("management.server.port"), mgmtSsl);
            addPortFromProperty(ports, sysProps.getProperty("server.port"), serverSsl);
            addPortFromProperty(ports, sysProps.getProperty("local.management.port"), mgmtSsl);
            addPortFromProperty(ports, sysProps.getProperty("local.server.port"), serverSsl);
            addPortFromProperty(ports, agentProps.getProperty("management.server.port"), mgmtSsl);
            addPortFromProperty(ports, agentProps.getProperty("server.port"), serverSsl);

            addCommandLinePorts(ports, command, mgmtSsl, serverSsl);
        } catch (Exception e) {
            LOGGER.log(
                    Logger.Level.DEBUG,
                    "Failed to inspect VM properties for Actuator ports: {0}",
                    e.getMessage());
        }

        ports.putIfAbsent(8080, new CandidatePort(false, false));
        ports.putIfAbsent(8081, new CandidatePort(false, false));
        ports.putIfAbsent(9090, new CandidatePort(false, false));

        return ports;
    }

    private void addCommandLinePorts(
            Map<Integer, CandidatePort> ports, String command, boolean mgmtSsl, boolean serverSsl) {
        if (command == null || command.isBlank()) {
            return;
        }

        List<String> management = new ArrayList<>();
        List<String> server = new ArrayList<>();
        Matcher matcher = COMMAND_LINE_PORT.matcher(command);

        while (matcher.find()) {
            if (matcher.group(1).startsWith("management")) {
                management.add(matcher.group(2));
            } else {
                server.add(matcher.group(2));
            }
        }

        for (String port : management) {
            addPortFromProperty(ports, port, mgmtSsl);
        }

        for (String port : server) {
            addPortFromProperty(ports, port, serverSsl);
        }
    }

    static List<String> portsFromCommandLine(String command) {
        if (command == null) {
            return List.of();
        }

        List<String> management = new ArrayList<>();
        List<String> server = new ArrayList<>();
        Matcher matcher = COMMAND_LINE_PORT.matcher(command);

        while (matcher.find()) {
            if (matcher.group(1).startsWith("management")) {
                management.add(matcher.group(2));
            } else {
                server.add(matcher.group(2));
            }
        }

        management.addAll(server);
        return management;
    }

    private void addPortFromProperty(
            Map<Integer, CandidatePort> ports, String portStr, boolean sslHint) {
        if (portStr != null && !portStr.isBlank()) {
            try {
                int port = Integer.parseInt(portStr.trim());
                if (port > 0 && port <= 65535) {
                    ports.merge(
                            port,
                            new CandidatePort(sslHint, true),
                            (existing, added) ->
                                    new CandidatePort(
                                            existing.preferHttps() || added.preferHttps(),
                                            existing.explicit() || added.explicit()));
                }
            } catch (NumberFormatException e) {
                LOGGER.log(
                        Logger.Level.DEBUG,
                        "Ignoring non-numeric Actuator port property: {0}",
                        portStr);
            }
        }
    }

    private static boolean isTrue(String value) {
        return value != null && Boolean.parseBoolean(value.trim());
    }

    public record ProbeResult(String url, String rawJson) {}

    private record CandidatePort(boolean preferHttps, boolean explicit) {}

    private record ProbeHit(String scheme, String path, String body) {}
}
