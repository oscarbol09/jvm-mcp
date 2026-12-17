package dev.jvmmcp.core.spring;

import dev.jvmmcp.core.util.SimpleJson;
import java.lang.System.Logger;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Lightweight HTTP client for reading Spring Boot Actuator endpoints (health, metrics, startup,
 * etc.). Supports basic and bearer authentication.
 */
public class ActuatorClient {

    private static final Logger LOGGER = System.getLogger(ActuatorClient.class.getName());

    public static final int MAX_BATCH_METRICS = 50;

    private static final long MAX_PAYLOAD_SIZE = 30L * 1024 * 1024; // 30MB

    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final String baseUrl;
    private final ActuatorAuth auth;
    private final HttpClient httpClient;
    private final HostResolver hostResolver;

    public ActuatorClient(String baseUrl, ActuatorAuth auth) {
        this.auth = auth == null ? ActuatorAuth.NONE : auth;
        this.hostResolver = InetAddress::getAllByName;
        this.baseUrl = normalizeBaseUrl(baseUrl, this.hostResolver);
        this.httpClient = buildHttpClient(this.auth);
    }

    public ActuatorClient(String baseUrl, ActuatorAuth auth, HttpClient httpClient) {
        this.auth = auth == null ? ActuatorAuth.NONE : auth;
        this.hostResolver = InetAddress::getAllByName;
        this.baseUrl = normalizeBaseUrl(baseUrl, this.hostResolver);
        this.httpClient = httpClient;
    }

    ActuatorClient(
            String baseUrl, ActuatorAuth auth, HttpClient httpClient, HostResolver hostResolver) {
        this.auth = auth == null ? ActuatorAuth.NONE : auth;
        this.hostResolver = Objects.requireNonNull(hostResolver, "hostResolver");
        this.baseUrl = normalizeBaseUrl(baseUrl, this.hostResolver);
        this.httpClient = httpClient;
    }

    /** Validates a base URL without creating an HTTP client or contacting the endpoint. */
    public static void validateBaseUrl(String url) {
        normalizeBaseUrl(url, InetAddress::getAllByName);
    }

