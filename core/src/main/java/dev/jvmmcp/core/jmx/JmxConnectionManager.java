package dev.jvmmcp.core.jmx;

import com.sun.tools.attach.VirtualMachine;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * Manages JMX connection lifecycle for both local self-inspection and target JVM processes attached
 * via Attach API.
 */
public class JmxConnectionManager implements AutoCloseable {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration DEFAULT_OPERATION_TIMEOUT = Duration.ofSeconds(10);
    private static final String JMX_RMI_PREFIX = "service:jmx:rmi://";
    private static final String JNDI_PREFIX = "/jndi/";
    private static final Pattern IPV4_LOOPBACK_LITERAL =
            Pattern.compile("^127\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");
    private static final Logger LOGGER = System.getLogger(JmxConnectionManager.class.getName());

    @FunctionalInterface
    interface ConnectorFactory {
        JMXConnector connect(JMXServiceURL url) throws IOException;
    }

    private final long pid;
    private final VirtualMachine virtualMachine;
    private final JMXConnector connector;
    private final MBeanServerConnection mBeanServerConnection;

    private JmxConnectionManager(
            long pid, VirtualMachine vm, JMXConnector connector, MBeanServerConnection connection) {
        this.pid = pid;
        this.virtualMachine = vm;
        this.connector = connector;
        this.mBeanServerConnection = connection;
    }

    public static JmxConnectionManager connectLocal() {
        long currentPid = ProcessHandle.current().pid();
        MBeanServerConnection connection = ManagementFactory.getPlatformMBeanServer();
        return new JmxConnectionManager(currentPid, null, null, connection);
    }

    public static JmxConnectionManager connect(VirtualMachine vm, long pid) throws IOException {
        return connect(vm, pid, JMXConnectorFactory::connect, DEFAULT_OPERATION_TIMEOUT);
    }

    static JmxConnectionManager connect(VirtualMachine vm, long pid, ConnectorFactory factory)
            throws IOException {
        return connect(vm, pid, factory, DEFAULT_OPERATION_TIMEOUT);
    }

    static JmxConnectionManager connect(
            VirtualMachine vm, long pid, ConnectorFactory factory, Duration operationTimeout)
            throws IOException {
        if (vm == null) {
            throw new IllegalArgumentException(
                    "VirtualMachine cannot be null when connecting via Attach API.");
        }
        Objects.requireNonNull(factory, "factory must not be null");
        if (operationTimeout == null
                || operationTimeout.isNegative()
                || operationTimeout.isZero()) {
            throw new IllegalArgumentException("operationTimeout must be positive");
        }

        long currentPid = ProcessHandle.current().pid();
        if (pid == currentPid) {
            return new JmxConnectionManager(
                    pid, vm, null, ManagementFactory.getPlatformMBeanServer());
        }

        String connectorAddress;
        try {
            connectorAddress = resolveConnectorAddress(vm);
        } catch (IOException e) {
            throw new IOException(
                    "Failed to establish local JMX connection to JVM process "
                            + pid
                            + ". The local management agent could not be started or resolved"
                            + " (ensure target JVM allows dynamic attachment and has not disabled"
                            + " dynamic agent loading).",
                    e.getCause() != null ? e.getCause() : e);
        }
        if (connectorAddress == null || connectorAddress.isBlank()) {
            throw new IOException(
                    "Failed to establish local JMX connection to JVM process "
                            + pid
                            + ". The local management agent could not be started or resolved"
                            + " (ensure target JVM allows dynamic attachment and has not disabled"
                            + " dynamic agent loading).");
        }

        JMXServiceURL url = validateConnectorUrl(connectorAddress);
        JMXConnector connector = null;
        try {
            connector = connectWithTimeout(url, CONNECT_TIMEOUT, factory);
            MBeanServerConnection rawConnection = connector.getMBeanServerConnection();
            MBeanServerConnection connection =
                    wrapWithOperationTimeout(rawConnection, connector, operationTimeout);
            return new JmxConnectionManager(pid, vm, connector, connection);
        } catch (IOException | RuntimeException e) {
            if (connector != null) {
                try {
                    connector.close();
                } catch (IOException | RuntimeException closeFailure) {
                    if (closeFailure != e) {
                        e.addSuppressed(closeFailure);
                    }
                }
            }
            throw e;
        }
    }

    static JMXServiceURL validateConnectorUrl(String connectorAddress) throws IOException {
        if (connectorAddress == null
                || !connectorAddress.regionMatches(
                        true, 0, JMX_RMI_PREFIX, 0, JMX_RMI_PREFIX.length())) {
            throw new IOException(
                    "Rejected unsupported JMX connector protocol (expected service:jmx:rmi://): "
                            + connectorAddress);
        }
        JMXServiceURL url = new JMXServiceURL(connectorAddress);
        return validateServiceUrl(url);
    }

