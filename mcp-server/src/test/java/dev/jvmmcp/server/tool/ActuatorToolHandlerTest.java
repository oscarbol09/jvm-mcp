package dev.jvmmcp.server.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.jvmmcp.core.spring.ActuatorAuth;
import dev.jvmmcp.core.spring.ActuatorClient;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ActuatorToolHandlerTest {

    @Mock private ActuatorClient mockClient;

    @Test
    @DisplayName("toolNames and toolDefinitions return all 3 Actuator tools")
    void testToolNamesAndDefinitions() {
        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient);

        assertThat(handler.toolNames())
                .containsExactlyInAnyOrder(
                        "get_actuator_health", "get_actuator_metrics", "get_actuator_startup");
        assertThat(handler.toolDefinitions()).hasSize(3);
    }

    @Test
    @DisplayName("metrics tool description documents the actual metrics parameter")
    void testMetricsToolDescription() {
        Map<String, Object> definition =
                handlerToolDefinition(new ActuatorToolHandler((url, auth) -> mockClient));
        assertThat(definition.get("description").toString())
                .contains("metrics")
                .doesNotContain("metricName");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> handlerToolDefinition(ActuatorToolHandler handler) {
        return handler.toolDefinitions().stream()
                .filter(definition -> "get_actuator_metrics".equals(definition.get("name")))
                .findFirst()
                .orElseThrow();
    }

    @Test
    @DisplayName("execute throws on missing url")
    void testMissingUrl() {
        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient);

        assertThatThrownBy(() -> handler.execute("get_actuator_health", Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Missing required argument: url");
    }

    @Test
    @DisplayName("execute throws when auth configuration is invalid")
    void testInvalidAuth() {
        Map<String, String> env = Map.of("ACTUATOR_USER", "admin");
        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient, env::get);

        assertThatThrownBy(
                        () ->
                                handler.execute(
                                        "get_actuator_health",
                                        Map.of("url", "http://localhost:8080")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Username and password must be provided together");
    }

    @Test
    @DisplayName("blank bearer token does not prevent Basic authentication")
    void testBlankBearerTokenFallsBackToBasicAuth() throws Exception {
        Map<String, String> env =
                Map.of(
                        "ACTUATOR_USER", "admin",
                        "ACTUATOR_PASSWORD", "secret",
                        "ACTUATOR_TOKEN", "");
        ActuatorToolHandler handler =
                new ActuatorToolHandler(
                        (url, auth) -> {
                            assertThat(auth.user()).isEqualTo("admin");
                            assertThat(auth.password()).isEqualTo("secret");
                            assertThat(auth.bearerToken()).isEmpty();
                            assertThat(auth.authorizationHeader())
                                    .hasValueSatisfying(
                                            value -> assertThat(value).startsWith("Basic "));
                            return mockClient;
                        },
                        env::get);

        when(mockClient.getHealth()).thenReturn("{\"status\":\"UP\"}");

        handler.execute("get_actuator_health", Map.of("url", "http://localhost:8080"));
    }

    @Test
    @DisplayName("bearer token and Basic credentials cannot be configured together")
    void testConflictingAuthCredentialsAreRejected() {
        Map<String, String> env =
                Map.of(
                        "ACTUATOR_USER", "admin",
                        "ACTUATOR_PASSWORD", "secret",
                        "ACTUATOR_TOKEN", "token");
        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient, env::get);

        assertThatThrownBy(
                        () ->
                                handler.execute(
                                        "get_actuator_health",
                                        Map.of("url", "http://localhost:8080")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(
                        "Use either bearer token or username/password credentials, not both");
    }

    @Test
    @DisplayName("get_actuator_health calls client.getHealth()")
    void testGetActuatorHealth() throws Exception {
        when(mockClient.getHealth()).thenReturn("{\"status\":\"UP\"}");

        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient);
        Map<String, Object> result =
                handler.execute("get_actuator_health", Map.of("url", "http://localhost:8080"));

        assertThat(result.get("isError")).isNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content.get(0).get("text")).isEqualTo("{\"status\":\"UP\"}");
        verify(mockClient).getHealth();
    }

    @Test
    @DisplayName("get_actuator_metrics without parameter calls client.getMetrics()")
    void testGetActuatorMetricsAll() throws Exception {
        when(mockClient.getMetrics()).thenReturn("{\"names\":[\"jvm.memory.used\"]}");

        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient);
        Map<String, Object> result =
                handler.execute("get_actuator_metrics", Map.of("url", "http://localhost:8080"));

        assertThat(result.get("isError")).isNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content.get(0).get("text")).isEqualTo("{\"names\":[\"jvm.memory.used\"]}");
        verify(mockClient).getMetrics();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void testNullOrBlankMetricsReturnsCatalog(String metrics) throws Exception {
        when(mockClient.getMetrics()).thenReturn("{\"names\":[]}");
        ActuatorToolHandler handler =
                new ActuatorToolHandler((url, auth) -> mockClient, key -> null, "http://localhost");

        handler.execute("get_actuator_metrics", Collections.singletonMap("metrics", metrics));

        verify(mockClient).getMetrics();
    }

    @ParameterizedTest
    @ValueSource(strings = {",", " , ", ",, ,"})
    void testCommaOnlyMetricsReturnsValidationError(String metrics) {
        try (ToolRegistry registry = new ToolRegistry()) {
            registry.register(
                    new ActuatorToolHandler(
                            (url, auth) -> mockClient, key -> null, "http://localhost"));

            Map<String, Object> result =
                    registry.execute("get_actuator_metrics", Map.of("metrics", metrics));

            assertThat(result).containsEntry("isError", true);
            assertThat(result.get("content").toString())
                    .contains("Argument 'metrics' must contain at least one metric name");
            verifyNoInteractions(mockClient);
        }
    }

    @Test
    @DisplayName("get_actuator_metrics with single metric calls client.getMetric()")
    void testGetActuatorMetricsSingle() throws Exception {
        when(mockClient.getMetric("jvm.memory.used"))
                .thenReturn("{\"name\":\"jvm.memory.used\",\"measurements\":[]}");

        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient);
        Map<String, Object> result =
                handler.execute(
                        "get_actuator_metrics",
                        Map.of(
                                "url", "http://localhost:8080",
                                "metrics", "jvm.memory.used"));

        assertThat(result.get("isError")).isNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content.get(0).get("text"))
                .isEqualTo("{\"name\":\"jvm.memory.used\",\"measurements\":[]}");
        verify(mockClient).getMetric("jvm.memory.used");
    }

    @Test
    @DisplayName("get_actuator_metrics with comma-separated list calls client.getMetricsBatch()")
    void testGetActuatorMetricsBatch() throws Exception {
        when(mockClient.getMetricsBatch(List.of("jvm.memory.used", "jvm.threads.live")))
                .thenReturn("{\"batch\":true}");

        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient);
        Map<String, Object> result =
                handler.execute(
                        "get_actuator_metrics",
                        Map.of(
                                "url", "http://localhost:8080",
                                "metrics", "jvm.memory.used,jvm.threads.live"));

        assertThat(result.get("isError")).isNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content.get(0).get("text")).isEqualTo("{\"batch\":true}");
        verify(mockClient).getMetricsBatch(List.of("jvm.memory.used", "jvm.threads.live"));
    }

    @Test
    @DisplayName("get_actuator_startup calls client.getStartup()")
    void testGetActuatorStartup() throws Exception {
        when(mockClient.getStartup()).thenReturn("{\"timeline\":{}}");

        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient);
        Map<String, Object> result =
                handler.execute("get_actuator_startup", Map.of("url", "http://localhost:8080"));

        assertThat(result.get("isError")).isNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content.get(0).get("text")).isEqualTo("{\"timeline\":{}}");
        verify(mockClient).getStartup();
    }

    @Test
    @DisplayName("bearer token auth is supported when ACTUATOR_TOKEN is present")
    void testBearerTokenAuth() throws Exception {
        when(mockClient.getHealth()).thenReturn("{\"status\":\"UP\"}");

        Map<String, String> env =
                Map.of("ACTUATOR_TOKEN", "bearer_token_123", "ACTUATOR_INSECURE", "true");
        ActuatorToolHandler handler =
                new ActuatorToolHandler(
                        (url, auth) -> {
                            assertThat(auth.bearerToken()).isEqualTo("bearer_token_123");
                            assertThat(auth.insecure()).isTrue();
                            return mockClient;
                        },
                        env::get);

        Map<String, Object> result =
                handler.execute("get_actuator_health", Map.of("url", "http://localhost:8080"));
        assertThat(result.get("isError")).isNull();
    }

    @Test
    @DisplayName("execute throws on unknown actuator tool")
    void testUnknownTool() {
        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient);

        assertThatThrownBy(
                        () ->
                                handler.execute(
                                        "unknown_actuator_tool",
                                        Map.of("url", "http://localhost:8080")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown actuator tool");
    }

    @Test
    @DisplayName("uses configured default URL when url is omitted")
    void testDefaultUrlWhenUrlIsMissing() throws Exception {
        when(mockClient.getHealth()).thenReturn("{\"status\":\"UP\"}");

        ActuatorToolHandler handler =
                new ActuatorToolHandler(
                        (url, auth) -> {
                            assertThat(url).isEqualTo("http://localhost:8080");
                            return mockClient;
                        },
                        key -> null,
                        "http://localhost:8080");

        handler.execute("get_actuator_health", Map.of());

        verify(mockClient).getHealth();
    }

    @Test
    @DisplayName("explicit URL overrides configured default URL")
    void testExplicitUrlOverridesDefault() throws Exception {
        when(mockClient.getHealth()).thenReturn("{\"status\":\"UP\"}");

        ActuatorToolHandler handler =
                new ActuatorToolHandler(
                        (url, auth) -> {
                            assertThat(url).isEqualTo("http://override:8080");
                            return mockClient;
                        },
                        key -> null,
                        "http://default:8080");

        handler.execute("get_actuator_health", Map.of("url", "http://override:8080"));

        verify(mockClient).getHealth();
    }

    @Test
    @DisplayName("url schema includes configured default and omits required when defaultUrl is set")
    @SuppressWarnings("unchecked")
    void testUrlSchemaIncludesDefaultWhenConfigured() {
        ActuatorToolHandler handler =
                new ActuatorToolHandler(
                        (url, auth) -> mockClient, key -> null, "http://localhost:8080");

        for (Map<String, Object> definition : handler.toolDefinitions()) {
            Map<String, Object> schema = (Map<String, Object>) definition.get("inputSchema");
            Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
            Map<String, Object> url = (Map<String, Object>) properties.get("url");

            assertThat(url.get("default")).isEqualTo("http://localhost:8080");
            assertThat((List<String>) schema.get("required")).isEmpty();
        }
    }

    @Test
    @DisplayName("url schema omits default and requires url when no default is configured")
    @SuppressWarnings("unchecked")
    void testUrlSchemaWithoutDefault() {
        ActuatorToolHandler handler = new ActuatorToolHandler((url, auth) -> mockClient);

        for (Map<String, Object> definition : handler.toolDefinitions()) {
            Map<String, Object> schema = (Map<String, Object>) definition.get("inputSchema");
            Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
            Map<String, Object> url = (Map<String, Object>) properties.get("url");

            assertThat(url).doesNotContainKey("default");
            assertThat((List<String>) schema.get("required")).containsExactly("url");
        }
    }

    @Test
    @DisplayName("metrics parameter description documents the maximum batch size of 50")
    @SuppressWarnings("unchecked")
    void testMetricsParameterDocumentsMaxBatchSize() {
        Map<String, Object> definition =
                handlerToolDefinition(new ActuatorToolHandler((url, auth) -> mockClient));
        Map<String, Object> schema = (Map<String, Object>) definition.get("inputSchema");
        Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
        Map<String, Object> metrics = (Map<String, Object>) properties.get("metrics");

        assertThat(metrics.get("description").toString()).contains("50");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"http://localhost:9090", "https://localhost:8080", "http://127.0.0.1:8080"})
    @DisplayName("rejects cross-origin url when defaultUrl and env credentials are configured")
    void testConfiguredCredentialsRejectCrossOriginUrl(String crossOriginUrl) {
        Map<String, String> env = Map.of("ACTUATOR_TOKEN", "secret-token");
        AtomicBoolean factoryInvoked = new AtomicBoolean(false);
        ActuatorToolHandler handler =
                new ActuatorToolHandler(
                        (url, auth) -> {
                            factoryInvoked.set(true);
                            return mockClient;
                        },
                        env::get,
                        "http://localhost:8080",
                        true);

        assertThatThrownBy(
                        () -> handler.execute("get_actuator_health", Map.of("url", crossOriginUrl)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(
                        "SSRF Protection: Configured Actuator credentials can only be used with the configured --actuator origin");
        assertThat(factoryInvoked.get()).isFalse();
    }

    @Test
    @DisplayName("allows same-origin url with configured credentials across paths and casing")
    void testConfiguredCredentialsAllowSameOriginUrl() throws Exception {
        when(mockClient.getHealth()).thenReturn("{\"status\":\"UP\"}");
        Map<String, String> env = Map.of("ACTUATOR_USER", "admin", "ACTUATOR_PASSWORD", "secret");
        ActuatorToolHandler handler =
                new ActuatorToolHandler(
                        (url, auth) -> {
                            assertThat(auth.hasCredentials()).isTrue();
                            return mockClient;
                        },
                        env::get,
                        "http://localhost",
                        true);

        handler.execute("get_actuator_health", Map.of("url", "HTTP://LOCALHOST:80/app"));

        verify(mockClient).getHealth();
    }

    @Test
    @DisplayName("requireConfiguredUrlForEnvAuth omits env credentials when defaultUrl is absent")
    void testRequireConfiguredUrlOmitsEnvCredentialsWhenDefaultUrlIsMissing() throws Exception {
        when(mockClient.getHealth()).thenReturn("{\"status\":\"UP\"}");
        Map<String, String> env =
                Map.of(
                        "ACTUATOR_USER", "admin",
                        "ACTUATOR_PASSWORD", "secret",
                        "ACTUATOR_TOKEN", "secret-token",
                        "ACTUATOR_INSECURE", "true");
        ActuatorToolHandler handler =
                new ActuatorToolHandler(
                        (url, auth) -> {
                            assertThat(auth).isEqualTo(ActuatorAuth.NONE);
                            return mockClient;
                        },
                        env::get,
                        null,
                        true);

        Map<String, Object> result =
                handler.execute("get_actuator_health", Map.of("url", "http://localhost:8080"));

        assertThat(result.get("isError")).isNull();
        verify(mockClient).getHealth();
    }
}