    private static String normalizeBaseUrl(String url, HostResolver hostResolver) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("Actuator base URL must not be blank");
        }
        String trimmed = url.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            // The message of URI.create echoes the whole input, userinfo included.
            throw new IllegalArgumentException("Malformed Actuator base URL");
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException(
                    "SSRF Protection: URL scheme must be http or https (got: " + scheme + ")");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: UserInfo not permitted in Actuator base URL");
        }
        if (uri.getQuery() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Query parameters not permitted in Actuator base URL");
        }
        if (uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: URI fragments not permitted in Actuator base URL");
        }

        String host = uri.getHost();
        if (host == null) {
            throw new IllegalArgumentException("SSRF Protection: Malformed or missing host in URL");
        }

        if (uri.getPort() > 65535) {
            throw new IllegalArgumentException("Actuator URL port must not exceed 65535");
        }
        validateLoopbackTarget(host, hostResolver);
        return trimmed.replaceAll("/+$", "");
    }

    private static void validateLoopbackTarget(String host, HostResolver resolver) {
        validateLiteralOrLocalhostHost(host);
        validateLoopbackHost(host, resolver);
    }

    static void validateLiteralOrLocalhostHost(String host) {
        String cleanHost = stripBrackets(host);
        if (cleanHost.equalsIgnoreCase("localhost") || isIpLiteral(host, cleanHost)) {
            return;
        }
        throw new IllegalArgumentException(
                "SSRF Protection: Actuator URL host must be localhost or a literal loopback IP");
    }

    private static String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
    }

    private static boolean isIpLiteral(String host, String cleanHost) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return isIpv6Literal(cleanHost);
        }
        return isIpv4Literal(cleanHost);
    }

    private static boolean isIpv6Literal(String cleanHost) {
        int zoneIdx = cleanHost.indexOf('%');
        String addr = zoneIdx >= 0 ? cleanHost.substring(0, zoneIdx) : cleanHost;
        if (addr.indexOf(':') < 0) {
            return false;
        }
        for (int i = 0; i < addr.length(); i++) {
            char c = addr.charAt(i);
            boolean hex =
                    (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex && c != ':' && c != '.') {
                return false;
            }
        }
        return true;
    }

    private static boolean isIpv4Literal(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            if (part.length() > 1 && part.charAt(0) == '0') {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    public static void validateLoopbackHost(String host) {
        validateLoopbackHost(host, InetAddress::getAllByName);
    }

    static void validateLoopbackHost(String host, HostResolver resolver) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("SSRF Protection: Host cannot be empty");
        }
        if (resolver == null) {
            throw new IllegalArgumentException("SSRF Protection: Host resolver cannot be null");
        }

        String cleanHost = stripBrackets(host);

        // An empty hostname can resolve to loopback in InetAddress.
        if (cleanHost.isBlank()) {
            throw new IllegalArgumentException("SSRF Protection: Host cannot be empty");
        }

        final InetAddress[] addresses;
        try {
            addresses = resolver.resolve(cleanHost);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Unable to resolve host '" + host + "': " + e.getMessage(), e);
        }

        if (addresses == null || addresses.length == 0) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Host resolved to no addresses: " + host);
        }

        for (InetAddress address : addresses) {
            if (address == null || !address.isLoopbackAddress()) {
                String resolvedAddress = address == null ? "<null>" : address.getHostAddress();
                throw new IllegalArgumentException(
                        "SSRF Protection: Resolved address "
                                + resolvedAddress
                                + " for host '"
                                + host
                                + "' is not a loopback address");
            }
        }
    }

    private static HttpClient buildHttpClient(ActuatorAuth auth) {
        HttpClient.Builder builder =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(3000))
                        .followRedirects(HttpClient.Redirect.NEVER);
        if (auth.insecure()) {
            LOGGER.log(
                    Logger.Level.WARNING,
                    "Insecure TLS mode enabled for Actuator. Server certificate verification is disabled.");
            builder.sslContext(ActuatorTlsSupport.trustAllSslContext());
        }
        return builder.build();
    }

    private HttpRequest.Builder newRequest(String url) {
        URI uri = URI.create(url);
        String scheme = uri.getScheme();

        if (scheme == null
                || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("SSRF Protection: URL scheme must be http or https");
        }

        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("SSRF Protection: UserInfo not permitted");
        }

        String host = uri.getHost();
        if (host == null) {
            throw new IllegalArgumentException("SSRF Protection: Missing host in request URL");
        }

        // Revalidate all resolved addresses immediately before building the request.
        validateLoopbackTarget(host, hostResolver);

        HttpRequest.Builder builder =
                HttpRequest.newBuilder()
                        .uri(uri)
                        .timeout(Duration.ofSeconds(5))
                        .header("Accept", "application/json")
                        .header("Accept-Encoding", "gzip, deflate");
        auth.authorizationHeader().ifPresent(value -> builder.header("Authorization", value));
        return builder;
    }

    /**
     * Fetches the specified actuator endpoint.
     *
     * @param endpoint The path relative to the base URL, or starting with /actuator (e.g.,
     *     "/actuator/health", "/actuator/metrics")
     * @return The raw JSON response from the endpoint.
     * @throws RuntimeException if the endpoint is unreachable or returns a non-200/503 status code.
     */
    public String fetchEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("Endpoint cannot be null or empty");
        }
        String targetPath = endpoint.startsWith("/") ? endpoint : "/" + endpoint;
        if (targetPath.contains("..") || targetPath.contains("\\")) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Path traversal sequences are prohibited in endpoint: "
                            + endpoint);
        }
        URI baseUri = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        String relativePath = targetPath.replaceFirst("^/+", "");
        if (baseUri.getRawPath().endsWith("/actuator/") && relativePath.startsWith("actuator/")) {
            relativePath = "./" + relativePath.substring("actuator/".length());
        }
        URI relativeUri = URI.create(relativePath);
        if (relativeUri.isAbsolute() || relativeUri.getRawAuthority() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Absolute URIs are not permitted in endpoint paths");
        }
        if (relativeUri.getRawFragment() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: URI fragments not permitted in endpoint path");
        }
        String decodedPath = relativeUri.getPath();
        if (decodedPath == null || decodedPath.contains("..") || decodedPath.contains("\\")) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Path traversal sequences are prohibited in endpoint: "
                            + endpoint);
        }
        URI resolvedUri = baseUri.resolve(relativeUri.normalize()).normalize();
        String basePath = baseUri.normalize().getRawPath();
        String resolvedPath = resolvedUri.getRawPath();
        if (basePath == null
                || resolvedPath == null
                || !resolvedPath.startsWith(basePath)
                || !Objects.equals(resolvedUri.getScheme(), baseUri.getScheme())
                || !Objects.equals(resolvedUri.getHost(), baseUri.getHost())
                || resolvedUri.getPort() != baseUri.getPort()) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Endpoint resolution deviated from base URL");
        }
        String targetUrl = resolvedUri.toString();

        try {
            HttpRequest request = newRequest(targetUrl).GET().build();
            HttpResponse<String> response =
                    HttpPayloadHandlers.sendWithDeadline(
                            httpClient,
                            request,
                            HttpPayloadHandlers.limitingStringHandler(MAX_PAYLOAD_SIZE));

            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return response.body() != null ? response.body() : "{}";
            }
            // If it's a 503 from /actuator/health, Spring Boot returns 503 with the payload
            // indicating DOWN
            if (response.statusCode() == 503 && targetPath.contains("/health")) {
                return response.body() != null ? response.body() : "{}";
            }
            throw handleSemanticError(response.statusCode(), targetUrl);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while fetching " + targetUrl, e);
        } catch (Exception e) {
            if (e instanceof RuntimeException re) throw re;
            throw new RuntimeException(
                    "Error connecting to " + targetUrl + ": " + e.getMessage(), e);
        }
    }

    private RuntimeException handleSemanticError(int statusCode, String targetUrl) {
        return switch (statusCode) {
            case 401 ->
                    new RuntimeException(
                            "HTTP 401 Unauthorized: Authentication is required to access '"
                                    + targetUrl
                                    + "'. Please provide valid credentials (e.g., Basic/Bearer) or adjust your SecurityFilterChain to permit access.");
            case 403 ->
                    new RuntimeException(
                            "HTTP 403 Forbidden: You do not have permission to view '"
                                    + targetUrl
                                    + "'. Ensure your user has the required roles mapped in Spring Security.");
            case 404 ->
                    new RuntimeException(
                            "HTTP 404 Not Found: Actuator endpoint '"
                                    + targetUrl
                                    + "' not found. Ensure it is enabled via 'management.endpoint.<id>.enabled=true' and exposed over HTTP via 'management.endpoints.web.exposure.include'. Verify 'management.endpoints.web.base-path' (default is /actuator).");
            case 503 ->
                    new RuntimeException(
                            "HTTP 503 Service Unavailable: Gateway or service at '"
                                    + targetUrl
                                    + "' is temporarily offline.");
            default ->
                    new RuntimeException("Failed to fetch " + targetUrl + " - HTTP " + statusCode);
        };
    }

    public String getHealth() {
        return fetchEndpoint("/actuator/health");
    }

    private String metricsPath() {
        return URI.create(baseUrl).getRawPath().endsWith("/actuator")
                ? "/metrics"
                : "/actuator/metrics";
    }

    public String getMetrics() {
        return fetchEndpoint(metricsPath());
    }

    public String getMetric(String metricName) {
        return fetchEndpoint(metricsPath() + "/" + encodeMetricName(metricName));
    }

    private static String encodeMetricName(String metricName) {
        if (metricName == null || metricName.isBlank()) {
            throw new IllegalArgumentException("Metric name cannot be null or blank");
        }

        String normalizedName = metricName.trim();
        if (normalizedName.equals(".")
                || normalizedName.equals("..")
                || normalizedName.contains("/")
                || normalizedName.contains("\\")) {
            throw new IllegalArgumentException("SSRF Protection: Invalid metric name");
        }

        return URLEncoder.encode(normalizedName, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private record EncodedMetricName(String name, String encodedName) {}

    private record MetricBatchTask(
            String name,
            CompletableFuture<HttpResponse<String>> httpFuture,
            CompletableFuture<String> resultFuture) {}

    public String getMetricsBatch(List<String> metricNames) {
        return getMetricsBatch(metricNames, Duration.ofSeconds(10));
    }

    String getMetricsBatch(List<String> metricNames, Duration timeout) {
        return getMetricsBatch(metricNames, timeout, MAX_PAYLOAD_SIZE);
    }

    String getMetricsBatch(List<String> metricNames, Duration timeout, long maxBatchBytes) {
        if (metricNames == null || metricNames.isEmpty()) {
            return getMetrics();
        }
        if (metricNames.size() > MAX_BATCH_METRICS) {
            throw new IllegalArgumentException(
                    "Too many metrics requested in batch: "
                            + metricNames.size()
                            + " (max "
                            + MAX_BATCH_METRICS
                            + ")");
        }

        Duration effectiveTimeout =
                (timeout == null || timeout.isNegative() || timeout.isZero())
                        ? Duration.ofSeconds(10)
                        : timeout;
        long timeoutMillis = Math.max(1L, effectiveTimeout.toMillis());

        List<EncodedMetricName> encodedNames =
                metricNames.stream()
                        .map(name -> name == null ? null : name.trim())
                        .distinct()
                        .map(name -> new EncodedMetricName(name, encodeMetricName(name)))
                        .toList();

        // Bound concurrent decompression as well as the final JSON envelope.
        long perMetricBytes = maxBatchBytes / encodedNames.size();
        List<MetricBatchTask> tasks =
                encodedNames.stream()
                        .map(metric -> startMetricRequest(metric, perMetricBytes))
                        .toList();

        CompletableFuture<?>[] resultFutures =
                tasks.stream().map(MetricBatchTask::resultFuture).toArray(CompletableFuture[]::new);

        CompletableFuture<Void> allFutures =
                CompletableFuture.allOf(resultFutures)
                        .orTimeout(timeoutMillis, TimeUnit.MILLISECONDS);

        try {
            allFutures.join();
        } catch (Exception ex) {
            if (ex.getCause() instanceof InterruptedException
                    || Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
            }
            LOGGER.log(
                    Logger.Level.WARNING,
                    "Batch metrics operation timed out: {0}",
                    ex.getMessage());
        }

        cancelPendingTasks(tasks);

        StringBuilder batch = new StringBuilder("{");
        long bytes = 2; // opening and closing braces
        for (MetricBatchTask task : tasks) {
            String result = collectMetricResult(task);
            String separator = batch.length() == 1 ? "" : ", ";
            bytes += separator.length() + result.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > maxBatchBytes) {
                return "{\"error\":\"Metric batch too large\"}";
            }
            batch.append(separator).append(result);
        }
        return batch.append('}').toString();
    }

    private MetricBatchTask startMetricRequest(EncodedMetricName metric, long perMetricBytes) {
        String name = metric.name();
        String targetUrl = baseUrl + metricsPath() + "/" + metric.encodedName();
        HttpRequest request = newRequest(targetUrl).GET().build();

        CompletableFuture<HttpResponse<String>> httpFuture =
                httpClient.sendAsync(
                        request, HttpPayloadHandlers.limitingStringHandler(perMetricBytes));

        CompletableFuture<String> resultFuture =
                httpFuture
                        .thenApply(response -> formatMetricResponse(name, response))
                        .exceptionally(ex -> mapMetricException(name, ex));

        return new MetricBatchTask(name, httpFuture, resultFuture);
    }

    private static String formatMetricResponse(String name, HttpResponse<String> response) {
        String jsonKey = SimpleJson.toJson(name);
        if (response.statusCode() == 200) {
            String body = response.body();
            return jsonKey + ": " + (body == null || body.isBlank() ? "null" : body);
        }
        if (response.statusCode() == 404) {
            return jsonKey + ": null";
        }
        return jsonKey + ": {\"error\": \"HTTP " + response.statusCode() + "\"}";
    }

    private static String mapMetricException(String name, Throwable ex) {
        Throwable cause = ex instanceof CompletionException ? ex.getCause() : ex;
        if (cause instanceof CancellationException
                || cause instanceof TimeoutException
                || cause instanceof HttpTimeoutException) {
            return SimpleJson.toJson(name) + ": {\"error\": \"Request timed out\"}";
        }
        LOGGER.log(Logger.Level.WARNING, "Failed to fetch metric {0}: {1}", name, ex.getMessage());
        return SimpleJson.toJson(name) + ": {\"error\": \"Failed to fetch\"}";
    }

    private static void cancelPendingTasks(List<MetricBatchTask> tasks) {
        for (MetricBatchTask task : tasks) {
            if (!task.resultFuture.isDone()) {
                task.resultFuture.complete(
                        SimpleJson.toJson(task.name) + ": {\"error\": \"Request timed out\"}");
                try {
                    task.httpFuture.cancel(true);
                } catch (Exception e) {
                    LOGGER.log(
                            Logger.Level.DEBUG,
                            "Failed to cancel timed-out metric request for {0}: {1}",
                            task.name,
                            e.getMessage());
                }
            }
        }
    }

    private static String collectMetricResult(MetricBatchTask task) {
        try {
            return task.resultFuture.getNow(
                    SimpleJson.toJson(task.name) + ": {\"error\": \"Request timed out\"}");
        } catch (Exception e) {
            LOGGER.log(
                    Logger.Level.DEBUG,
                    "Failed to collect metric result for {0}: {1}",
                    task.name,
                    e.getMessage());
            return SimpleJson.toJson(task.name) + ": {\"error\": \"Failed to fetch\"}";
        }
    }

    public String getStartup() {
        return fetchEndpoint("/actuator/startup");
    }
}
