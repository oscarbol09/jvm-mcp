package dev.jvmmcp.core.spring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class GlobMatcherTest {

    @ParameterizedTest(name = "Glob ''{1}'' matches ''{0}'' -> {2}")
    @CsvSource({
        "com.example.OrderService, *Service*, true",
        "orderService, *service*, true",
        "PaymentController, *Controller, true",
        "PaymentController, *Service, false",
        "userRepository, User*, true",
        "authManager, *auth*, true",
        "com.example.repo.UserRepo, com.example.*, true",
        "org.springframework.boot.Service, *spring*, true",
        "anything, *, true",
        "anything, '', true",
        "anything, '   ', true",
        "ServiceA, Service?, true",
        "ServiceAB, Service?, false",
        "com.example(v1)[core], com.example(*)[*], true",
        "test+item$price^val{1}|2\\3, *+item$price^*, true",
        "CAFÉ, *café*, true",
        "café, *CAFÉ*, true",
        "ÜberService, *über*, true",
        "ÜBERSERVICE, *überservice, true",
        "cafe, *café*, false"
    })
    @DisplayName("GlobMatcher should match patterns case-insensitively with glob wildcards")
    void shouldMatchGlobPatterns(String text, String pattern, boolean expected) {
        assertThat(GlobMatcher.matches(text, pattern)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "Unicode glob ''{1}'' matches ''{0}'' -> {2}")
    @CsvSource({
        "CAFÉ, *café*, true",
        "ÜberService, *über*, true",
        "naïveResolver, *NAÏVE*, true",
        "ϑService, ϴ*, true",
        "ϴService, ϑ*, true",
        "souffléMaker, *SOUFFLÉ*, true",
        "cafe, *café*, false"
    })
    @DisplayName("Case-insensitive matching is Unicode-aware on both the walk and the regex paths")
    void shouldMatchUnicodeCaseInsensitively(String text, String pattern, boolean expected) {
        // matches() uses the two-pointer walk; compileGlob() is the mirrored regex. Both must
        // agree.
        assertThat(GlobMatcher.matches(text, pattern)).isEqualTo(expected);
        assertThat(GlobMatcher.compileGlob(pattern).matcher(text).matches()).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("multilinePatterns")
    @DisplayName("Glob wildcards match across line breaks while preserving literal matching")
    void shouldMatchMultilinePatterns(String text, String pattern, boolean expected) {
        assertThat(GlobMatcher.matches(text, pattern)).isEqualTo(expected);
        assertThat(GlobMatcher.compileGlob(pattern).matcher(text).matches()).isEqualTo(expected);
    }

    static Stream<Arguments> multilinePatterns() {
        return Stream.of(
                Arguments.of("first\nsecond", "*second", true),
                Arguments.of("header\nerror: timeout\nfooter", "*timeout*", true),
                Arguments.of("FIRST\nSECOND", "first*second", true),
                Arguments.of("first\nsecond", "first***second", true),
                Arguments.of("first\nsecond", "*", true),
                Arguments.of("first\r\nsecond", "first*second", true),
                Arguments.of("first\r\nsecond", "first??second", true),
                Arguments.of("first\r\nsecond", "first?second", false),
                Arguments.of("first\nsecond", "first??second", false),
                Arguments.of("first\nsecond", "*missing*", false),
                Arguments.of("first\nsecond", "first", false),
                Arguments.of("first\nsecond", "second", false),
                Arguments.of("[first]\n(second)", "[first]*(second)", true),
                Arguments.of("firstsecond", "first*second", true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r", "\u0085", "\u2028", "\u2029"})
    @DisplayName("Both glob wildcards consume every Java regex line terminator")
    void shouldMatchLineTerminators(String lineTerminator) {
        String text = "first" + lineTerminator + "second";
        for (String pattern : new String[] {"first*second", "first?second"}) {
            assertThat(GlobMatcher.matches(text, pattern)).isTrue();
            assertThat(GlobMatcher.compileGlob(pattern).matcher(text).matches()).isTrue();
        }
    }

    @Test
    @DisplayName("matches returns false when text is null")
    void shouldReturnFalseForNullText() {
        assertThat(GlobMatcher.matches(null, "somePattern")).isFalse();
        assertThat(GlobMatcher.matches(null, null)).isFalse();
        assertThat(GlobMatcher.matches(null, "*")).isFalse();
    }

    @Test
    @DisplayName("Consecutive wildcards should collapse and match correctly without ReDoS")
    void shouldCollapseConsecutiveWildcards() {
        assertThat(GlobMatcher.matches("foobar", "foo*****bar")).isTrue();
        assertThat(GlobMatcher.matches("fooXYZbar", "foo***bar")).isTrue();
        assertThat(GlobMatcher.matches("foobaz", "foo***bar")).isFalse();
    }

    @Test
    @DisplayName("Excessive glob pattern length throws IllegalArgumentException in compileGlob")
    void shouldRejectExcessiveGlobLength() {
        String excessivePattern = "*".repeat(300);
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> GlobMatcher.compileGlob(excessivePattern));
        assertThat(GlobMatcher.matches("test", excessivePattern)).isFalse();
    }

    @Test
    @DisplayName("Alternating wildcards and literals match in bounded time on adversarial input")
    void shouldMatchAdversarialPatternsInBoundedTime() {
        String text = "a".repeat(40);
        String pattern = "*a".repeat(24) + "*b";
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                java.time.Duration.ofSeconds(2),
                () -> assertThat(GlobMatcher.matches(text, pattern)).isFalse());
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                java.time.Duration.ofSeconds(2),
                () -> assertThat(GlobMatcher.matches(text + "b", pattern)).isTrue());
    }

    @ParameterizedTest
    @CsvSource({
        "abcabc, *abc, true",
        "abcabd, *abc, false",
        "aXbXc, a*b*c, true",
        "ab, a*b*c, false",
        "mississippi, m*iss*ppi, true",
        "mississippi, m*iss*ppx, false",
        "abc, ???, true",
        "abc, ????, false",
        "ABC, abc, true",
        "abc, a?c, true",
        "abc, *?*?*?*, true",
        "ab, *?*?*?*, false"
    })
    @DisplayName("Backtracking over several wildcards agrees with the regex built by compileGlob")
    void shouldAgreeWithTheCompiledRegex(String text, String pattern, boolean expected) {
        assertThat(GlobMatcher.matches(text, pattern)).isEqualTo(expected);
        assertThat(GlobMatcher.compileGlob(pattern).matcher(text).matches()).isEqualTo(expected);
    }
}