    private static JMXServiceURL validateServiceUrl(JMXServiceURL url) throws IOException {
        if (url == null || !"rmi".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("Rejected unsupported JMX connector protocol: " + url);
        }

        boolean hasValidatedLoopbackHost = false;
        String host = url.getHost();
        if (host != null && !host.isEmpty()) {
            requireLoopbackHost(host, url);
            hasValidatedLoopbackHost = true;
        }

        String urlPath = url.getURLPath();
        if (urlPath != null
                && urlPath.regionMatches(true, 0, JNDI_PREFIX, 0, JNDI_PREFIX.length())) {
            String jndiTarget = urlPath.substring(JNDI_PREFIX.length());
            URI embeddedUri;
            try {
                embeddedUri = URI.create(jndiTarget);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid JNDI URI in JMX connector URL: " + url, e);
            }
            if (!"rmi".equalsIgnoreCase(embeddedUri.getScheme())) {
                throw new IOException("Rejected non-RMI JNDI scheme in JMX connector URL: " + url);
            }
            if (embeddedUri.getUserInfo() != null) {
                throw new IOException("Rejected userInfo in JMX connector URL: " + url);
            }
            String embeddedHost = embeddedUri.getHost();
            if (embeddedHost == null || embeddedHost.isBlank()) {
                throw new IOException(
                        "JMX JNDI connector URL must specify a loopback host: " + url);
            }
            requireLoopbackHost(embeddedHost, url);
            hasValidatedLoopbackHost = true;
        }

        if (!hasValidatedLoopbackHost) {
            throw new IOException("JMX connector URL must specify a valid loopback host: " + url);
        }
        return url;
    }

    private static void requireLoopbackHost(String rawHost, JMXServiceURL url) throws IOException {
        String host =
                (rawHost.startsWith("[") && rawHost.endsWith("]"))
                        ? rawHost.substring(1, rawHost.length() - 1)
                        : rawHost;
        if (!isLoopbackLiteral(host)) {
            throw new IOException("Rejected non-loopback JMX connector host in URL: " + url);
        }

        InetAddress[] resolved;
        try {
            resolved = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IOException("Failed to resolve JMX connector host: " + host, e);
        }
        if (resolved.length == 0) {
            throw new IOException("Failed to resolve JMX connector host: " + host);
        }
        for (InetAddress address : resolved) {
            if (!address.isLoopbackAddress()) {
                throw new IOException(
                        "Rejected JMX connector host resolving to non-loopback address in URL: "
                                + url);
            }
        }
    }

