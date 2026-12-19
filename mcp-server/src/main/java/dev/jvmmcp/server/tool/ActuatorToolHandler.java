package dev.jvmmcp.server.tool;

import dev.jvmmcp.core.spring.ActuatorAuth;
import dev.jvmmcp.core.spring.ActuatorClient;
import java.lang.System.Logger;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Handles Spring Boot Actuator tools: get_actuator_health, get_actuator_metrics,
 * get_actuator_startup.
 */
public class ActuatorToolHandler implements ToolHandler {

    @FunctionalInterface
    public interface ActuatorClientFactory {
        ActuatorClient create(String url, ActuatorAuth auth);
    }

    private static final Logger LOGGER = System.getLogger(ActuatorToolHandler.class.getName());

    private final ActuatorClientFactory clientFactory;
    private final Function<String, String> envProvider;
    private final String defaultUrl;
    private final boolean requireConfiguredUrlForEnvAuth;
    private final AtomicBoolean warnedUnboundEnvAuth = new AtomicBoolean();

    public ActuatorToolHandler() {
        this(ActuatorClient::new, System::getenv);
    }

    public ActuatorToolHandler(String defaultUrl) {
        this(ActuatorClient::new, System::getenv, defaultUrl);
    }

    public ActuatorToolHandler(ActuatorClientFactory clientFactory) {
        this(clientFactory, System::getenv);
    }

    public ActuatorToolHandler(
            ActuatorClientFactory clientFactory, Function<String, String> envProvider) {
        this(clientFactory, envProvider, null);
    }

    public ActuatorToolHandler(
            ActuatorClientFactory clientFactory,
            Function<String, String> envProvider,
            String defaultUrl) {
        this(clientFactory, envProvider, defaultUrl, false);
    }

    public ActuatorToolHandler(
            ActuatorClientFactory clientFactory,
            Function<String, String> envProvider,
            String defaultUrl,
            boolean requireConfiguredUrlForEnvAuth) {
        this.clientFactory = clientFactory;
        this.envProvider = envProvider;
        this.defaultUrl = defaultUrl;
        this.requireConfiguredUrlForEnvAuth = requireConfiguredUrlForEnvAuth;
    }

    private List<String> requiredUrlArguments() {
        return defaultUrl == null || defaultUrl.isBlank() ? List.of("url") : List.of();
    }

    private Map<String, Object> urlSchema() {
        if (defaultUrl != null && !defaultUrl.isBlank()) {
            return Map.of(
                    "type", "string",
                    "description", "Actuator Base URL (e.g. http://localhost:8080)",
                    "default", defaultUrl);
        }
        return Map.of(
                "type", "string",
                "description", "Actuator Base URL (e.g. http://localhost:8080)");
    }

    @Override
    public List<String> toolNames() {
        return List.of("get_actuator_health", "get_actuator_metrics", "get_actuator_startup");
    }

