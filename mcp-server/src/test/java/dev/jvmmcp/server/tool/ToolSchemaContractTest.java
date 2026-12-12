package dev.jvmmcp.server.tool;

import static org.assertj.core.api.Assertions.assertThat;

import dev.jvmmcp.core.attach.JvmAttachService;
import dev.jvmmcp.core.util.SimpleJson;
import dev.jvmmcp.server.protocol.McpDispatcher;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ToolSchemaContractTest {
    private static final Set<String> STATE_CHANGING =
            Set.of(
                    "get_memory_summary",
                    "get_heap_histogram",
                    "get_thread_diagnostics",
                    "get_thread_dump",
                    "get_blocked_threads",
                    "list_hikari_pools",
                    "list_spring_beans",
                    "get_bean_detail");
    private static final Set<String> EXTERNAL =
            Set.of(
                    "inspect_pg_schema",
                    "find_missing_indexes",
                    "find_slow_queries",
                    "get_actuator_health",
                    "get_actuator_metrics",
                    "get_actuator_startup",
                    "list_spring_beans",
                    "get_bean_detail");

    private ToolRegistry registry(Long pid, String url) {
        ToolRegistry registry = new ToolRegistry();
        JvmAttachService attach = new JvmAttachService();
        registry.register(JvmDiagnosticToolHandler.withDefaultPid(attach, pid));
        registry.register(new PostgresToolHandler());
        registry.register(new ActuatorToolHandler(url));
        registry.register(SpringBeansToolHandler.withDefaultPid(attach, pid));
        return registry;
    }

    @Test
    void allRegisteredToolsPublishClosedSchemasAndAccurateMetadata() {
        try (ToolRegistry registry = registry(null, null)) {
            List<Map<String, Object>> tools = registry.getToolsList();
            assertThat(tools).hasSize(15);
            assertThat(tools).extracting(t -> t.get("name")).doesNotHaveDuplicates();
            for (Map<String, Object> tool : tools) {
                String name = (String) tool.get("name");
                assertThat((String) tool.get("title")).isNotBlank();
                Map<String, Object> schema = map(tool.get("inputSchema"));
                assertThat(schema)
                        .containsEntry("type", "object")
                        .containsEntry("additionalProperties", false);
                Map<String, Object> properties = map(schema.get("properties"));
                for (Object required : (List<?>) schema.get("required")) {
                    assertThat(properties).containsKey((String) required);
                }
                for (Object property : properties.values()) {
                    assertThat(map(property).get("type")).isIn("integer", "string", "boolean");
                }
                Map<String, Object> annotations = map(tool.get("annotations"));
                assertThat(annotations)
                        .containsEntry("readOnlyHint", !STATE_CHANGING.contains(name))
                        .containsEntry("openWorldHint", EXTERNAL.contains(name));
                if (STATE_CHANGING.contains(name)) {
                    assertThat(annotations)
                            .containsEntry("destructiveHint", false)
                            .containsEntry("idempotentHint", false);
                }
                if (properties.containsKey("pid")) {
                    assertInteger(properties.get("pid"), 1, Long.MAX_VALUE, null);
                }
            }
            assertInteger(property(tools, "get_heap_histogram", "limit"), 1, 1000, 100);
            assertInteger(property(tools, "get_thread_diagnostics", "topCpuLimit"), 1, 100, 5);
            assertInteger(
                    property(tools, "get_blocked_threads", "threshold_ms"), 0, Long.MAX_VALUE, 0);
            assertInteger(property(tools, "list_spring_beans", "limit"), 1, 2000, 200);
            assertInteger(property(tools, "list_spring_beans", "offset"), 0, Integer.MAX_VALUE, 0);
            assertInteger(
                    property(tools, "find_missing_indexes", "minTableSizeMb"),
                    0,
                    Long.MAX_VALUE / (1024L * 1024L),
                    1);
            assertInteger(property(tools, "find_slow_queries", "limit"), 1, 100, 20);
        }
    }

    @Test
    void configuredDefaultsPreserveRequiredArguments() {
        for (Long pid : new Long[] {null, 123L, 2147483648L, Long.MAX_VALUE}) {
            try (ToolRegistry registry =
                    registry(pid, pid == null ? null : "http://localhost:8080")) {
                for (Map<String, Object> tool : registry.getToolsList()) {
                    Map<String, Object> schema = map(tool.get("inputSchema"));
                    Map<String, Object> properties = map(schema.get("properties"));
                    List<?> required = (List<?>) schema.get("required");
                    if (properties.containsKey("pid")) {
                        assertThat(required.contains("pid")).isEqualTo(pid == null);
                        assertThat(map(properties.get("pid")).get("default")).isEqualTo(pid);
                    }
                    if (((String) tool.get("name")).startsWith("get_actuator_")) {
                        assertThat(required.contains("url")).isEqualTo(pid == null);
                    }
                    if ("get_bean_detail".equals(tool.get("name"))) {
                        assertThat(required.contains("beanName")).isTrue();
                    }
                }
            }
        }
    }

    @Test
    void dispatcherSerializesMetadataAndLongBoundsWithoutChangingProtocolVersion() {
        try (ToolRegistry registry = registry(null, null)) {
            McpDispatcher dispatcher = new McpDispatcher(registry, "test", "1");
            Map<String, Object> response =
                    map(
                            dispatcher
                                    .dispatch(
                                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")
                                    .orElseThrow());
            Map<String, Object> decoded = SimpleJson.parseObject(SimpleJson.toJson(response));
            assertThat(map(decoded.get("result")).get("tools")).isEqualTo(registry.getToolsList());
            Map<String, Object> initialized =
                    map(
                            dispatcher
                                    .dispatch(
                                            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\"}")
                                    .orElseThrow());
            assertThat(map(initialized.get("result")))
                    .containsEntry("protocolVersion", "2024-11-05");
        }
    }

    private static Object property(List<Map<String, Object>> tools, String tool, String key) {
        Map<String, Object> definition =
                tools.stream().filter(t -> tool.equals(t.get("name"))).findFirst().orElseThrow();
        return map(map(definition.get("inputSchema")).get("properties")).get(key);
    }

    private static void assertInteger(Object value, long min, long max, Integer defaultValue) {
        Map<String, Object> schema = map(value);
        assertThat(schema).containsEntry("type", "integer");
        assertThat(((Number) schema.get("minimum")).longValue()).isEqualTo(min);
        assertThat(((Number) schema.get("maximum")).longValue()).isEqualTo(max);
        assertThat(schema.get("default")).isEqualTo(defaultValue);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        assertThat(value).isInstanceOf(Map.class);
        return (Map<String, Object>) value;
    }
}
