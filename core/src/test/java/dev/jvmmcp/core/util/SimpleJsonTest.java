package dev.jvmmcp.core.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class SimpleJsonTest {

    @ParameterizedTest
    @MethodSource("scalarValues")
    @DisplayName("toJson should serialize standard scalar values as escaped strings")
    void shouldSerializeScalarValues(Object value, String expected) {
        assertThat(SimpleJson.toJson(value)).isEqualTo(expected);
    }

    static Stream<Arguments> scalarValues() {
        String separator = File.separator.equals("\\") ? "\\\\" : "/";
        return Stream.of(
                Arguments.of(Path.of("dump.hprof"), "\"dump.hprof\""),
                Arguments.of(Path.of("logs", "dump.hprof"), "\"logs" + separator + "dump.hprof\""),
                Arguments.of(Path.of(""), "\"\""),
                Arguments.of(
                        Path.of(".").toAbsolutePath().getRoot(),
                        "\""
                                + Path.of(".")
                                        .toAbsolutePath()
                                        .getRoot()
                                        .toString()
                                        .replace("\\", "\\\\")
                                + "\""),
                Arguments.of(new File("logs", "dump.hprof"), "\"logs" + separator + "dump.hprof\""),
                Arguments.of(
                        URI.create("https://example.com/logs?name=dump"),
                        "\"https://example.com/logs?name=dump\""),
                Arguments.of(Instant.parse("2026-10-24T12:30:00Z"), "\"2026-10-24T12:30:00Z\""),
                Arguments.of(Duration.ofSeconds(90), "\"PT1M30S\""),
                Arguments.of(LocalDate.of(2026, 10, 24), "\"2026-10-24\""),
                Arguments.of(Period.ofDays(2), "\"P2D\""),
                Arguments.of(ZoneId.of("Europe/Paris"), "\"Europe/Paris\""),
                Arguments.of(
                        UUID.fromString("123e4567-e89b-12d3-a456-426614174000"),
                        "\"123e4567-e89b-12d3-a456-426614174000\""),
                Arguments.of(ScalarLabel.LOG, "\"log\\\"file\""),
                Arguments.of('"', "\"\\\"\""),
                Arguments.of('\\', "\"\\\\\""),
                Arguments.of('\n', "\"\\n\""));
    }

    enum ScalarLabel {
        LOG {
            @Override
            public String toString() {
                return "log\"file";
            }
        }
    }

    public record PathRecord(Path path) {}

    @Test
    @DisplayName("toJson should preserve paths nested in records and containers")
    void shouldSerializeNestedPaths() {
        Path path = Path.of("dump.hprof");
        Object value =
                Map.of(
                        "items",
                        List.of(new PathRecord(path), new Object[] {path}, Optional.of(path)));

        assertThat(SimpleJson.toJson(value))
                .isEqualTo(
                        "{\"items\":[{\"path\":\"dump.hprof\"},[\"dump.hprof\"],\"dump.hprof\"]}");
    }

    @ParameterizedTest
    @MethodSource("scalarValues")
    @DisplayName("toJson should not count scalar conversion toward the nesting limit")
    void shouldPreserveSerializationDepthForScalars(Object scalar, String expected) {
        Object value = scalar;
        for (int i = 0; i < 100; i++) {
            value = List.of(value);
        }

        assertThat(SimpleJson.toJson(value))
                .isEqualTo("[".repeat(100) + expected + "]".repeat(100));
    }

    @ParameterizedTest
    @MethodSource("optionalValues")
    @DisplayName("toJson should serialize optionals as their contents or null")
    void shouldSerializeOptionalValues(Object value, String expected) {
        assertThat(SimpleJson.toJson(value)).isEqualTo(expected);
    }

    static Stream<Arguments> optionalValues() {
        return Stream.of(
                Arguments.of(Optional.empty(), "null"),
                Arguments.of(Optional.of("a\"b\nc"), "\"a\\\"b\\nc\""),
                Arguments.of(Optional.of(false), "false"),
                Arguments.of(Optional.of(0), "0"),
                Arguments.of(Optional.of(Optional.of("nested")), "\"nested\""),
                Arguments.of(Optional.of(Optional.empty()), "null"),
                Arguments.of(OptionalInt.empty(), "null"),
                Arguments.of(OptionalInt.of(0), "0"),
                Arguments.of(OptionalInt.of(Integer.MIN_VALUE), "-2147483648"),
                Arguments.of(OptionalLong.empty(), "null"),
                Arguments.of(OptionalLong.of(0), "0"),
                Arguments.of(OptionalLong.of(Long.MAX_VALUE), "9223372036854775807"),
                Arguments.of(OptionalDouble.empty(), "null"),
                Arguments.of(OptionalDouble.of(0.0), "0.0"),
                Arguments.of(OptionalDouble.of(-0.0), "-0.0"),
                Arguments.of(OptionalDouble.of(1.25), "1.25"),
                Arguments.of(OptionalDouble.of(Double.NaN), "null"),
                Arguments.of(OptionalDouble.of(Double.POSITIVE_INFINITY), "null"),
                Arguments.of(OptionalDouble.of(Double.NEGATIVE_INFINITY), "null"));
    }

    public record OptionalRecord(
            Optional<String> name, OptionalInt count, OptionalLong total, OptionalDouble ratio) {}

    @Test
    @DisplayName("toJson should unwrap optional record fields")
    void shouldSerializePresentOptionalRecordFields() {
        OptionalRecord record =
                new OptionalRecord(
                        Optional.of("metrics"),
                        OptionalInt.of(42),
                        OptionalLong.of(5000000000L),
                        OptionalDouble.of(1.25));

        assertThat(SimpleJson.toJson(record))
                .isEqualTo(
                        "{\"name\":\"metrics\",\"count\":42,\"total\":5000000000,\"ratio\":1.25}");
    }

    @Test
    @DisplayName("toJson should serialize empty optional record fields as null")
    void shouldSerializeEmptyOptionalRecordFields() {
        OptionalRecord record =
                new OptionalRecord(
                        Optional.empty(),
                        OptionalInt.empty(),
                        OptionalLong.empty(),
                        OptionalDouble.empty());

        assertThat(SimpleJson.toJson(record))
                .isEqualTo("{\"name\":null,\"count\":null,\"total\":null,\"ratio\":null}");
    }

    @Test
    @DisplayName("toJson should unwrap optionals nested in maps, lists, and arrays")
    void shouldSerializeOptionalsInContainers() {
        Object value =
                Map.of(
                        "items",
                        Optional.of(
                                List.of(
                                        Optional.of(Map.of("enabled", Optional.of(false))),
                                        new Object[] {
                                            Optional.empty(),
                                            OptionalInt.of(7),
                                            OptionalLong.of(8),
                                            OptionalDouble.of(1.25)
                                        })));

        assertThat(SimpleJson.toJson(value))
                .isEqualTo("{\"items\":[{\"enabled\":false},[null,7,8,1.25]]}");
    }

    @Test
    @DisplayName("toJson should not count optional wrappers toward the nesting limit")
    void shouldPreserveSerializationDepthWhenUnwrappingOptionals() {
        Object value = "leaf";
        for (int i = 0; i < 100; i++) {
            value = Optional.of(List.of(value));
        }

        assertThat(SimpleJson.toJson(value))
                .isEqualTo("[".repeat(100) + "\"leaf\"" + "]".repeat(100));
    }

    @Test
    @DisplayName("toJson should still reject cycles through optional contents")
    void shouldRejectCycleThroughOptional() {
        List<Object> value = new ArrayList<>();
        value.add(Optional.of(value));

        assertThatThrownBy(() -> SimpleJson.toJson(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("depth");
    }

    @Test
    @DisplayName("toJson should throw IllegalArgumentException when exceeding max depth")
    void shouldRejectExcessiveSerializationDepth() {
        Map<String, Object> root = new java.util.HashMap<>();
        Map<String, Object> current = root;
        for (int i = 0; i < 120; i++) {
            Map<String, Object> next = new java.util.HashMap<>();
            current.put("child", next);
            current = next;
        }
        assertThatThrownBy(() -> SimpleJson.toJson(root))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("depth");
    }

    @Test
    @DisplayName("parseObject should parse complex nested JSON with strings, arrays, and numbers")
    void shouldParseNestedJsonObject() {
        String json =
                """
            {
                "serviceName": "order-service",
                "port": 8080,
                "negativeVal": -42,
                "floatingVal": 3.1415,
                "expVal": 1.2e3,
                "active": true,
                "disabled": false,
                "emptyValue": null,
                "tags": ["spring", "mcp", "jvm", true, false, null, 100],
                "config": {
                    "timeoutMs": 1500,
                    "ratio": 0.85
                },
                "standardString": "value",
                "emptyObj": {},
                "emptyArr": []
            }
            """;

        Map<String, Object> map = SimpleJson.parseObject(json);

        assertThat(map).isNotNull();
        assertThat(map.get("serviceName")).isEqualTo("order-service");
        assertThat(map.get("port")).isEqualTo(8080);
        assertThat(map.get("negativeVal")).isEqualTo(-42);
        assertThat(map.get("floatingVal")).isEqualTo(3.1415);
        assertThat(map.get("expVal")).isEqualTo(1200.0);
        assertThat(map.get("active")).isEqualTo(true);
        assertThat(map.get("disabled")).isEqualTo(false);
        assertThat(map.get("emptyValue")).isNull();
        assertThat(map.get("standardString")).isEqualTo("value");

        @SuppressWarnings("unchecked")
        List<Object> tags = (List<Object>) map.get("tags");
        assertThat(tags).hasSize(7);
        assertThat(tags.get(0)).isEqualTo("spring");
        assertThat(tags.get(3)).isEqualTo(true);
        assertThat(tags.get(4)).isEqualTo(false);
        assertThat(tags.get(5)).isNull();
        assertThat(tags.get(6)).isEqualTo(100);

        @SuppressWarnings("unchecked")
        Map<String, Object> emptyObj = (Map<String, Object>) map.get("emptyObj");
        assertThat(emptyObj).isEmpty();

        @SuppressWarnings("unchecked")
        List<Object> emptyArr = (List<Object>) map.get("emptyArr");
        assertThat(emptyArr).isEmpty();
    }

    @Test
    @DisplayName("parseObject should handle all escape sequences and unicode characters")
    void shouldHandleEscapeSequences() {
        String json = "{\"msg\": \"\\\" \\\\ \\/ \\b \\f \\n \\r \\t \\u0041\"}";
        Map<String, Object> map = SimpleJson.parseObject(json);

        assertThat(map.get("msg")).isEqualTo("\" \\ / \b \f \n \r \t A");
    }

    @ParameterizedTest(name = "Reject invalid JSON syntax: {0}")
    @MethodSource("invalidStrictJson")
    @DisplayName("parse should reject syntax that RFC 8259 does not allow")
    void shouldRejectInvalidStrictJson(String json) {
        assertThatThrownBy(() -> SimpleJson.parse(json))
                .isExactlyInstanceOf(IllegalArgumentException.class);
    }

    static Stream<String> invalidStrictJson() {
        return Stream.concat(
                IntStream.range(0, 0x20)
                        .mapToObj(control -> "{\"a\":\"x" + (char) control + "y\"}"),
                Stream.of(
                        "01",
                        "-01",
                        "{\"a\":01}",
                        "{\"a\":\"\\q\"}",
                        "{\"a\":\"\\'\"}",
                        "{\"a\":1,\"a\":2}",
                        "{\"a\":null,\"a\":2}",
                        "{\"outer\":{\"a\":1,\"a\":2}}"));
    }

    @Test
    @DisplayName("parse should preserve valid JSON number forms")
    void shouldAcceptZeroPrefixedFractionAndExponent() {
        assertThat(SimpleJson.parse("0")).isEqualTo(0);
        assertThat(SimpleJson.parse("-0")).isEqualTo(0);
        assertThat(SimpleJson.parse("10")).isEqualTo(10);
        assertThat(SimpleJson.parse("0.5")).isEqualTo(0.5);
        assertThat(SimpleJson.parse("0e1")).isEqualTo(0.0);
    }

    @Test
    @DisplayName("parse should preserve every valid JSON escape")
    void shouldAcceptValidEscapeSequences() {
        assertThat(SimpleJson.parse("\"\\\" \\\\ \\/ \\b \\f \\n \\r \\t \\u0041\""))
                .isEqualTo("\" \\ / \b \f \n \r \t A");
    }

    @Test
    @DisplayName("parse handles null and blank inputs gracefully")
    void shouldHandleNullAndBlankStrings() {
        assertThat(SimpleJson.parse(null)).isNull();
        assertThat(SimpleJson.parse("   ")).isNull();
    }

    @Test
    @DisplayName("parse numbers handles large long numbers and numbers exceeding long capacity")
    void shouldParseVariousNumberFormats() {
        assertThat(SimpleJson.parse("5000000000")).isEqualTo(5000000000L);
        assertThat(SimpleJson.parse("-0.5e-2")).isEqualTo(-0.005);
        assertThat(SimpleJson.parse("10000000000000000000000000000000000000"))
                .isInstanceOf(Double.class);
    }

    @Test
    @DisplayName("parseObject throws IllegalArgumentException for non-object root")
    void shouldThrowWhenNotAnObject() {
        assertThatThrownBy(() -> SimpleJson.parseObject("[1, 2, 3]"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Expected JSON Object");

        assertThatThrownBy(() -> SimpleJson.parseObject("\"just a string\""))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> SimpleJson.parseObject(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("parse throws IllegalArgumentException for syntax errors and unterminated tokens")
    void shouldThrowForMalformedJson() {
        // Unexpected starting character
        assertThatThrownBy(() -> SimpleJson.parse("@invalid"))
                .isInstanceOf(IllegalArgumentException.class);

        // Unterminated string
        assertThatThrownBy(() -> SimpleJson.parse("{\"key\": \"unterminated"))
                .isInstanceOf(IllegalArgumentException.class);

        // Missing colon in object
        assertThatThrownBy(() -> SimpleJson.parse("{\"key\" \"val\"}"))
                .isInstanceOf(IllegalArgumentException.class);

        // Missing comma in object
        assertThatThrownBy(() -> SimpleJson.parse("{\"a\": 1 \"b\": 2}"))
                .isInstanceOf(IllegalArgumentException.class);

        // Missing comma in array
        assertThatThrownBy(() -> SimpleJson.parse("[1 2 3]"))
                .isInstanceOf(IllegalArgumentException.class);

        // Invalid boolean and null tokens
        assertThatThrownBy(() -> SimpleJson.parse("truth"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SimpleJson.parse("nil"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName(
            "parse and toJson should round-trip successfully for strings with escape sequences and unicode")
    void shouldRoundTripStrings() {
        String original =
                "Here is a string with \n newline, \t tab, \u001b escape, \" quotes \", and unicode \u2603 \uD83D\uDCA9.";
        String json = SimpleJson.toJson(original);
        Object parsed = SimpleJson.parse(json);
        assertThat(parsed).isEqualTo(original);
    }

    @Test
    @DisplayName("parse should strictly reject non-standard single-quoted strings")
    void shouldRejectSingleQuotedStrings() {
        assertThatThrownBy(() -> SimpleJson.parse("'single'"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unexpected character");

        assertThatThrownBy(() -> SimpleJson.parse("{\"key\": 'value'}"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("parse should strictly reject trailing content after a valid JSON value")
    void shouldRejectTrailingContentAfterJsonValue() {
        assertThatThrownBy(() -> SimpleJson.parse("{\"jsonrpc\":\"2.0\"} basura"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Trailing content");

        assertThatThrownBy(() -> SimpleJson.parse("true anything"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Trailing content");

        assertThatThrownBy(() -> SimpleJson.parse("[1, 2, 3] trailing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Trailing content");

        assertThatThrownBy(() -> SimpleJson.parse("\"valid string\" extra"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Trailing content");
    }

    @ParameterizedTest(name = "Reject malformed number ''{0}''")
    @ValueSource(
            strings = {"-", "{\"val\":-}", "[-,1]", "1.", "[1.]", "1e", "1e+", "-1.5e-", "-.5"})
    @DisplayName(
            "parse should reject malformed numbers as JSON errors instead of leaking NumberFormatException")
    void shouldRejectMalformedNumbers(String json) {
        assertThatThrownBy(() -> SimpleJson.parse(json))
                .as("parsing %s", json)
                .isExactlyInstanceOf(
                        IllegalArgumentException
                                .class) // NumberFormatException is a subclass, so the type must
                // match exactly
                .hasMessageContaining("Invalid number")
                .hasMessageContaining("position");
    }

    @Test
    @DisplayName("parse should report the position of a bare minus token")
    void shouldReportPositionOfBareMinus() {
        // index 0='{', 1='"', 2='v', 3='a', 4='l', 5='"', 6=':', 7='-'
        assertThatThrownBy(() -> SimpleJson.parse("{\"val\":-}"))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("position 7");
    }

    @ParameterizedTest(name = "Reject malformed unicode escape in ''{0}''")
    @ValueSource(
            strings = {
                "\"\\u00zz\"",
                "\"\\u12\"",
                "\"\\uZZZZ\"",
                "\"\\u00\"",
                "{\"k\":\"\\u0g00\"}",
                "{\"k\":\"\\u"
            })
    @DisplayName(
            "parse should reject malformed \\u escapes as JSON errors instead of leaking NumberFormatException")
    void shouldRejectMalformedUnicodeEscapes(String json) {
        assertThatThrownBy(() -> SimpleJson.parse(json))
                .as("parsing %s", json)
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid unicode escape")
                .hasMessageContaining("position");
    }

    @Test
    @DisplayName("parse should pinpoint the offending character inside a \\u escape")
    void shouldPinpointOffendingHexDigit() {
        assertThatThrownBy(() -> SimpleJson.parse("\"\\u00zz\""))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("position 5")
                .hasMessageContaining("'z'");
    }

    @Test
    @DisplayName("parse should not route non-ASCII digits into the number parser")
    void shouldRejectNonAsciiDigits() {
        // U+0661 ARABIC-INDIC DIGIT ONE satisfies Character.isDigit but is never valid in JSON
        assertThatThrownBy(() -> SimpleJson.parse("{\"val\":\u0661}"))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unexpected character");
    }

    @ParameterizedTest(name = "Parse valid number ''{0}'' as ''{1}''")
    @CsvSource({
        "0, 0",
        "-1, -1",
        "  -42  , -42",
        "2147483647, 2147483647",
        "1.5, 1.5",
        "-0.125, -0.125",
        "-1.5e-3, -0.0015",
        "2E3, 2000.0"
    })
    @DisplayName("parse should still accept every valid JSON number shape")
    void shouldParseValidNumbers(String json, String expected) {
        Object parsed = SimpleJson.parse(json);
        assertThat(parsed).isInstanceOf(Number.class);
        Number number = (Number) parsed;
        if (expected.contains(".")) {
            assertThat(number.doubleValue()).isEqualTo(Double.parseDouble(expected));
        } else {
            assertThat(number.longValue()).isEqualTo(Long.parseLong(expected));
        }
    }

    @Test
    @DisplayName("parse should decode valid \\u escapes next to numbers")
    void shouldDecodeValidUnicodeEscapes() {
        assertThat(SimpleJson.parse("\"\\u0041\\u00e9\\u4f60\"")).isEqualTo("A\u00e9\u4f60");
        Map<String, Object> parsed =
                SimpleJson.parseObject("{\"name\":\"caf\\u00e9\",\"count\":-3,\"ratio\":1.25e2}");
        assertThat(parsed).containsEntry("name", "caf\u00e9");
        assertThat(parsed.get("count")).isEqualTo(-3);
        assertThat(((Number) parsed.get("ratio")).doubleValue()).isEqualTo(125.0);
    }

    public record SampleRecord(String title, int count) {}

    public record NestedRecord(Object child) {}

    @Test
    @DisplayName("toJson enforces the depth limit through record fields")
    void shouldRejectExcessiveRecordDepth() {
        Object state = "leaf";
        for (int depth = 0; depth < 110; depth++) {
            state = new NestedRecord(state);
        }
        Object nested = state;
        assertThatThrownBy(() -> SimpleJson.toJson(nested))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("depth");
    }

    @Test
    @DisplayName("toJson should serialize public Java records cleanly")
    void shouldSerializeRecordWithoutRequiringAccessibleOverride() {
        SampleRecord record = new SampleRecord("metrics", 42);
        String json = SimpleJson.toJson(record);
        assertThat(json).contains("\"title\":\"metrics\"");
        assertThat(json).contains("\"count\":42");
    }

    @Test
    @DisplayName(
            "toJson should serialize Map with null key as \"null\" key without throwing NullPointerException")
    void shouldSerializeMapWithNullKeyAsNullString() {
        java.util.Map<String, Object> mapWithNullKey = new java.util.HashMap<>();
        mapWithNullKey.put(null, "valueForNull");
        mapWithNullKey.put("normalKey", 123);

        String json = SimpleJson.toJson(mapWithNullKey);
        assertThat(json).contains("\"null\":\"valueForNull\"");
        assertThat(json).contains("\"normalKey\":123");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1e500", "-1e500", "1e309"})
    @DisplayName("parse should reject numbers that overflow finite double range")
    void shouldRejectOverflowingNumbers(String overflowingNumber) {
        assertThatThrownBy(() -> SimpleJson.parse(overflowingNumber))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("finite");
        assertThatThrownBy(() -> SimpleJson.parse("{\"n\":" + overflowingNumber + "}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("finite");
    }

    @Test
    @DisplayName("parse should reject integer overflow beyond finite double range")
    void shouldRejectOversizedIntegers() {
        String hugeInt = "9".repeat(310);
        assertThatThrownBy(() -> SimpleJson.parse(hugeInt))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("finite");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\u000B{\"a\":1}",
                "\f{\"a\":1}",
                "\u0085{\"a\":1}",
                "\u2028{\"a\":1}",
                "\u3000{\"a\":1}",
                "{\"a\":\u000B1}"
            })
    @DisplayName("parse should reject non-RFC-8259 whitespace characters")
    void shouldRejectNonRfcWhitespace(String json) {
        assertThatThrownBy(() -> SimpleJson.parse(json))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("toJson should escape unpaired UTF-16 surrogates while preserving valid pairs")
    void shouldEscapeUnpairedSurrogatesAndPreserveValidPairs() {
        assertThat(SimpleJson.toJson("\uD800")).isEqualTo("\"\\ud800\"");
        assertThat(SimpleJson.toJson("\uDC00")).isEqualTo("\"\\udc00\"");
        assertThat(SimpleJson.toJson("\uD800x")).isEqualTo("\"\\ud800x\"");
        assertThat(SimpleJson.toJson("\uDC00\uD800")).isEqualTo("\"\\udc00\\ud800\"");

        String emoji = "\uD83D\uDE00";
        String serializedEmoji = SimpleJson.toJson(emoji);
        assertThat(serializedEmoji).isEqualTo("\"" + emoji + "\"");
        assertThat(SimpleJson.parse(serializedEmoji)).isEqualTo(emoji);

        assertThat(SimpleJson.parse(SimpleJson.toJson("\uD800"))).isEqualTo("\uD800");
        assertThat(SimpleJson.parse(SimpleJson.toJson("\uDC00"))).isEqualTo("\uDC00");
    }
}
