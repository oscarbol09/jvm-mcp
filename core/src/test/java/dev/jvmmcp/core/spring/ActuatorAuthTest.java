package dev.jvmmcp.core.spring;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ActuatorAuthTest {

    @Test
    @DisplayName("A bearer token with CR, LF or NUL is rejected before any request is built")
    void shouldRejectControlCharactersInBearerToken() {
        for (String token : new String[] {"tok\r\nX-Injected: 1", "tok\nen", "tok\0en"}) {
            assertThat(ActuatorAuth.bearer(token, false).validate())
                    .hasValueSatisfying(
                            message -> assertThat(message).contains("control characters"));
        }
    }

    @Test
    @DisplayName("A username or password with a control character is rejected")
    void shouldRejectControlCharactersInBasicCredentials() {
        assertThat(ActuatorAuth.basic("ad\nmin", "secret", false).validate())
                .hasValueSatisfying(message -> assertThat(message).contains("control characters"));
        assertThat(ActuatorAuth.basic("admin", "sec\0ret", false).validate())
                .hasValueSatisfying(message -> assertThat(message).contains("control characters"));
    }

    @Test
    @DisplayName("Ordinary credentials, including spaces and non-ASCII, stay valid")
    void shouldAcceptOrdinaryCredentials() {
        assertThat(ActuatorAuth.bearer("abc.DEF-123_~+/=", false).validate()).isEmpty();
        assertThat(ActuatorAuth.basic("admin", "p@ss word é", false).validate()).isEmpty();
        assertThat(ActuatorAuth.NONE.validate()).isEmpty();
    }
}
