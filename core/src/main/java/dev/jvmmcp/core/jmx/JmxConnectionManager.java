package dev.jvmmcp.core.jmx;

import com.sun.tools.attach.VirtualMachine;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
        return connect(vm, pid, JMXConnectorFactory::connect);
    }

    static JmxConnectionManager connect(VirtualMachine vm, long pid, ConnectorFactory factory)
            throws IOException {
        if (vm == null) {
            throw new IllegalArgumentException(
                    "VirtualMachine cannot be null when connecting via Attach API.");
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
                            + ". The local management agent could not be started or resolved "
                            + "(ensure target JVM allows dynamic attachment and has not disabled dynamic agent loading).",
                    e.getCause() != null ? e.getCause() : e);
        }
        if (connectorAddress == null || connectorAddress.isBlank()) {
            throw new IOException(
                    "Failed to establish local JMX connection to JVM process "
                            + pid
                            + ". The local management agent could not be started or resolved "
                            + "(ensure target JVM allows dynamic attachment and has not disabled dynamic agent loading).");
        }

        JMXServiceURL url = new JMXServiceURL(connectorAddress);
        JMXConnector connector = null;
        try {
            connector = connectWithTimeout(url, CONNECT_TIMEOUT, factory);
            MBeanServerConnection connection = connector.getMBeanServerConnection();
            return new JmxConnectionManager(pid, vm, connector, connection);
        } catch (IOException | RuntimeException e) {
            if (connector != null) {
                try {
                    connector.close();
                } catch (IOException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
            }
            throw e;
        }
    }

    static JMXConnector connectWithTimeout(JMXServiceURL url, Duration timeout) throws IOException {
        return connectWithTimeout(url, timeout, JMXConnectorFactory::connect);
    }

    static JMXConnector connectWithTimeout(
            JMXServiceURL url, Duration timeout, ConnectorFactory factory) throws IOException {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            Future<JMXConnector> future = executor.submit(() -> factory.connect(url));
            try {
                return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                throw new IOException(
                        "Timed out after "
                                + timeout.toMillis()
                                + "ms connecting to JMX service "
                                + url,
                        e);
            } catch (InterruptedException e) {
                future.cancel(true);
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
        if (connector != null) {
            try {
                connector.close();
            } catch (IOException e) {
                LOGGER.log(
                        Logger.Level.DEBUG, "Could not close the JMX connector for PID " + pid, e);
            }
        }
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
