package dev.jvmmcp.core.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import com.sun.tools.attach.VirtualMachine;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.X509ExtendedTrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ActuatorProbeTest {

    private static final String BEANS_PAYLOAD =
            "{\"contexts\":{\"application\":{\"beans\":{\"userService\":{}}}}}";
    private static final String NON_BEANS_PAYLOAD =
            "<html><body>Sign in to view beans</body></html>";

    private HttpServer server;
    private HttpsServer httpsServer;
    private final AtomicReference<String> negotiatedProtocol = new AtomicReference<>();
    private int port;

    @Mock private VirtualMachine virtualMachine;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        if (httpsServer != null) {
            httpsServer.stop(0);
        }
    }

    /**
     * Starts a local HTTPS server (self-signed test keystore) that serves the beans payload on
     * /actuator/beans, and returns its port. When {@code enabledProtocols} is non-empty, the server
     * only accepts those TLS protocol versions; otherwise the JDK defaults apply. The protocol
     * negotiated for the most recent request is recorded in {@link #negotiatedProtocol}.
     */
    private int startHttpsBeansServer(String... enabledProtocols) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in =
                ActuatorProbeTest.class.getResourceAsStream("/actuator-test-keystore.p12")) {
            assertThat(in).as("test keystore resource").isNotNull();
            ks.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);

        httpsServer =
                HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        if (enabledProtocols.length == 0) {
            httpsServer.setHttpsConfigurator(new HttpsConfigurator(ctx));
        } else {
            httpsServer.setHttpsConfigurator(
                    new HttpsConfigurator(ctx) {
                        @Override
                        public void configure(HttpsParameters params) {
                            SSLParameters sslParams = getSSLContext().getDefaultSSLParameters();
                            sslParams.setProtocols(enabledProtocols);
                            params.setSSLParameters(sslParams);
                        }
                    });
        }
        httpsServer.createContext(
                "/actuator/beans",
                exchange -> {
                    negotiatedProtocol.set(
                            ((HttpsExchange) exchange).getSSLSession().getProtocol());
                    byte[] body = BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (java.io.OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        httpsServer.start();
        return httpsServer.getAddress().getPort();
    }

    @Test
    @DisplayName("probe returns empty when VirtualMachine is null")
    void shouldReturnEmptyWhenVmIsNull() {
        ActuatorProbe probe = new ActuatorProbe();
        assertThat(probe.probe(null)).isEmpty();
    }

    @Test
    @DisplayName("probe extracts candidate ports from VM properties and succeeds on active port")
    void shouldProbeActivePortFromVmProperties() throws Exception {
        server.createContext(
                "/actuator/beans",
                exchange -> {
                    byte[] body = BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (java.io.OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        server.start();

        Properties sysProps = new Properties();
        sysProps.setProperty("management.server.port", String.valueOf(port));
        sysProps.setProperty("server.port", "8080");
        sysProps.setProperty("local.management.port", "-1");
        sysProps.setProperty("local.server.port", "invalid-port");

        Properties agentProps = new Properties();
        agentProps.setProperty("management.server.port", "999999");
        agentProps.setProperty("server.port", "");

        when(virtualMachine.getSystemProperties()).thenReturn(sysProps);
        when(virtualMachine.getAgentProperties()).thenReturn(agentProps);

        ActuatorProbe probe = new ActuatorProbe();
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);

        assertThat(result).isPresent();
        assertThat(result.get().url()).startsWith("http://127.0.0.1:" + port);
        assertThat(result.get().url()).contains(":" + port + "/actuator/beans");
        assertThat(result.get().rawJson()).isEqualTo(BEANS_PAYLOAD);
    }

    @Test
    @DisplayName("probe reports the matched path (/beans), not a hardcoded /actuator/beans (#279)")
    void shouldReportMatchedPathWhenBeansServedAtRoot() throws Exception {
        // management.endpoints.web.base-path=/ serves beans at /beans while /actuator/beans 404s.
        // Regression for #279: ProbeResult.url() must point at the path that actually responded,
        // otherwise a caller reusing the URL re-requests /actuator/beans and gets a 404.
        server.createContext(
                "/beans",
                exchange -> {
                    byte[] body = BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (java.io.OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        server.start();

        Properties sysProps = new Properties();
        sysProps.setProperty("management.server.port", String.valueOf(port));

        when(virtualMachine.getSystemProperties()).thenReturn(sysProps);
        when(virtualMachine.getAgentProperties()).thenReturn(new Properties());

        ActuatorProbe probe = new ActuatorProbe();
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);

        assertThat(result).isPresent();
        assertThat(result.get().url()).isEqualTo("http://127.0.0.1:" + port + "/beans");
        assertThat(result.get().url()).doesNotContain("/actuator/beans");
        assertThat(result.get().rawJson()).isEqualTo(BEANS_PAYLOAD);
    }

    @Test
    @DisplayName("probe finds a port given only as a --server.port argument in sun.java.command")
    void shouldProbePortFromCommandLineArgument() throws Exception {
        server.createContext(
                "/actuator/beans",
                exchange -> {
                    byte[] body = BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (java.io.OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        server.start();

        Properties sysProps = new Properties();
        sysProps.setProperty(
                "sun.java.command",
                "my-service.jar --spring.profiles.active=prod --server.port=" + port);
        when(virtualMachine.getSystemProperties()).thenReturn(sysProps);
        when(virtualMachine.getAgentProperties()).thenReturn(new Properties());

        Optional<ActuatorProbe.ProbeResult> result = new ActuatorProbe().probe(virtualMachine);

        assertThat(result).isPresent();
        assertThat(result.get().url()).contains(":" + port + "/actuator/beans");
    }

    @Test
    @DisplayName("portsFromCommandLine reads --/-D server and management ports, management first")
    void shouldReadPortsFromCommandLine() {
        assertThat(ActuatorProbe.portsFromCommandLine("my-service.jar --server.port=8085"))
                .containsExactly("8085");
        assertThat(
                        ActuatorProbe.portsFromCommandLine(
                                "my-service.jar --server.port=8085 --management.server.port=9095"))
                .containsExactly("9095", "8085");
        assertThat(ActuatorProbe.portsFromCommandLine("com.example.App -Dserver.port=7070"))
                .containsExactly("7070");
        assertThat(
                        ActuatorProbe.portsFromCommandLine(
                                "app.jar --my.server.port=1 --server.portal=2 --server.port"))
                .isEmpty();
        assertThat(ActuatorProbe.portsFromCommandLine(null)).isEmpty();
    }

    @Test
    @DisplayName("probe handles getSystemProperties throwing exception gracefully")
    void shouldHandleVmPropertiesException() throws Exception {
        when(virtualMachine.getSystemProperties())
                .thenThrow(new IOException("Attach read failure"));

        ActuatorProbe probe = new ActuatorProbe();
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);

        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("probe returns empty when target endpoints do not contain beans")
    void shouldReturnEmptyWhenNoBeansPayloadFound() throws Exception {
        server.createContext(
                "/actuator/beans",
                exchange -> {
                    byte[] body = NON_BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();

        Properties sysProps = new Properties();
        sysProps.setProperty("management.server.port", String.valueOf(port));
        when(virtualMachine.getSystemProperties()).thenReturn(sysProps);
        when(virtualMachine.getAgentProperties()).thenReturn(new Properties());

        ActuatorProbe probe = new ActuatorProbe();
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);

        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("probePort falls back to /beans when /actuator/beans returns 404")
    void shouldFallbackToCustomBeansPath() {
        server.createContext(
                "/actuator/beans",
                exchange -> {
                    exchange.sendResponseHeaders(404, 0);
                    exchange.close();
                });
        server.createContext(
                "/beans",
                exchange -> {
                    byte[] body = BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();

        ActuatorProbe probe = new ActuatorProbe();
        Optional<String> json = probe.probePort(port);

        assertThat(json).isPresent();
        assertThat(json.get()).isEqualTo(BEANS_PAYLOAD);
    }

    @Test
    @DisplayName("fetchFromUrl returns empty for unreachable URL")
    void shouldHandleUnreachableUrlInFetch() {
        ActuatorProbe probe = new ActuatorProbe();
        Optional<String> result = probe.fetchFromUrl("http://127.0.0.1:1");
        assertThat(result).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(
            strings = {
                "   ",
                "\t\n",
                "http://169.254.169.254/latest/meta-data",
                "http://192.0.2.1",
                "http://[2001:db8::1]",
                "ftp://127.0.0.1",
                "file:///tmp/beans",
                "gopher://127.0.0.1",
                "127.0.0.1:8080",
                "//127.0.0.1:8080",
                "/actuator/beans",
                "http:///beans",
                "http://127.0.0.1/%zz?token=secret-value",
                "http://user:secret-value@127.0.0.1",
                "http://127.0.0.1?token=secret-value",
                "http://127.0.0.1?",
                "http://127.0.0.1#secret-value",
                "http://127.0.0.1#",
                "http://127.0.0.1?///",
                "http://127.0.0.1#///"
            })
    @DisplayName("fetchFromUrl rejects unsafe URLs before sending any HTTP request")
    void shouldRejectInvalidUrlBeforeSending(String url) {
        HttpClient httpClient = mock(HttpClient.class);
        ActuatorProbe probe = new ActuatorProbe(httpClient);

        assertThatThrownBy(() -> probe.fetchFromUrl(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SSRF Protection:")
                .hasMessageNotContaining("secret-value");
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("fetchFromUrl propagates host rejection during request construction")
    void shouldPropagateRequestValidationFailure() {
        HttpClient httpClient = mock(HttpClient.class);
        ActuatorProbe probe = new ActuatorProbe(httpClient);
        IllegalArgumentException rejection =
                new IllegalArgumentException("SSRF Protection: Host is no longer loopback");

        try (var validator = mockStatic(ActuatorClient.class)) {
            validator
                    .when(() -> ActuatorClient.validateLoopbackHost("127.0.0.1"))
                    .thenAnswer(invocation -> null)
                    .thenThrow(rejection);

            assertThatThrownBy(() -> probe.fetchFromUrl("http://127.0.0.1")).isSameAs(rejection);
            verifyNoInteractions(httpClient);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://127.0.0.1",
                "https://127.0.0.1",
                "HTTP://localhost",
                "HTTPS://[::1]"
            })
    @SuppressWarnings("unchecked")
    void shouldAcceptLoopbackHttpAndHttpsUrls(String url) throws Exception {
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(BEANS_PAYLOAD);
        when(httpClient.sendAsync(
                        org.mockito.ArgumentMatchers.any(HttpRequest.class),
                        org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(response));

        assertThat(new ActuatorProbe(httpClient).fetchFromUrl(url)).contains(BEANS_PAYLOAD);
        var request = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        org.mockito.Mockito.verify(httpClient)
                .sendAsync(request.capture(), org.mockito.ArgumentMatchers.any());
        assertThat(request.getValue().uri().toString()).isEqualTo(url + "/actuator/beans");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t\n"})
    void shouldRejectBlankCandidateBaseUrl(String url) {
        assertThatThrownBy(() -> ActuatorProbe.candidateBeansUrls(url))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/", "///"})
    void shouldNormalizeCandidateBaseUrl(String suffix) {
        assertThat(ActuatorProbe.candidateBeansUrls(" https://host:8443/app" + suffix + " "))
                .containsExactly(
                        "https://host:8443/app/actuator/beans", "https://host:8443/app/beans");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/beans", "/actuator/beans", "/management/beans"})
    void shouldPreserveDirectBeansUrlAfterTrimmingSlashes(String path) {
        assertThat(ActuatorProbe.candidateBeansUrls(" http://localhost:8080" + path + "/// "))
                .containsExactly("http://localhost:8080" + path);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator", "/actuator/", "/actuator///", "/app/actuator"})
    void shouldNotDuplicateActuatorSegmentWhenBaseUrlEndsWithActuator(String path) {
        String expected = "http://localhost:8080" + path.replaceAll("/+$", "") + "/beans";

        assertThat(ActuatorProbe.candidateBeansUrls(" http://localhost:8080" + path + " "))
                .containsExactly(expected);
    }

    @Test
    void shouldFetchNormalizedContextPathWithFallback() {
        List<String> paths = new CopyOnWriteArrayList<>();
        server.createContext(
                "/",
                exchange -> {
                    String path = exchange.getRequestURI().getPath();
                    paths.add(path);
                    byte[] body = BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(
                            path.equals("/app/beans") ? 200 : 404, body.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(body);
                    }
                });
        server.start();

        assertThat(new ActuatorProbe().fetchFromUrl(" http://127.0.0.1:" + port + "/app/// "))
                .contains(BEANS_PAYLOAD);
        assertThat(paths).containsExactly("/app/actuator/beans", "/app/beans");
    }

    @Test
    @DisplayName("fetchFromUrl preserves the original hostname in the Host header")
    void shouldPreserveHostnameWhenFetchingFromUrl() {
        AtomicReference<String> hostHeader = new AtomicReference<>();
        server.createContext(
                "/actuator/beans",
                exchange -> {
                    hostHeader.set(exchange.getRequestHeaders().getFirst("Host"));
                    byte[] body = BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (java.io.OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        server.start();

        ActuatorProbe probe = new ActuatorProbe();
        Optional<String> result = probe.fetchFromUrl("http://localhost:" + port);

        assertThat(result).contains(BEANS_PAYLOAD);
        assertThat(hostHeader.get()).isEqualTo("localhost:" + port);
    }

    @Test
    @DisplayName("Insecure TLS configuration properly initialises TrustAllManager methods")
    void shouldInitializeInsecureTlsContext() throws Exception {
        ActuatorAuth auth = new ActuatorAuth(null, null, null, true);
        ActuatorProbe probe = new ActuatorProbe(auth);
        assertThat(probe).isNotNull();

        X509ExtendedTrustManager manager = new ActuatorTlsSupport.TrustAllManager();

        manager.checkClientTrusted(new X509Certificate[0], "RSA");
        manager.checkServerTrusted(new X509Certificate[0], "RSA");
        manager.checkClientTrusted(new X509Certificate[0], "RSA", (Socket) null);
        manager.checkServerTrusted(new X509Certificate[0], "RSA", (Socket) null);
        manager.checkClientTrusted(new X509Certificate[0], "RSA", (SSLEngine) null);
        manager.checkServerTrusted(new X509Certificate[0], "RSA", (SSLEngine) null);
        assertThat(manager.getAcceptedIssuers()).isEmpty();
    }

    @Test
    @DisplayName("Custom HttpClient and null ActuatorAuth constructors initialize reliably")
    void shouldSupportAlternativeConstructors() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        ActuatorProbe probe1 = new ActuatorProbe(client);
        ActuatorProbe probe2 = new ActuatorProbe(client, null);
        ActuatorProbe probe3 = new ActuatorProbe((ActuatorAuth) null);

        assertThat(probe1).isNotNull();
        assertThat(probe2).isNotNull();
        assertThat(probe3).isNotNull();
    }

    @Test
    @DisplayName("ActuatorAuth accessors and credential state")
    void shouldVerifyActuatorAuthProperties() {
        ActuatorAuth basic = ActuatorAuth.basic("admin", "pass", true);
        assertThat(basic.hasCredentials()).isTrue();
        assertThat(basic.insecure()).isTrue();

        ActuatorAuth bearer = ActuatorAuth.bearer("jwt-token", true);
        assertThat(bearer.hasCredentials()).isTrue();
        assertThat(bearer.insecure()).isTrue();

        ActuatorAuth none = ActuatorAuth.NONE;
        assertThat(none.hasCredentials()).isFalse();
        assertThat(none.insecure()).isFalse();
    }

    @Test
    @DisplayName("ActuatorAuth handles empty/null strings gracefully")
    void shouldHandleEmptyAuthStrings() {
        ActuatorAuth nullPass = ActuatorAuth.basic("admin", null, false);
        assertThat(nullPass.hasCredentials()).isFalse();

        ActuatorAuth emptyPass = ActuatorAuth.basic("admin", "", false);
        assertThat(emptyPass.hasCredentials()).isFalse();

        ActuatorAuth blankUser = ActuatorAuth.basic("   ", "pass", false);
        assertThat(blankUser.hasCredentials()).isFalse();

        ActuatorAuth blankToken = ActuatorAuth.bearer("   ", false);
        assertThat(blankToken.hasCredentials()).isFalse();
    }

    @Test
    @DisplayName("probe returns empty on 200 but body does not contain beans")
    void shouldReturnEmptyOn200WithoutBeans() throws Exception {
        server.createContext(
                "/actuator/beans",
                exchange -> {
                    byte[] body = NON_BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });

        Properties agentProps = new Properties();
        agentProps.setProperty("server.port", String.valueOf(port));
        when(virtualMachine.getAgentProperties()).thenReturn(agentProps);

        ActuatorProbe probe = new ActuatorProbe();

        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);
        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("probe returns empty on 200 but null body")
    void shouldReturnEmptyOn200NullBody() throws Exception {
        server.createContext(
                "/actuator/beans",
                exchange -> {
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                });

        Properties agentProps = new Properties();
        agentProps.setProperty("server.port", String.valueOf(port));
        when(virtualMachine.getAgentProperties()).thenReturn(agentProps);

        ActuatorProbe probe = new ActuatorProbe();

        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);
        assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("probe throws on GeneralSecurityException")
    void shouldThrowOnGeneralSecurityException() {
        try (org.mockito.MockedStatic<javax.net.ssl.SSLContext> sslStatic =
                org.mockito.Mockito.mockStatic(
                        javax.net.ssl.SSLContext.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            sslStatic
                    .when(() -> javax.net.ssl.SSLContext.getInstance("TLSv1.3"))
                    .thenThrow(new java.security.NoSuchAlgorithmException("Simulated"));

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> new ActuatorProbe(ActuatorAuth.basic("a", "b", true)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Unable to initialise insecure TLS context");
        }
    }

    // ---------------------------------------------------------------------
    // Issue #88: HTTPS-secured Actuator discovery
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("probePort discovers an HTTPS actuator when insecure is enabled")
    void shouldDiscoverHttpsEndpointWhenInsecure() throws Exception {
        int httpsPort = startHttpsBeansServer();

        ActuatorProbe probe = new ActuatorProbe(new ActuatorAuth(null, null, null, true));
        Optional<String> json = probe.probePort(httpsPort);

        assertThat(json).isPresent();
        assertThat(json.get()).isEqualTo(BEANS_PAYLOAD);
    }

    @Test
    @DisplayName("probePort discovers a TLS 1.3-only HTTPS actuator when insecure is enabled")
    void shouldDiscoverTls13OnlyHttpsEndpointWhenInsecure() throws Exception {
        int httpsPort = startHttpsBeansServer("TLSv1.3");

        ActuatorProbe probe = new ActuatorProbe(new ActuatorAuth(null, null, null, true));
        Optional<String> json = probe.probePort(httpsPort);

        assertThat(json).contains(BEANS_PAYLOAD);
        assertThat(negotiatedProtocol.get()).isEqualTo("TLSv1.3");
    }

    @Test
    @DisplayName("probePort discovers a TLS 1.2-only HTTPS actuator when insecure is enabled")
    void shouldDiscoverTls12OnlyHttpsEndpointWhenInsecure() throws Exception {
        int httpsPort = startHttpsBeansServer("TLSv1.2");

        ActuatorProbe probe = new ActuatorProbe(new ActuatorAuth(null, null, null, true));
        Optional<String> json = probe.probePort(httpsPort);

        assertThat(json).contains(BEANS_PAYLOAD);
        assertThat(negotiatedProtocol.get()).isEqualTo("TLSv1.2");
    }

    @Test
    @DisplayName(
            "probe reports an https:// URL when TLS is hinted via management.server.ssl.enabled")
    void shouldReportHttpsUrlFromSslHint() throws Exception {
        int httpsPort = startHttpsBeansServer();

        Properties sysProps = new Properties();
        sysProps.setProperty("management.server.port", String.valueOf(httpsPort));
        sysProps.setProperty("management.server.ssl.enabled", "true");
        when(virtualMachine.getSystemProperties()).thenReturn(sysProps);
        when(virtualMachine.getAgentProperties()).thenReturn(new Properties());

        ActuatorProbe probe = new ActuatorProbe(new ActuatorAuth(null, null, null, true));
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);

        assertThat(result).isPresent();
        assertThat(result.get().url())
                .isEqualTo("https://127.0.0.1:" + httpsPort + "/actuator/beans");
        assertThat(result.get().rawJson()).isEqualTo(BEANS_PAYLOAD);
    }

    @Test
    @DisplayName("probe finds HTTPS actuator even without an SSL hint (fallback)")
    void shouldFallBackToHttpsWithoutHint() throws Exception {
        int httpsPort = startHttpsBeansServer();

        Properties sysProps = new Properties();
        sysProps.setProperty("server.port", String.valueOf(httpsPort));
        when(virtualMachine.getSystemProperties()).thenReturn(sysProps);
        when(virtualMachine.getAgentProperties()).thenReturn(new Properties());

        ActuatorProbe probe = new ActuatorProbe(new ActuatorAuth(null, null, null, true));
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);

        assertThat(result).isPresent();
        assertThat(result.get().url()).startsWith("https://127.0.0.1:" + httpsPort);
    }

    @Test
    @DisplayName("management port inherits server.ssl.enabled when not overridden")
    void shouldInheritServerSslHintForManagementPort() throws Exception {
        int httpsPort = startHttpsBeansServer();

        Properties sysProps = new Properties();
        sysProps.setProperty("management.server.port", String.valueOf(httpsPort));
        sysProps.setProperty("server.ssl.enabled", "true");
        when(virtualMachine.getSystemProperties()).thenReturn(sysProps);
        when(virtualMachine.getAgentProperties()).thenReturn(new Properties());

        ActuatorProbe probe = new ActuatorProbe(new ActuatorAuth(null, null, null, true));
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);

        assertThat(result).isPresent();
        assertThat(result.get().url()).startsWith("https://");
    }

    @Test
    @DisplayName("probePort does not trust a self-signed HTTPS endpoint without insecure")
    void shouldRejectSelfSignedHttpsWithoutInsecure() throws Exception {
        int httpsPort = startHttpsBeansServer();

        ActuatorProbe probe = new ActuatorProbe();
        assertThat(probe.probePort(httpsPort)).isEmpty();
    }

    @Test
    @DisplayName("probePort returns empty quickly when nothing is listening")
    void shouldReturnEmptyWhenPortClosed() {
        ActuatorProbe probe = new ActuatorProbe();
        assertThat(probe.probePort(1)).isEmpty();
    }

    @Test
    @DisplayName("probe detects management TLS enabled through CLI arguments")
    void shouldDetectManagementSslFromCommandLine() throws Exception {
        int httpsPort = startHttpsBeansServer();

        Properties sysProps = new Properties();
        sysProps.setProperty(
                "sun.java.command",
                "my-service.jar --management.server.port="
                        + httpsPort
                        + " --management.server.ssl.enabled=true");

        when(virtualMachine.getSystemProperties()).thenReturn(sysProps);
        when(virtualMachine.getAgentProperties()).thenReturn(new Properties());

        ActuatorProbe probe = new ActuatorProbe(new ActuatorAuth(null, null, null, true));
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);

        assertThat(result).isPresent();
        assertThat(result.get().url())
                .isEqualTo("https://127.0.0.1:" + httpsPort + "/actuator/beans");
    }

    @Test
    @DisplayName("probe detects server TLS enabled through CLI arguments")
    void shouldDetectServerSslFromCommandLine() throws Exception {
        int httpsPort = startHttpsBeansServer();

        Properties sysProps = new Properties();
        sysProps.setProperty(
                "sun.java.command",
                "my-service.jar --server.port=" + httpsPort + " --server.ssl.enabled=true");

        when(virtualMachine.getSystemProperties()).thenReturn(sysProps);
        when(virtualMachine.getAgentProperties()).thenReturn(new Properties());

        ActuatorProbe probe = new ActuatorProbe(new ActuatorAuth(null, null, null, true));
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(virtualMachine);

        assertThat(result).isPresent();
        assertThat(result.get().url()).startsWith("https://127.0.0.1:" + httpsPort);
    }

    @Test
    @DisplayName("probe does not follow HTTP redirects")
    void shouldNotFollowHttpRedirects() throws Exception {
        AtomicInteger redirectedRequests = new AtomicInteger();

        server.createContext(
                "/actuator/beans",
                exchange -> {
                    exchange.getResponseHeaders()
                            .add("Location", "http://127.0.0.1:" + port + "/redirect-target");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });

        server.createContext(
                "/redirect-target",
                exchange -> {
                    redirectedRequests.incrementAndGet();
                    byte[] body = BEANS_PAYLOAD.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (java.io.OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });

        server.start();

        ActuatorProbe probe = new ActuatorProbe();
        Optional<String> result = probe.fetchFromUrl("http://127.0.0.1:" + port);

        assertThat(result).isEmpty();
        assertThat(redirectedRequests.get()).isZero();
    }

    @Test
    @DisplayName("fetchFromUrl rejects non-localhost domains to prevent DNS rebinding")
    void shouldRejectArbitraryDomainsAgainstDnsRebinding() {
        ActuatorProbe probe = new ActuatorProbe();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> probe.fetchFromUrl("http://localtest.me:8080"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(
                        "SSRF Protection: Actuator URL host must be localhost or a literal loopback IP");
    }
}
