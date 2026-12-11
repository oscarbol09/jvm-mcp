package dev.jvmmcp.core.jmx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

import com.sun.tools.attach.VirtualMachine;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.lang.reflect.UndeclaredThrowableException;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.management.InstanceNotFoundException;
import javax.management.MBeanException;
import javax.management.MBeanServer;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXConnectorServerFactory;
import javax.management.remote.JMXServiceURL;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class JmxConnectionManagerTest {

    @Test
    @DisplayName("connecting to the current PID retains and detaches the attached VM")
    void shouldDetachAttachedVmWhenConnectingToCurrentPid() throws Exception {
        VirtualMachine vm = mock(VirtualMachine.class);

        JmxConnectionManager manager =
                JmxConnectionManager.connect(vm, ProcessHandle.current().pid());
        manager.close();

        verify(vm).detach();
    }

    @Mock private VirtualMachine virtualMachine;

    @Test
    @DisplayName("connectLocal connects to platform MBeanServer with current process PID")
    void shouldConnectToLocalJvm() {
        long currentPid = ProcessHandle.current().pid();

        try (JmxConnectionManager manager = JmxConnectionManager.connectLocal()) {
            assertThat(manager).isNotNull();
            assertThat(manager.getPid()).isEqualTo(currentPid);
            assertThat(manager.getMBeanServerConnection()).isNotNull();
        }
    }

    @Test
    @DisplayName("connect throws IllegalArgumentException when VirtualMachine is null")
    void shouldThrowWhenVirtualMachineIsNull() {
        assertThatThrownBy(() -> JmxConnectionManager.connect(null, 12345L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("VirtualMachine cannot be null");
    }

    @Test
    @DisplayName("connect returns local connection when PID matches current process PID")
    void shouldReturnLocalConnectionWhenPidMatchesSelf() throws IOException {
        long currentPid = ProcessHandle.current().pid();

        try (JmxConnectionManager manager =
                JmxConnectionManager.connect(virtualMachine, currentPid)) {
            assertThat(manager.getPid()).isEqualTo(currentPid);
            assertThat(manager.getMBeanServerConnection()).isNotNull();
        }
    }

    @Test
    @DisplayName("resolveConnectorAddress returns existing agent property address")
    void shouldResolveAddressFromExistingAgentProperties() throws IOException {
        Properties agentProps = new Properties();
        agentProps.setProperty(
                "com.sun.management.jmxremote.localConnectorAddress",
                "service:jmx:rmi:///jndi/rmi://localhost:9999/jmxrmi");
        when(virtualMachine.getAgentProperties()).thenReturn(agentProps);

        String address = JmxConnectionManager.resolveConnectorAddress(virtualMachine);
        assertThat(address).isEqualTo("service:jmx:rmi:///jndi/rmi://localhost:9999/jmxrmi");
    }

    @Test
    @DisplayName("resolveConnectorAddress starts local management agent when not running")
    void shouldStartLocalManagementAgent() throws Exception {
        Properties emptyProps = new Properties();
        when(virtualMachine.getAgentProperties()).thenReturn(emptyProps);
        when(virtualMachine.startLocalManagementAgent())
                .thenReturn("service:jmx:rmi:///jndi/rmi://localhost:8888/jmxrmi");

        String address = JmxConnectionManager.resolveConnectorAddress(virtualMachine);
        assertThat(address).isEqualTo("service:jmx:rmi:///jndi/rmi://localhost:8888/jmxrmi");
    }

    @Test
    @DisplayName(
            "resolveConnectorAddress falls back to re-checking properties after agent start fails")
    void shouldHandleStartAgentExceptionAndRecheckProps() throws Exception {
        Properties initialProps = new Properties();
        Properties updatedProps = new Properties();
        updatedProps.setProperty(
                "com.sun.management.jmxremote.localConnectorAddress",
                "service:jmx:rmi:///jndi/rmi://localhost:7777/jmxrmi");

        when(virtualMachine.getAgentProperties()).thenReturn(initialProps, updatedProps);
        when(virtualMachine.startLocalManagementAgent())
                .thenThrow(new IOException("Agent start failed"));

        String address = JmxConnectionManager.resolveConnectorAddress(virtualMachine);
        assertThat(address).isEqualTo("service:jmx:rmi:///jndi/rmi://localhost:7777/jmxrmi");
    }

    @Test
    @DisplayName("connect preserves management-agent startup failure as the cause")
    void shouldPreserveManagementAgentStartupFailure() throws Exception {
        Properties emptyProps = new Properties();
        IOException agentFailure = new IOException("agent startup failed");
        when(virtualMachine.getAgentProperties()).thenReturn(emptyProps);
        when(virtualMachine.startLocalManagementAgent()).thenThrow(agentFailure);

        Throwable thrown =
                catchThrowable(() -> JmxConnectionManager.connect(virtualMachine, 12345L));
        assertThat(thrown)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Failed to establish local JMX connection");
        assertThat(thrown.getCause()).isSameAs(agentFailure);
    }

    @Test
    @DisplayName("connect establishes live remote connection when connector address is valid")
    void shouldConnectViaRemoteConnectorAddress() throws Exception {
        MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
        JMXServiceURL serviceUrl = new JMXServiceURL("service:jmx:rmi://127.0.0.1");
        JMXConnectorServer connectorServer =
                JMXConnectorServerFactory.newJMXConnectorServer(serviceUrl, null, mbs);
        connectorServer.start();

        try {
            Properties props = new Properties();
            props.setProperty(
                    "com.sun.management.jmxremote.localConnectorAddress",
                    connectorServer.getAddress().toString());
            when(virtualMachine.getAgentProperties()).thenReturn(props);

            try (JmxConnectionManager manager =
                    JmxConnectionManager.connect(virtualMachine, 888888L)) {
                assertThat(manager.getPid()).isEqualTo(888888L);
                assertThat(manager.getMBeanServerConnection()).isNotNull();
            }
        } finally {
            connectorServer.stop();
        }
    }

    @Test
    @DisplayName("connect closes a connector when obtaining its MBean connection fails")
    void shouldCloseConnectorWhenConnectionInitializationFails() throws Exception {
        Properties props = new Properties();
        props.setProperty(
                "com.sun.management.jmxremote.localConnectorAddress",
                "service:jmx:rmi:///jndi/rmi://localhost:9999/jmxrmi");
        when(virtualMachine.getAgentProperties()).thenReturn(props);

        JMXConnector connector = mock(JMXConnector.class);
        IOException connectionFailure = new IOException("connection initialization failed");
        when(connector.getMBeanServerConnection()).thenThrow(connectionFailure);
        IOException closeFailure = new IOException("connector close failed");
        doThrow(closeFailure).when(connector).close();

        Throwable thrown =
                catchThrowable(
                        () ->
                                JmxConnectionManager.connect(
                                        virtualMachine, 12345L, ignored -> connector));
        assertThat(thrown).isSameAs(connectionFailure);
        assertThat(thrown.getSuppressed()).containsExactly(closeFailure);
        verify(connector).close();
    }

    @Test
    @DisplayName("connectWithTimeout returns the connector when it connects before the timeout")
    void shouldReturnConnectorWithinTimeout() throws Exception {
        JMXConnector connector = mock(JMXConnector.class);
        JMXServiceURL url = new JMXServiceURL("service:jmx:rmi:///jndi/rmi://localhost:0/jmxrmi");

        JMXConnector result =
                JmxConnectionManager.connectWithTimeout(
                        url, Duration.ofSeconds(1), ignored -> connector);

        assertThat(result).isSameAs(connector);
        verify(connector, never()).close();
    }

    @ParameterizedTest
    @CsvSource({
        "false, none",
        "true, none",
        "false, checked",
        "true, checked",
        "false, unchecked",
        "true, unchecked"
    })
    void shouldCloseLateConnectorAfterAbandonment(boolean interruptCaller, String closeFailure)
            throws Exception {
        JMXConnector connector = mock(JMXConnector.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        CountDownLatch workerFinished = new CountDownLatch(1);
        doAnswer(
                        invocation -> {
                            closed.countDown();
                            if (closeFailure.equals("checked")) {
                                throw new IOException("close");
                            }
                            if (closeFailure.equals("unchecked")) {
                                throw new IllegalStateException("close");
                            }
                            return null;
                        })
                .when(connector)
                .close();
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
        Thread caller =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    try {
                                        JmxConnectionManager.connectWithTimeout(
                                                new JMXServiceURL("service:jmx:rmi://127.0.0.1"),
                                                interruptCaller
                                                        ? Duration.ofSeconds(10)
                                                        : Duration.ofMillis(200),
                                                ignored -> {
                                                    started.countDown();
                                                    try {
                                                        // Simulate an RMI handshake that ignores
                                                        // cancellation.
                                                        while (true) {
                                                            try {
                                                                release.await();
                                                                break;
                                                            } catch (
                                                                    InterruptedException
                                                                            ignoredInterrupt) {
                                                            }
                                                        }
                                                        return connector;
                                                    } finally {
                                                        workerFinished.countDown();
                                                    }
                                                });
                                        failure.complete(null);
                                    } catch (Throwable e) {
                                        failure.complete(e);
                                    } finally {
                                        interrupted.complete(
                                                Thread.currentThread().isInterrupted());
                                    }
                                });
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            if (interruptCaller) {
                caller.interrupt();
            }
            assertThat(failure.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining(interruptCaller ? "Interrupted" : "Timed out");
            assertThat(interrupted.get(5, TimeUnit.SECONDS)).isEqualTo(interruptCaller);
            verify(connector, never()).close();
            release.countDown();
            assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
            verify(connector).close();
        } finally {
            release.countDown();
            caller.interrupt();
            caller.join(5000);
            assertThat(workerFinished.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldPreserveFactoryFailures() throws Exception {
        JMXServiceURL url = new JMXServiceURL("service:jmx:rmi://127.0.0.1");
        for (Exception failure :
                new Exception[] {
                    new IOException("connect"), new IllegalStateException("connect")
                }) {
            assertThat(
                            catchThrowable(
                                    () ->
                                            JmxConnectionManager.connectWithTimeout(
                                                    url,
                                                    Duration.ofSeconds(1),
                                                    ignored -> {
                                                        if (failure instanceof IOException io) {
                                                            throw io;
                                                        }
                                                        throw (RuntimeException) failure;
                                                    })))
                    .isSameAs(failure);
        }
    }

    @Test
    void shouldPreserveInitializationFailureWhenCloseThrowsUnchecked() throws Exception {
        Properties props = new Properties();
        props.setProperty(
                "com.sun.management.jmxremote.localConnectorAddress",
                "service:jmx:rmi://127.0.0.1");
        when(virtualMachine.getAgentProperties()).thenReturn(props);
        JMXConnector connector = mock(JMXConnector.class);
        IOException failure = new IOException("initialization");
        RuntimeException closeFailure = new IllegalStateException("close");
        when(connector.getMBeanServerConnection()).thenThrow(failure);
        doThrow(closeFailure).when(connector).close();
        Throwable thrown =
                catchThrowable(
                        () ->
                                JmxConnectionManager.connect(
                                        virtualMachine, -1, ignored -> connector));
        assertThat(thrown).isSameAs(failure);
        assertThat(thrown.getSuppressed()).containsExactly(closeFailure);
        verify(connector).close();
    }

    @Test
    void shouldDetachWhenConnectorCloseThrowsUnchecked() throws Exception {
        Constructor<JmxConnectionManager> ctor =
                JmxConnectionManager.class.getDeclaredConstructor(
                        long.class,
                        VirtualMachine.class,
                        JMXConnector.class,
                        MBeanServerConnection.class);
        ctor.setAccessible(true);
        JMXConnector connector = mock(JMXConnector.class);
        RuntimeException failure = new IllegalStateException("close");
        doThrow(failure).when(connector).close();
        doThrow(new IOException("detach")).when(virtualMachine).detach();
        JmxConnectionManager manager =
                ctor.newInstance(-1L, virtualMachine, connector, mock(MBeanServerConnection.class));
        assertThat(catchThrowable(manager::close)).isSameAs(failure);
        verify(connector).close();
        verify(virtualMachine).detach();
    }

    @Test
    @DisplayName("connectWithTimeout throws IOException when the connector does not answer in time")
    void shouldTimeOutWhenConnectorHangs() throws Exception {
        JMXServiceURL url = new JMXServiceURL("service:jmx:rmi:///jndi/rmi://localhost:0/jmxrmi");
        CountDownLatch release = new CountDownLatch(1);

        try {
            assertThatThrownBy(
                            () ->
                                    JmxConnectionManager.connectWithTimeout(
                                            url,
                                            Duration.ofMillis(100),
                                            ignored -> {
                                                try {
                                                    release.await();
                                                } catch (InterruptedException e) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IOException("interrupted", e);
                                                }
                                                return mock(JMXConnector.class);
                                            }))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Timed out");
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName(
            "resolveConnectorAddress returns null when agent jar and connector address missing")
    void shouldReturnNullWhenConnectorAddressMissing() throws Exception {
        Properties emptyProps = new Properties();

        when(virtualMachine.getAgentProperties()).thenReturn(emptyProps);
        when(virtualMachine.startLocalManagementAgent()).thenReturn(null);

        String address = JmxConnectionManager.resolveConnectorAddress(virtualMachine);
        assertThat(address).isNull();
    }

    @Test
    @DisplayName("connect throws IOException when local connector address cannot be resolved")
    void shouldThrowWhenConnectorAddressCannotBeResolved() throws Exception {
        long otherPid = 999999L;
        Properties emptyProps = new Properties();

        when(virtualMachine.getAgentProperties()).thenReturn(emptyProps);
        when(virtualMachine.startLocalManagementAgent()).thenReturn(null);

        assertThatThrownBy(() -> JmxConnectionManager.connect(virtualMachine, otherPid))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(
                        "Failed to establish local JMX connection to JVM process " + otherPid);
    }

    @Test
    @DisplayName(
            "close safely detaches VirtualMachine and closes connector suppressing IOExceptions")
    void shouldSafelyDetachOnClose() throws Exception {
        Constructor<JmxConnectionManager> ctor =
                JmxConnectionManager.class.getDeclaredConstructor(
                        long.class,
                        VirtualMachine.class,
                        JMXConnector.class,
                        MBeanServerConnection.class);
        ctor.setAccessible(true);
        JMXConnector mockConnector = mock(JMXConnector.class);
        doThrow(new IOException("Close failure")).when(mockConnector).close();
        doThrow(new IOException("Detach failure")).when(virtualMachine).detach();

        JmxConnectionManager manager =
                ctor.newInstance(
                        123L, virtualMachine, mockConnector, mock(MBeanServerConnection.class));
        manager.close();
        verify(mockConnector).close();
        verify(virtualMachine).detach();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "service:jmx:jmxmp://localhost:9875",
                "service:jmx:iiop://localhost:9999/jmxrmi",
                "service:jmx:rmi://evil.com:9999/stub/abc",
                "service:jmx:rmi://169.254.169.254:9999/stub/abc",
                "service:jmx:rmi://10.0.0.1:9999/stub/abc",
                "service:jmx:rmi://0.0.0.0:9999/stub/abc",
                "service:jmx:rmi:///jndi/rmi://evil.com:9999/jmxrmi",
                "service:jmx:rmi:///jndi/ldap://127.0.0.1:389/Exploit",
                "service:jmx:rmi:///JNDI/LDAP://localhost:389/Exploit",
                "service:jmx:rmi:///jndi/iiop://localhost:9999/jmxrmi",
                "service:jmx:rmi://localhost/jndi/rmi://evil.com:9999/jmxrmi",
                "service:jmx:rmi://127.0.0.1/jndi/ldap://127.0.0.1:389/Exploit",
                "service:jmx:rmi:///",
                "service:jmx:rmi:///stub/abc",
                "service:jmx:rmi://localhost.:9999/stub/abc"
            })
    @DisplayName("connect rejects non-RMI, remote, and non-loopback JMX connector URLs")
    void shouldRejectUntrustedConnectorUrls(String connectorAddress) throws Exception {
        Properties props = new Properties();
        props.setProperty("com.sun.management.jmxremote.localConnectorAddress", connectorAddress);
        when(virtualMachine.getAgentProperties()).thenReturn(props);
        AtomicBoolean factoryInvoked = new AtomicBoolean(false);

        assertThatThrownBy(
                        () ->
                                JmxConnectionManager.connect(
                                        virtualMachine,
                                        12345L,
                                        ignored -> {
                                            factoryInvoked.set(true);
                                            return fail("ConnectorFactory must not be invoked");
                                        }))
                .isInstanceOf(IOException.class);
        assertThat(factoryInvoked).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "service:jmx:rmi://127.0.0.1",
                "service:jmx:rmi://127.0.0.1:9999/stub/abc",
                "service:jmx:rmi://localhost:9999/stub/abc",
                "SERVICE:JMX:RMI://LOCALHOST:9999/stub/abc",
                "service:jmx:rmi://[::1]:9999/stub/abc",
                "service:jmx:rmi://[0:0:0:0:0:0:0:1]:9999/stub/abc",
                "service:jmx:rmi:///jndi/rmi://localhost:9999/jmxrmi",
                "service:jmx:rmi:///jndi/rmi://127.0.0.1:9999/jmxrmi",
                "service:jmx:rmi:///jndi/rmi://[::1]:9999/jmxrmi"
            })
    @DisplayName("connect accepts valid loopback RMI and JNDI-RMI JMX connector URLs")
    void shouldAcceptValidLoopbackConnectorUrls(String connectorAddress) throws Exception {
        Properties props = new Properties();
        props.setProperty("com.sun.management.jmxremote.localConnectorAddress", connectorAddress);
        when(virtualMachine.getAgentProperties()).thenReturn(props);
        JMXConnector connector = mock(JMXConnector.class);
        when(connector.getMBeanServerConnection()).thenReturn(mock(MBeanServerConnection.class));

        try (JmxConnectionManager manager =
                JmxConnectionManager.connect(virtualMachine, 12345L, ignored -> connector)) {
            assertThat(manager.getMBeanServerConnection()).isNotNull();
        }
    }

    @Test
    @DisplayName("remote MBeanServerConnection proxy times out and closes connector on hung call")
    void shouldTimeoutHungMBeanOperationAndCloseConnector() throws Exception {
        Properties props = new Properties();
        props.setProperty(
                "com.sun.management.jmxremote.localConnectorAddress",
                "service:jmx:rmi://127.0.0.1");
        when(virtualMachine.getAgentProperties()).thenReturn(props);

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch connectorClosed = new CountDownLatch(1);

        MBeanServerConnection rawConnection = mock(MBeanServerConnection.class);
        when(rawConnection.getMBeanCount())
                .thenAnswer(
                        invocation -> {
                            started.countDown();
                            while (true) {
                                try {
                                    release.await();
                                    break;
                                } catch (InterruptedException ignored) {
                                    // Simulate a blocking RMI socket read ignoring interrupts.
                                }
                            }
                            return 42;
                        });

        JMXConnector connector = mock(JMXConnector.class);
        when(connector.getMBeanServerConnection()).thenReturn(rawConnection);
        doAnswer(
                        invocation -> {
                            connectorClosed.countDown();
                            return null;
                        })
                .when(connector)
                .close();

        try (JmxConnectionManager manager =
                JmxConnectionManager.connect(
                        virtualMachine, 12345L, ignored -> connector, Duration.ofMillis(100))) {
            assertThatThrownBy(() -> manager.getMBeanServerConnection().getMBeanCount())
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("JMX operation timed out");

            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(connectorClosed.await(5, TimeUnit.SECONDS)).isTrue();
            await().atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> verify(connector, atLeastOnce()).close());
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("remote MBeanServerConnection proxy handles connector close failure on timeout")
    void shouldHandleConnectorCloseFailureOnOperationTimeout() throws Exception {
        Properties props = new Properties();
        props.setProperty(
                "com.sun.management.jmxremote.localConnectorAddress",
                "service:jmx:rmi://127.0.0.1");
        when(virtualMachine.getAgentProperties()).thenReturn(props);

        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closeAttempted = new CountDownLatch(1);

        MBeanServerConnection rawConnection = mock(MBeanServerConnection.class);
        when(rawConnection.getMBeanCount())
                .thenAnswer(
                        invocation -> {
                            while (true) {
                                try {
                                    release.await();
                                    break;
                                } catch (InterruptedException ignored) {
                                    // Simulate hung RMI socket.
                                }
                            }
                            return 1;
                        });

        JMXConnector connector = mock(JMXConnector.class);
        when(connector.getMBeanServerConnection()).thenReturn(rawConnection);
        doAnswer(
                        invocation -> {
                            closeAttempted.countDown();
                            throw new IOException("close failure");
                        })
                .when(connector)
                .close();

        try (JmxConnectionManager manager =
                JmxConnectionManager.connect(
                        virtualMachine, 12345L, ignored -> connector, Duration.ofMillis(100))) {
            assertThatThrownBy(() -> manager.getMBeanServerConnection().getMBeanCount())
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("JMX operation timed out");

            assertThat(closeAttempted.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName(
            "remote MBeanServerConnection proxy unwraps checked and runtime exceptions cleanly")
    void shouldUnwrapExceptionsWithoutUndeclaredThrowableWrapper() throws Exception {
        Properties props = new Properties();
        props.setProperty(
                "com.sun.management.jmxremote.localConnectorAddress",
                "service:jmx:rmi://127.0.0.1");
        when(virtualMachine.getAgentProperties()).thenReturn(props);

        ObjectName name = new ObjectName("java.lang:type=Runtime");
        MBeanException mbeanException = new MBeanException(new RuntimeException("inner"));
        InstanceNotFoundException notFoundException = new InstanceNotFoundException("missing");
        IllegalArgumentException runtimeException = new IllegalArgumentException("bad arg");

        MBeanServerConnection rawConnection = mock(MBeanServerConnection.class);
        when(rawConnection.getAttribute(name, "Attr")).thenThrow(mbeanException);
        when(rawConnection.getMBeanInfo(name)).thenThrow(notFoundException);
        when(rawConnection.isRegistered(name)).thenThrow(runtimeException);

        JMXConnector connector = mock(JMXConnector.class);
        when(connector.getMBeanServerConnection()).thenReturn(rawConnection);

        try (JmxConnectionManager manager =
                JmxConnectionManager.connect(
                        virtualMachine, 12345L, ignored -> connector, Duration.ofSeconds(2))) {
            MBeanServerConnection proxy = manager.getMBeanServerConnection();

            Throwable thrownMBean = catchThrowable(() -> proxy.getAttribute(name, "Attr"));
            assertThat(thrownMBean)
                    .isSameAs(mbeanException)
                    .isNotInstanceOf(UndeclaredThrowableException.class);

            Throwable thrownNotFound = catchThrowable(() -> proxy.getMBeanInfo(name));
            assertThat(thrownNotFound)
                    .isSameAs(notFoundException)
                    .isNotInstanceOf(UndeclaredThrowableException.class);

            Throwable thrownRuntime = catchThrowable(() -> proxy.isRegistered(name));
            assertThat(thrownRuntime)
                    .isSameAs(runtimeException)
                    .isNotInstanceOf(UndeclaredThrowableException.class);
        }
    }

    @Test
    @DisplayName("connectLocal does not wrap platform MBeanServer in timeout proxy")
    void shouldNotWrapLocalConnectionInProxy() {
        try (JmxConnectionManager manager = JmxConnectionManager.connectLocal()) {
            assertThat(Proxy.isProxyClass(manager.getMBeanServerConnection().getClass())).isFalse();
        }
    }
}
