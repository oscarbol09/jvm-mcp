package dev.jvmmcp.core.pg;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class PostgresJdbcUrlValidatorTest {

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(
            strings = {
                "   ",
                "jdbc:mysql://localhost:5432/mydb",
                "http://localhost:5432/mydb",
                "jdbc:postgresql:mydb"
            })
    @DisplayName("Null, blank, and non-postgresql JDBC schemes are rejected")
    void shouldRejectInvalidPrefix(String url) {
        assertThatThrownBy(() -> PostgresJdbcUrlValidator.validate(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must start with jdbc:postgresql://");
    }

    @ParameterizedTest
    @ValueSource(strings = {"jdbc:postgresql://localhost:5432/db?a=b c", "jdbc:postgresql://[::1"})
    @DisplayName("Malformed URIs are rejected")
    void shouldRejectMalformedUris(String url) {
        assertThatThrownBy(() -> PostgresJdbcUrlValidator.validate(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed PostgreSQL JDBC URL");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "jdbc:postgresql://localhost:5432/mydb",
                "jdbc:postgresql://LOCALHOST:5432/mydb",
                "jdbc:postgresql://127.0.0.1:5432/testdb",
                "jdbc:postgresql://[::1]:5432/ipv6db",
                "jdbc:postgresql://[0:0:0:0:0:0:0:1]:5432/ipv6long"
            })
    @DisplayName("Valid loopback JDBC URLs are accepted")
    void shouldAcceptValidLoopbackUrls(String url) {
        assertThatCode(() -> PostgresJdbcUrlValidator.validate(url)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"jdbc:postgresql:///mydb", "jdbc:postgresql://:5432/mydb"})
    @DisplayName("Missing or blank hosts are rejected")
    void shouldRejectMissingHost(String url) {
        assertThatThrownBy(() -> PostgresJdbcUrlValidator.validate(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Missing host");
    }

    @Test
    @DisplayName("Embedded userinfo in authority is rejected")
    void shouldRejectUserinfo() {
        assertThatThrownBy(
                        () ->
                                PostgresJdbcUrlValidator.validate(
                                        "jdbc:postgresql://localhost:secret@attacker-db.com:5432/evil_db"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Embedded userinfo");
    }

    @Test
    @DisplayName("Multi-host connection syntax is rejected")
    void shouldRejectMultiHost() {
        assertThatThrownBy(
                        () ->
                                PostgresJdbcUrlValidator.validate(
                                        "jdbc:postgresql://localhost:5432,internal-database.corp:5432/db?targetServerType=secondary"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Multi-host");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "jdbc:postgresql://localhost:5432/db?applicationName=ok#&socketFactory=com.evil.EvilFactory",
                "jdbc:postgresql://localhost:5432/db#",
                "jdbc:postgresql://localhost:5432/db#section"
            })
    @DisplayName("Fragments are rejected because pgjdbc still parses parameters after '#'")
    void shouldRejectFragments(String url) {
        assertThatThrownBy(() -> PostgresJdbcUrlValidator.validate(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fragments");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "jdbc:postgresql://169.254.169.254/latest/meta-data",
                "jdbc:postgresql://google.com:5432/db",
                "jdbc:postgresql://10.0.0.1:5432/internal",
                "jdbc:postgresql://192.168.1.50:5432/lan"
            })
    @DisplayName("Non-loopback literal hosts are rejected")
    void shouldRejectNonLoopbackHosts(String url) {
        assertThatThrownBy(() -> PostgresJdbcUrlValidator.validate(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SSRF Protection");
    }

    @Test
    @DisplayName("Resolved non-loopback IP address is rejected even for localhost")
    void shouldRejectNonLoopbackResolvedAddress() throws Exception {
        InetAddress nonLoopback = InetAddress.getByAddress("localhost", new byte[] {10, 0, 0, 1});
        PostgresJdbcUrlValidator.HostResolver poisonedResolver =
                host -> new InetAddress[] {nonLoopback};

        assertThatThrownBy(
                        () ->
                                PostgresJdbcUrlValidator.validate(
                                        "jdbc:postgresql://localhost:5432/db", poisonedResolver))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a loopback address");
    }

    @Test
    @DisplayName("Unresolvable host failures are rejected with SSRF protection error")
    void shouldRejectUnknownHost() {
        PostgresJdbcUrlValidator.HostResolver failingResolver =
                host -> {
                    throw new UnknownHostException(host);
                };

        assertThatThrownBy(
                        () ->
                                PostgresJdbcUrlValidator.validate(
                                        "jdbc:postgresql://localhost:5432/db", failingResolver))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unable to resolve host");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "jdbc:postgresql://localhost:5432/mydb?currentSchema=tenant1,public",
                "jdbc:postgresql://localhost:5432/mydb?targetServerType=primary&ApplicationName=app,v1",
                "jdbc:postgresql://localhost:5432/mydb?connectTimeout=5&loginTimeout=5&socketTimeout=10",
                "jdbc:postgresql://localhost:5432/mydb?readOnlyMode=always&ssl=true",
                "jdbc:postgresql://localhost:5432/mydb?sslmode=prefer",
                "jdbc:postgresql://localhost:5432/mydb?sslmode=require",
                "jdbc:postgresql://localhost:5432/mydb?sslmode=verify-ca",
                "jdbc:postgresql://localhost:5432/mydb?sslmode=verify-full",
                "jdbc:postgresql://localhost:5432/mydb?applicationName=loggerfile&&ssl",
                "jdbc:postgresql://localhost:5432/mydb?applicationName=100%25"
            })
    @DisplayName("Allowlisted pgjdbc parameters and safe sslmode values are accepted")
    void shouldAcceptAllowlistedParameters(String url) {
        assertThatCode(() -> PostgresJdbcUrlValidator.validate(url)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "jdbc:postgresql://localhost:5432/db?allowEncodingChanges=true",
                "jdbc:postgresql://localhost:5432/db?authenticationPluginClassName=com.evil.Plugin",
                "jdbc:postgresql://localhost:5432/db?classLoaderStrategy=com.evil.Strategy",
                "jdbc:postgresql://localhost:5432/db?dbname=other",
                "jdbc:postgresql://localhost:5432/db?gsslib=evil",
                "jdbc:postgresql://localhost:5432/db?host=10.0.0.5",
                "jdbc:postgresql://localhost:5432/db?jaasApplicationName=evil",
                "jdbc:postgresql://localhost:5432/db?jaasLogin=true",
                "jdbc:postgresql://localhost:5432/db?kerberosServerName=attacker",
                "jdbc:postgresql://localhost:5432/db?loggerFile=/tmp/evil.log",
                "jdbc:postgresql://localhost:5432/db?loggerLevel=TRACE",
                "jdbc:postgresql://localhost:5432/db?options=-c%20statement_timeout=1",
                "jdbc:postgresql://localhost:5432/db?PGDBNAME=other",
                "jdbc:postgresql://localhost:5432/db?PGHOST=169.254.169.254",
                "jdbc:postgresql://localhost:5432/db?PGPORT=5433",
                "jdbc:postgresql://localhost:5432/db?port=5433",
                "jdbc:postgresql://localhost:5432/db?service=prod",
                "jdbc:postgresql://localhost:5432/db?socketFactory=com.evil.Factory",
                "jdbc:postgresql://localhost:5432/db?socketFactoryArg=something",
                "jdbc:postgresql://localhost:5432/db?sslcert=/tmp/cert",
                "jdbc:postgresql://localhost:5432/db?sslfactory=org.example.EvilFactory",
                "jdbc:postgresql://localhost:5432/db?sslfactoryarg=something",
                "jdbc:postgresql://localhost:5432/db?sslhostnameverifier=com.evil.Verifier",
                "jdbc:postgresql://localhost:5432/db?sslkey=/tmp/key",
                "jdbc:postgresql://localhost:5432/db?sslmode=disable",
                "jdbc:postgresql://localhost:5432/db?sslpassword=correct-horse",
                "jdbc:postgresql://localhost:5432/db?sslpasswordcallback=com.evil.Callback",
                "jdbc:postgresql://localhost:5432/db?sslrootcert=/etc/passwd",
                "jdbc:postgresql://localhost:5432/db?sspiServiceClass=evil",
                "jdbc:postgresql://localhost:5432/db?useSpnego=true",
                "jdbc:postgresql://localhost:5432/db?xmlFactoryFactory=com.evil.GadgetFactory"
            })
    @DisplayName("Known dangerous parameters are rejected with dangerous parameter message")
    void shouldRejectDangerousParameters(String url) {
        assertThatThrownBy(() -> PostgresJdbcUrlValidator.validate(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Dangerous JDBC connection parameter");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "jdbc:postgresql://localhost:5432/db?passfile=/home/user/.pgpass",
                "jdbc:postgresql://localhost:5432/db?unknownDangerousParam=secretValue",
                "jdbc:postgresql://localhost:5432/db?password=hunter2",
                "jdbc:postgresql://localhost:5432/db?user=postgres",
                "jdbc:postgresql://localhost:5432/db?charSet=UTF8",
                "jdbc:postgresql://localhost:5432/db?passfile"
            })
    @DisplayName("Unlisted parameters are rejected by the allowlist without echoing values")
    void shouldRejectUnlistedParametersWithoutLeakingValues(String url) {
        assertThatThrownBy(() -> PostgresJdbcUrlValidator.validate(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported JDBC connection parameter")
                .hasMessageNotContaining("secretValue")
                .hasMessageNotContaining("hunter2")
                .hasMessageNotContaining(".pgpass");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "jdbc:postgresql://localhost:5432/db?sslmode=allow",
                "jdbc:postgresql://localhost:5432/db?sslmode=bogus"
            })
    @DisplayName("Unsafe or unknown sslmode values are rejected")
    void shouldRejectUnsupportedSslModes(String url) {
        assertThatThrownBy(() -> PostgresJdbcUrlValidator.validate(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported sslmode value");
    }

    @Test
    @DisplayName("Parameter names are matched case-insensitively under Turkish locale")
    void shouldMatchParametersRegardlessOfLocale() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertThatThrownBy(
                            () ->
                                    PostgresJdbcUrlValidator.validate(
                                            "jdbc:postgresql://localhost:5432/db?LOGGERFILE=/tmp/pwn"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("loggerfile");
            assertThatThrownBy(
                            () ->
                                    PostgresJdbcUrlValidator.validate(
                                            "jdbc:postgresql://localhost:5432/db?SSLMODE=DISABLE"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("sslmode");
            assertThatCode(
                            () ->
                                    PostgresJdbcUrlValidator.validate(
                                            "jdbc:postgresql://localhost:5432/db?LOGINTIMEOUT=5"))
                    .doesNotThrowAnyException();
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    @DisplayName("Dangerous parameters are reported ahead of unlisted ones without leaking values")
    void shouldReportDangerousParameterWithoutLeakingValues() {
        String url = "jdbc:postgresql://localhost:5432/db?password=hunter2&sslpassword=topsecret";
        assertThatThrownBy(() -> PostgresJdbcUrlValidator.validate(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sslpassword")
                .hasMessageNotContaining("topsecret")
                .hasMessageNotContaining("hunter2");
    }

    @Test
    @DisplayName("Empty or null DNS responses are rejected fail-closed")
    void shouldRejectEmptyDnsResolution() {
        PostgresJdbcUrlValidator.HostResolver emptyResolver = host -> new InetAddress[0];
        assertThatThrownBy(
                        () ->
                                PostgresJdbcUrlValidator.validate(
                                        "jdbc:postgresql://localhost:5432/db", emptyResolver))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no addresses");

        PostgresJdbcUrlValidator.HostResolver nullResolver = host -> null;
        assertThatThrownBy(
                        () ->
                                PostgresJdbcUrlValidator.validate(
                                        "jdbc:postgresql://localhost:5432/db", nullResolver))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no addresses");
    }
}