    private static boolean isLoopbackLiteral(String host) {
        if ("localhost".equalsIgnoreCase(host)
                || "::1".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host)) {
            return true;
        }
        Matcher matcher = IPV4_LOOPBACK_LITERAL.matcher(host);
        if (!matcher.matches()) {
            return false;
        }
        for (int i = 1; i <= 3; i++) {
            String octet = matcher.group(i);
            if (octet.length() > 1 && octet.startsWith("0")) {
                return false;
            }
            if (Integer.parseInt(octet) > 255) {
                return false;
            }
        }
        return true;
    }

    static MBeanServerConnection wrapWithOperationTimeout(
            MBeanServerConnection delegate, JMXConnector connector, Duration operationTimeout) {
        Objects.requireNonNull(delegate, "delegate must not be null");
        return (MBeanServerConnection)
                Proxy.newProxyInstance(
                        MBeanServerConnection.class.getClassLoader(),
                        new Class<?>[] {MBeanServerConnection.class},
                        new TimeoutInvocationHandler(delegate, connector, operationTimeout));
    }

    private static final class TimeoutInvocationHandler implements InvocationHandler {

        private final MBeanServerConnection delegate;
        private final JMXConnector connector;
        private final Duration operationTimeout;

        private TimeoutInvocationHandler(
                MBeanServerConnection delegate, JMXConnector connector, Duration operationTimeout) {
            this.delegate = delegate;
            this.connector = connector;
            this.operationTimeout = operationTimeout;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> args != null && args.length == 1 && args[0] == proxy;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "TimeoutMBeanServerConnection[" + delegate + "]";
                    default -> method.invoke(delegate, args);
                };
            }

            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            try {
                Future<Object> future = executor.submit(() -> method.invoke(delegate, args));
                try {
                    return future.get(operationTimeout.toNanos(), TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    future.cancel(true);
                    closeConnectorAsync(connector);
                    throw new IOException(
                            "JMX operation timed out after "
                                    + operationTimeout.toMillis()
                                    + "ms: "
                                    + method.getName(),
                            e);
                } catch (InterruptedException e) {
                    future.cancel(true);
                    closeConnectorAsync(connector);
                    Thread.currentThread().interrupt();
                    throw new IOException("JMX operation interrupted: " + method.getName(), e);
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof InvocationTargetException ite
                            && ite.getTargetException() != null) {
                        cause = ite.getTargetException();
                    }
                    if (cause instanceof RuntimeException || cause instanceof Error) {
                        throw cause;
                    }
                    if (cause instanceof Exception exception
                            && isDeclaredException(method, exception)) {
                        throw exception;
                    }
                    throw new IOException("JMX operation failed: " + method.getName(), cause);
                }
            } finally {
                executor.shutdownNow();
            }
        }

        private static boolean isDeclaredException(Method method, Exception exception) {
            for (Class<?> declared : method.getExceptionTypes()) {
                if (declared.isInstance(exception)) {
                    return true;
                }
            }
            return false;
        }

        private static void closeConnectorAsync(JMXConnector connector) {
            if (connector == null) {
                return;
            }
            Thread.ofVirtual()
                    .name("jmx-connector-closer")
                    .start(
                            () -> {
                                try {
                                    connector.close();
                                } catch (IOException | RuntimeException e) {
                                    LOGGER.log(
                                            Logger.Level.DEBUG,
                                            "Could not close timed-out JMX connector",
                                            e);
                                }
                            });
        }
    }

    static JMXConnector connectWithTimeout(JMXServiceURL url, Duration timeout) throws IOException {
        return connectWithTimeout(url, timeout, JMXConnectorFactory::connect);
    }

    static JMXConnector connectWithTimeout(
            JMXServiceURL url, Duration timeout, ConnectorFactory factory) throws IOException {
        validateServiceUrl(url);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        AtomicBoolean abandoned = new AtomicBoolean();
        AtomicReference<JMXConnector> pendingConnector = new AtomicReference<>();
        try {
            Future<JMXConnector> future =
                    executor.submit(
                            () -> {
                                JMXConnector connected = factory.connect(url);
                                pendingConnector.set(connected);
                                // Publish before checking abandonment so cancellation cannot miss a
                                // late result.
                                if (abandoned.get()) {
                                    closeAbandonedConnector(pendingConnector.getAndSet(null));
                                }
                                return connected;
                            });
            try {
                JMXConnector connected = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                pendingConnector.getAndSet(null); // Ownership passes to the caller.
                return connected;
            } catch (TimeoutException e) {
                abandoned.set(true);
                future.cancel(true);
                closeAbandonedConnector(pendingConnector.getAndSet(null));
                throw new IOException(
                        "Timed out after "
                                + timeout.toMillis()
                                + "ms connecting to JMX service "
                                + url,
                        e);
            } catch (InterruptedException e) {
                abandoned.set(true);
                future.cancel(true);
                closeAbandonedConnector(pendingConnector.getAndSet(null));
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while connecting to JMX service " + url, e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException ioException) {
                    throw ioException;
                }
                if (cause instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new IOException("Failed to connect to JMX service " + url, cause);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static void closeAbandonedConnector(JMXConnector connector) {
        if (connector != null) {
            try {
                connector.close();
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Logger.Level.DEBUG, "Could not close an abandoned JMX connector", e);
            }
        }
    }

    static String resolveConnectorAddress(VirtualMachine vm) throws IOException {
        Properties agentProps = vm.getAgentProperties();
        String connectorAddress =
                agentProps.getProperty("com.sun.management.jmxremote.localConnectorAddress");

        if (connectorAddress != null && !connectorAddress.isBlank()) {
            return connectorAddress;
        }

        // Try starting the management agent dynamically if not already started
        Exception startFailure = null;
        try {
            connectorAddress = vm.startLocalManagementAgent();
            if (connectorAddress != null && !connectorAddress.isBlank()) {
                return connectorAddress;
            }
        } catch (Exception e) {
            startFailure = e;
        }

        // Re-check agent properties
        agentProps = vm.getAgentProperties();
        connectorAddress =
                agentProps.getProperty("com.sun.management.jmxremote.localConnectorAddress");
        if (connectorAddress != null && !connectorAddress.isBlank()) {
            return connectorAddress;
        }

        if (startFailure != null) {
            throw new IOException("Failed to start the local management agent", startFailure);
        }
        return null;
    }

    public long getPid() {
        return pid;
    }

    public MBeanServerConnection getMBeanServerConnection() {
        return mBeanServerConnection;
    }

    @Override
    public void close() {
        try {
            if (connector != null) {
                try {
                    connector.close();
                } catch (IOException e) {
                    LOGGER.log(
                            Logger.Level.DEBUG,
                            "Could not close the JMX connector for PID " + pid,
                            e);
                }
            }
        } finally {
            if (virtualMachine != null) {
                try {
                    virtualMachine.detach();
                } catch (IOException e) {
                    LOGGER.log(
                            Logger.Level.DEBUG,
                            "Could not detach the virtual machine for PID " + pid,
                            e);
                }
            }
        }
    }
}
