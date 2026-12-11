package dev.jvmmcp.core.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import com.sun.tools.attach.VirtualMachine;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ActuatorProbeAuthTest {

    private static final String BEANS_JSON = "{\"contexts\":{\"app\":{\"beans\":{}}}}";

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
    private final List<String> requestedPaths = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(
                "/",
                exchange -> {
                    requestedPaths.add(exchange.getRequestURI().getPath());
                    lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));

                    String path = exchange.getRequestURI().getPath();
                    boolean servesBeans =
                            path.equals("/actuator/beans") || path.equals("/management/beans");
                    byte[] body =
                            (servesBeans ? BEANS_JSON : "not found")
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(servesBeans ? 200 : 404, body.length);
                    try (java.io.OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    @DisplayName("Basic auth sends an Authorization header with base64(user:password)")
    void shouldSendBasicAuthHeader() {
        ActuatorProbe probe = new ActuatorProbe(ActuatorAuth.basic("admin", "s3cret", false));

        Optional<String> json = probe.fetchFromUrl(baseUrl);

        String expected =
                "Basic "
                        + Base64.getEncoder()
                                .encodeToString("admin:s3cret".getBytes(StandardCharsets.UTF_8));
        assertThat(json).contains(BEANS_JSON);
        assertThat(lastAuthHeader.get()).isEqualTo(expected);
    }

    @Test
    @DisplayName("Bearer token sends 'Authorization: Bearer <token>'")
    void shouldSendBearerHeader() {
        ActuatorProbe probe = new ActuatorProbe(ActuatorAuth.bearer("abc.def.ghi", false));

        Optional<String> json = probe.fetchFromUrl(baseUrl);

        assertThat(json).isPresent();
        assertThat(lastAuthHeader.get()).isEqualTo("Bearer abc.def.ghi");
    }

    @Test
    @DisplayName("No credentials means no Authorization header")
    void shouldNotSendHeaderWithoutCredentials() {
        ActuatorProbe probe = new ActuatorProbe();

        Optional<String> json = probe.fetchFromUrl(baseUrl);

        assertThat(json).isPresent();
        assertThat(lastAuthHeader.get()).isNull();
    }

    @Test
    @DisplayName("probePort propagates the Authorization header too")
    void shouldSendHeaderOnProbePort() {
        ActuatorProbe probe = new ActuatorProbe(ActuatorAuth.bearer("tok", false));

        Optional<String> json = probe.probePort(server.getAddress().getPort());

        assertThat(json).isPresent();
        assertThat(lastAuthHeader.get()).isEqualTo("Bearer tok");
    }

    @Test
    @DisplayName("Falls back to /beans when the app uses a custom management base path")
    void shouldTryCustomBasePathUrl() {
        // server only serves /management/beans and /actuator/beans; a full custom URL is used as-is
        ActuatorProbe probe = new ActuatorProbe(ActuatorAuth.bearer("tok", false));

        Optional<String> json = probe.fetchFromUrl(baseUrl + "/management/beans");

        assertThat(json).contains(BEANS_JSON);
        assertThat(requestedPaths).containsExactly("/management/beans");
    }

    @Test
    @DisplayName("Base URL tries /actuator/beans first, then /beans")
    void shouldBuildCandidateUrls() {
        assertThat(ActuatorProbe.candidateBeansUrls("https://host:8443/"))
                .containsExactly("https://host:8443/actuator/beans", "https://host:8443/beans");
        assertThat(ActuatorProbe.candidateBeansUrls("https://host/management/beans"))
                .containsExactly("https://host/management/beans");
        assertThat(ActuatorProbe.candidateBeansUrls("https://host/actuator"))
                .containsExactly("https://host/actuator/beans");
    }

    @Test
    @DisplayName(
            "Auth validation rejects Basic + Bearer together and half-filled Basic credentials")
    void shouldValidateCombinations() {
        assertThat(new ActuatorAuth("u", "p", "tok", false).validate()).isPresent();
        assertThat(new ActuatorAuth("u", null, null, false).validate()).isPresent();
        assertThat(new ActuatorAuth(null, "p", null, false).validate()).isPresent();
        assertThat(ActuatorAuth.basic("u", "p", false).validate()).isEmpty();
        assertThat(ActuatorAuth.bearer("tok", false).validate()).isEmpty();
        assertThat(ActuatorAuth.NONE.validate()).isEmpty();
    }

    @Test
    @DisplayName("toString never leaks the password or token")
    void shouldNotLeakSecretsInToString() {
        assertThat(ActuatorAuth.basic("admin", "s3cret", false).toString())
                .doesNotContain("s3cret");
        assertThat(ActuatorAuth.bearer("supersecrettoken", false).toString())
                .doesNotContain("supersecrettoken");
    }

    @Test
    @DisplayName("probe(vm) never sends Authorization to fallback ports not declared on the JVM")
    @SuppressWarnings("unchecked")
    void shouldNotSendAuthorizationToFallbackPorts() throws Exception {
        VirtualMachine vm = mock(VirtualMachine.class);
        when(vm.getSystemProperties()).thenReturn(new Properties());
        when(vm.getAgentProperties()).thenReturn(new Properties());

        HttpClient mockHttpClient = mock(HttpClient.class);
        HttpResponse<String> unauthorizedResponse = mock(HttpResponse.class);
        when(unauthorizedResponse.statusCode()).thenReturn(401);
        when(mockHttpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(
                        java.util.concurrent.CompletableFuture.completedFuture(
                                unauthorizedResponse));

        ActuatorProbe probe =
                new ActuatorProbe(mockHttpClient, ActuatorAuth.bearer("secret-tok", false));

        Optional<ActuatorProbe.ProbeResult> result = probe.probe(vm);

        assertThat(result).isEmpty();
        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(mockHttpClient, atLeastOnce())
                .sendAsync(requestCaptor.capture(), any(HttpResponse.BodyHandler.class));
        assertThat(requestCaptor.getAllValues())
                .allSatisfy(req -> assertThat(req.headers().firstValue("Authorization")).isEmpty());
    }

    @Test
    @DisplayName("probe(vm) probes explicit JVM port unauthenticated first, then retries on 401")
    void shouldSendAuthorizationOnExplicitVmPortAfterChallenge() throws Exception {
        List<Optional<String>> authHeaders = new CopyOnWriteArrayList<>();
        HttpServer authServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authServer.createContext(
                "/actuator/beans",
                exchange -> {
                    String auth = exchange.getRequestHeaders().getFirst("Authorization");
                    authHeaders.add(Optional.ofNullable(auth));
                    if ("Bearer secret-tok".equals(auth)) {
                        byte[] body = BEANS_JSON.getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length);
                        try (OutputStream os = exchange.getResponseBody()) {
                            os.write(body);
                        }
                    } else {
                        exchange.sendResponseHeaders(401, -1);
                        exchange.close();
                    }
                });
        authServer.start();
        try {
            int authPort = authServer.getAddress().getPort();
            VirtualMachine vm = mock(VirtualMachine.class);
            Properties sysProps = new Properties();
            sysProps.setProperty("server.port", String.valueOf(authPort));
            when(vm.getSystemProperties()).thenReturn(sysProps);
            when(vm.getAgentProperties()).thenReturn(new Properties());

            ActuatorProbe probe = new ActuatorProbe(ActuatorAuth.bearer("secret-tok", false));
            Optional<ActuatorProbe.ProbeResult> result = probe.probe(vm);

            assertThat(result).isPresent();
            assertThat(result.get().rawJson()).isEqualTo(BEANS_JSON);
            assertThat(authHeaders)
                    .containsExactly(Optional.empty(), Optional.of("Bearer secret-tok"));
        } finally {
            authServer.stop(0);
        }
    }

    @Test
    @DisplayName("probe(vm) omits Authorization on explicit JVM port when unauthenticated succeeds")
    void shouldOmitAuthorizationWhenExplicitPortIsPublic() throws Exception {
        VirtualMachine vm = mock(VirtualMachine.class);
        Properties sysProps = new Properties();
        sysProps.setProperty(
                "management.server.port", String.valueOf(server.getAddress().getPort()));
        when(vm.getSystemProperties()).thenReturn(sysProps);
        when(vm.getAgentProperties()).thenReturn(new Properties());

        ActuatorProbe probe = new ActuatorProbe(ActuatorAuth.bearer("secret-tok", false));
        Optional<ActuatorProbe.ProbeResult> result = probe.probe(vm);

        assertThat(result).isPresent();
        assertThat(result.get().rawJson()).isEqualTo(BEANS_JSON);
        assertThat(lastAuthHeader.get()).isNull();
    }
}
