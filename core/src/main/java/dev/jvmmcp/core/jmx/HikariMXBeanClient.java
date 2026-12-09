package dev.jvmmcp.core.jmx;

import dev.jvmmcp.core.model.HikariPoolHealth;
import dev.jvmmcp.core.model.HikariPoolStatistics;
import dev.jvmmcp.core.model.HikariPoolsReport;
import dev.jvmmcp.core.port.HikariDiagnosticPort;
import java.io.IOException;
import java.lang.System.Logger;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;

public class HikariMXBeanClient implements HikariDiagnosticPort {

    private static final Logger LOGGER = System.getLogger(HikariMXBeanClient.class.getName());

    private static final String HIKARI_POOL_DOMAIN = "com.zaxxer.hikari";

    private static final String NO_MBEANS_NOTE =
            "No HikariCP MBeans registered. Enable "
                    + "spring.datasource.hikari.register-mbeans=true or use "
                    + "get_actuator_metrics with hikaricp.connections.*";

    private final MBeanServerConnection mbsc;

    public HikariMXBeanClient(MBeanServerConnection mbsc) {
        if (mbsc == null) {
            throw new IllegalArgumentException("MBeanServerConnection cannot be null.");
        }
        this.mbsc = mbsc;
    }

    @Override
    public HikariPoolsReport getPools() throws IOException {
        try {
            ObjectName legacyPattern = new ObjectName(HIKARI_POOL_DOMAIN + ":type=Pool (*)");
            ObjectName standardPattern = new ObjectName(HIKARI_POOL_DOMAIN + ":type=Pool,*");

            Set<ObjectName> poolNames = new LinkedHashSet<>(mbsc.queryNames(legacyPattern, null));
            poolNames.addAll(mbsc.queryNames(standardPattern, null));

            if (poolNames.isEmpty()) {
                return new HikariPoolsReport(List.of(), NO_MBEANS_NOTE);
            }

            List<HikariPoolStatistics> pools = new ArrayList<>();

            for (ObjectName poolName : poolNames) {
                try {
                    pools.add(readPool(poolName));
                } catch (IOException e) {
                    LOGGER.log(
                            Logger.Level.WARNING,
                            "Skipping unreadable HikariCP pool {0}: {1}",
                            poolName,
                            e.getMessage());
                }
            }

            return new HikariPoolsReport(pools, null);
        } catch (Exception e) {
            throw new IOException(
                    "Failed to query HikariCP MBeans. Ensure spring.datasource.hikari.register-mbeans=true is set.",
                    e);
        }
    }

    HikariPoolStatistics readPool(ObjectName poolName) throws IOException {
        try {
            int active = (Integer) mbsc.getAttribute(poolName, "ActiveConnections");
            int idle = (Integer) mbsc.getAttribute(poolName, "IdleConnections");
            int total = (Integer) mbsc.getAttribute(poolName, "TotalConnections");
            int waiting = (Integer) mbsc.getAttribute(poolName, "ThreadsAwaitingConnection");

            String poolNameValue = extractPoolName(poolName);

            int maximumPoolSize = -1;
            try {
                maximumPoolSize = getMaximumPoolSize(poolName);
            } catch (Exception e) {
                // If PoolConfig MBean is missing, don't fail the entire stat reading
                LOGGER.log(
                        Logger.Level.DEBUG,
                        "Could not read the maximum pool size for " + poolName,
                        e);
            }

            double saturation = -1.0;
            if (maximumPoolSize > 0) {
                saturation = (double) active / maximumPoolSize;
            }

            HikariPoolHealth health =
                    analyzeHealth(poolNameValue, active, waiting, maximumPoolSize, saturation);

            return new HikariPoolStatistics(
                    poolNameValue,
                    active,
                    idle,
                    total,
                    waiting,
                    maximumPoolSize,
                    saturation,
                    health);
        } catch (Exception e) {
            throw new IOException("Failed to read HikariCP pool: " + poolName, e);
        }
    }

    private HikariPoolHealth analyzeHealth(
            String poolName, int active, int waiting, int max, double saturation) {
        String status;
        String recommendation;

        if (waiting > 0 && active >= max && max > 0) {
            status = "EXHAUSTED";
            recommendation =
                    "CRITICAL: True Connection Starvation detected. Pool is fully active and "
                            + waiting
                            + " thread(s) are blocked. Investigate connection leaks or increase maximumPoolSize.";
        } else if (waiting > 0 && max > 0 && active < max) {
            status = "DEGRADED";
            recommendation =
                    "WARNING: Threads awaiting connection ("
                            + waiting
                            + "), but pool is not fully active ("
                            + active
                            + "/"
                            + max
                            + "). This indicates CPU starvation, OS scheduling issues, or a severe GC pause (Clock Leap) rather than DB pool exhaustion.";
        } else if (waiting > 0 && max <= 0) {
            status = "DEGRADED";
            recommendation =
                    "WARNING: "
                            + waiting
                            + " thread(s) awaiting connection and maximumPoolSize unknown. Cannot determine pool saturation — check connection health and pool configuration.";
        } else if (saturation >= 0.90) {
            status = "DEGRADED";
            recommendation =
                    "WARNING: Pool saturation is at "
                            + Math.round(saturation * 100)
                            + "%. High risk of starvation during traffic spikes.";
        } else {
            status = "HEALTHY";
            recommendation =
                    "Pool is healthy. Saturation: "
                            + (saturation >= 0 ? Math.round(saturation * 100) + "%" : "Unknown");
        }

        return new HikariPoolHealth(poolName, status, recommendation);
    }

    int getMaximumPoolSize(ObjectName poolObjectName) throws IOException {
        try {
            var properties = poolObjectName.getKeyPropertyList();
            properties.computeIfPresent(
                    "type", (key, type) -> type.replaceFirst("^Pool", "PoolConfig"));
            ObjectName configName = new ObjectName(poolObjectName.getDomain(), properties);
            return (Integer) mbsc.getAttribute(configName, "MaximumPoolSize");
        } catch (Exception e) {
            throw new IOException("Failed to read maximum pool size from config MBean", e);
        }
    }

    String extractPoolName(ObjectName objectName) {
        String nameValue = objectName.getKeyProperty("name");
        if (nameValue != null) {
            // JMX 2.0 format: type=Pool,name=MyPoolName
            // If the name is quoted, unquote it
            if (nameValue.startsWith("\"") && nameValue.endsWith("\"")) {
                try {
                    return ObjectName.unquote(nameValue);
                } catch (IllegalArgumentException e) {
                    return nameValue.substring(1, nameValue.length() - 1);
                }
            }
            return nameValue;
        }

        // Legacy format: type=Pool (MyPoolName)
        String typeValue = objectName.getKeyProperty("type");
        if (typeValue != null && typeValue.startsWith("Pool (") && typeValue.endsWith(")")) {
            return typeValue.substring(6, typeValue.length() - 1);
        }

        // Fallback
        return objectName.toString();
    }

    @Override
    public void close() throws Exception {}
}