    @Override
    public List<Map<String, Object>> toolDefinitions() {
        return List.of(
                Map.of(
                        "name",
                        "get_actuator_health",
                        "title",
                        "Get Actuator Health",
                        "annotations",
                        Map.of("readOnlyHint", true, "openWorldHint", true),
                        "description",
                        "Fetches Spring Boot Actuator /health endpoint",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of("url", urlSchema()),
                                "required",
                                requiredUrlArguments())),
                Map.of(
                        "name",
                        "get_actuator_metrics",
                        "title",
                        "Get Actuator Metrics",
                        "annotations",
                        Map.of("readOnlyHint", true, "openWorldHint", true),
                        "description",
                        "Fetches Spring Boot Actuator /metrics endpoint. Optionally pass metrics to get specific metric(s).",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of(
                                        "url", urlSchema(),
                                        "metrics",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "description",
                                                        "Optional comma-separated list of metric names, max 50 (e.g. jvm.memory.used,jvm.threads.live)")),
                                "required",
                                requiredUrlArguments())),
                Map.of(
                        "name",
                        "get_actuator_startup",
                        "title",
                        "Get Actuator Startup",
                        "annotations",
                        Map.of("readOnlyHint", true, "openWorldHint", true),
                        "description",
                        "Fetches Spring Boot Actuator /startup endpoint",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of("url", urlSchema()),
                                "required",
                                requiredUrlArguments())));
    }

    @Override
    public Map<String, Object> execute(String toolName, Map<String, Object> args) throws Exception {
        String explicitUrl = ToolArgs.getStringArg(args, "url", false);
        boolean hasDefaultUrl = defaultUrl != null && !defaultUrl.isBlank();
        String url = (explicitUrl == null || explicitUrl.isBlank()) ? defaultUrl : explicitUrl;

        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("Missing required argument: url");
        }

        ActuatorAuth auth = resolveAuth(hasDefaultUrl);
        if (hasDefaultUrl && auth.hasCredentials() && !sameOrigin(defaultUrl, url)) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Configured Actuator credentials can only be used with the configured --actuator origin");
        }

        List<Map<String, Object>> content = new ArrayList<>();

        try (ActuatorClient client = clientFactory.create(url, auth)) {
            if ("get_actuator_health".equals(toolName)) {
                content.add(Map.of("type", "text", "text", client.getHealth()));
            } else if ("get_actuator_metrics".equals(toolName)) {
                String metricsParam = ToolArgs.getStringArg(args, "metrics", false);
                if (metricsParam != null && !metricsParam.isBlank()) {
                    if (metricsParam.contains(",")) {
                        List<String> metricList =
                                Arrays.stream(metricsParam.split(","))
                                        .map(String::trim)
                                        .filter(s -> !s.isEmpty())
                                        .toList();
                        content.add(
                                Map.of("type", "text", "text", client.getMetricsBatch(metricList)));
                    } else {
                        content.add(
                                Map.of(
                                        "type",
                                        "text",
                                        "text",
                                        client.getMetric(metricsParam.trim())));
                    }
                } else {
                    content.add(Map.of("type", "text", "text", client.getMetrics()));
                }
            } else if ("get_actuator_startup".equals(toolName)) {
                content.add(Map.of("type", "text", "text", client.getStartup()));
            } else {
                throw new IllegalArgumentException("Unknown actuator tool: " + toolName);
            }
        }

        return Map.of("content", content);
    }

    private ActuatorAuth resolveAuth(boolean hasDefaultUrl) {
        String user = envProvider.apply("ACTUATOR_USER");
        String password = envProvider.apply("ACTUATOR_PASSWORD");
        String token = envProvider.apply("ACTUATOR_TOKEN");
        boolean insecure = "true".equalsIgnoreCase(envProvider.apply("ACTUATOR_INSECURE"));

        if (requireConfiguredUrlForEnvAuth && !hasDefaultUrl) {
            boolean hasAnyEnvAuth =
                    notBlank(user) || (password != null && !password.isEmpty()) || notBlank(token);
            if (hasAnyEnvAuth && warnedUnboundEnvAuth.compareAndSet(false, true)) {
                LOGGER.log(
                        Logger.Level.WARNING,
                        "Ignoring ACTUATOR_* environment credentials because --actuator is not configured.");
            }
            return ActuatorAuth.NONE;
        }

        ActuatorAuth auth = new ActuatorAuth(user, password, token, insecure);
        auth.validate()
                .ifPresent(
                        error -> {
                            throw new IllegalArgumentException(error);
                        });
        return auth;
    }

    private static boolean sameOrigin(String firstUrl, String secondUrl) {
        URI first = parseOriginUri(firstUrl);
        URI second = parseOriginUri(secondUrl);
        String firstScheme = first.getScheme().toLowerCase(Locale.ROOT);
        String secondScheme = second.getScheme().toLowerCase(Locale.ROOT);
        return firstScheme.equals(secondScheme)
                && first.getHost().equalsIgnoreCase(second.getHost())
                && effectivePort(first, firstScheme) == effectivePort(second, secondScheme);
    }

    private static URI parseOriginUri(String url) {
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("SSRF Protection: Malformed Actuator URL");
        }
        if (uri.getScheme() == null || uri.getHost() == null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Malformed or missing scheme/host in Actuator URL");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: UserInfo not permitted in Actuator URL");
        }
        return uri;
    }

    private static int effectivePort(URI uri, String lowerScheme) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equals(lowerScheme) ? 443 : 80;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
