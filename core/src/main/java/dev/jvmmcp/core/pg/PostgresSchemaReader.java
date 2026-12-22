package dev.jvmmcp.core.pg;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.jvmmcp.core.pg.PostgresModels.*;
import dev.jvmmcp.core.util.SensitiveDataRedactor;
import java.lang.System.Logger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

public class PostgresSchemaReader implements AutoCloseable {

    private static final Logger LOGGER = System.getLogger(PostgresSchemaReader.class.getName());

    public static final long DEFAULT_MIN_TABLE_SIZE_BYTES = 1024L * 1024L;
    public static final int DEFAULT_SLOW_QUERY_LIMIT = 20;
    public static final int MAX_SLOW_QUERY_LIMIT = 100;

    private static final int MAX_CACHED_POOLS = 5;
    private static final int QUERY_TIMEOUT_SECONDS = 10;

    // The cache and all pool lifecycle state are guarded by DATA_SOURCES. Eviction removes a
    // pool from reuse, but active operations retain it until their JDBC resources have closed.
    private static final Map<String, PoolEntry> DATA_SOURCES = new LinkedHashMap<>(16, 0.75f, true);
    private static final Set<PoolEntry> RETIRED_POOLS = new HashSet<>();
    private static boolean shuttingDown;

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(PostgresSchemaReader::closeDataSources));
    }

    private static void closeDataSources() {
        List<PoolEntry> pools = new ArrayList<>();
        synchronized (DATA_SOURCES) {
            shuttingDown = true;
            Set<PoolEntry> livePools = new HashSet<>(DATA_SOURCES.values());
            livePools.addAll(RETIRED_POOLS);
            for (PoolEntry pool : livePools) {
                if (!pool.closeStarted) {
                    pool.closeStarted = true;
                    pools.add(pool);
                }
            }
            DATA_SOURCES.clear();
            RETIRED_POOLS.clear();
        }
        pools.forEach(PostgresSchemaReader::closePool);
    }

    private static void closePool(PoolEntry pool) {
        try {
            pool.dataSource.close();
        } catch (Exception e) {
            // Driver exception messages may contain connection URLs or credentials.
            LOGGER.log(
                    Logger.Level.DEBUG,
                    "Failed to close PostgreSQL pool ({0})",
                    e.getClass().getName());
        }
    }

    private static final class PoolEntry {
        private final HikariDataSource dataSource;
        private int activeCalls;
        private boolean retired;
        private boolean closeStarted;

        private PoolEntry(HikariDataSource dataSource) {
            this.dataSource = dataSource;
        }
    }

    private static final class PoolLease implements AutoCloseable {
        private final PoolEntry pool;
        private boolean released;

        private PoolLease(PoolEntry pool) {
            this.pool = pool;
        }

        private Connection getConnection() throws SQLException {
            return pool.dataSource.getConnection();
        }

        @Override
        public void close() {
            boolean closePool = false;
            synchronized (DATA_SOURCES) {
                if (released) return;
                released = true;
                pool.activeCalls--;
                if (pool.retired && pool.activeCalls == 0 && !pool.closeStarted) {
                    pool.closeStarted = true;
                    RETIRED_POOLS.remove(pool);
                    closePool = true;
                }
            }
            if (closePool) closePool(pool);
        }
    }

    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final ExecutorService queryExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public PostgresSchemaReader(String jdbcUrl, String username, String password) {
        validateJdbcUrl(jdbcUrl);
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
    }

    public static void validateJdbcUrl(String jdbcUrl) {
        PostgresJdbcUrlValidator.validate(jdbcUrl);
    }

    public static String validateSchemaName(String schemaName) {
        if (schemaName == null || schemaName.isBlank()) {
            return "public";
        }
        String trimmed = schemaName.trim();
        if (trimmed.length() > 63 || !trimmed.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
            throw new IllegalArgumentException(
                    "Invalid schema name: must be a valid SQL identifier (alphanumeric and underscore, starting with letter/underscore, max 63 chars)");
        }
        // PostgreSQL folds unquoted identifiers to lowercase, and the catalogs this name is
        // compared against store them that way: "Sales" names the schema sales.
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static String buildCacheKey(String jdbcUrl, String username, String password) {
        String secretHash = "none";
        // Blank credentials are normalized consistently with acquirePool's HikariConfig setup
        // (which ignores blank username/password), so a reader configured with null, "", or
        // whitespace-only credentials maps to the same cache key and reuses the same pool.
        if (password != null && !password.isBlank()) {
            try {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                byte[] digest =
                        md.digest(password.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) {
                    hex.append(String.format("%02x", b));
                }
                secretHash = hex.toString();
            } catch (Exception e) {
                secretHash = String.valueOf(password.hashCode());
            }
        }
        String user = (username != null && !username.isBlank()) ? username : "";
        return jdbcUrl + "|" + user + "|" + secretHash;
    }

    @Override
    public void close() {
        queryExecutor.shutdownNow();
    }

    /**
     * Runs a blocking JDBC call on a separate thread so the caller can wait in an interruptible
     * {@link Future#get()}. When the caller is interrupted, the in-flight statement is cancelled
     * before the interruption is propagated.
     */
    <T> T executeCancellable(Statement statement, Callable<T> query) throws SQLException {
        Future<T> future = queryExecutor.submit(query);
        try {
            return future.get();
        } catch (InterruptedException e) {
            cancelQuery(statement, future);
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while executing PostgreSQL query", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof SQLException sqlException) {
                throw sqlException;
            }
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new SQLException("Failed to execute PostgreSQL query", cause);
        }
    }

    private void cancelQuery(Statement statement, Future<?> future) {
        try {
            statement.cancel();
        } catch (SQLException e) {
            LOGGER.log(Logger.Level.DEBUG, "Failed to cancel in-flight PostgreSQL statement", e);
        }
        future.cancel(true);
    }

    private PoolLease acquirePool() throws SQLException {
        String cacheKey = buildCacheKey(jdbcUrl, username, password);

        // Fast path: reuse an already-initialized pool without any blocking work.
        synchronized (DATA_SOURCES) {
            if (shuttingDown) throw new SQLException("PostgreSQL pool cache is shutting down");
            PoolEntry existing = DATA_SOURCES.get(cacheKey);
            if (existing != null) {
                existing.activeCalls++;
                return new PoolLease(existing);
            }
        }

        // Slow path: construct the HikariDataSource OUTSIDE the static monitor. HikariDataSource
        // eagerly opens a JDBC connection (up to connectionTimeout, longer on a stalled TCP
        // handshake); doing that under the lock would block acquirePool() for every other
        // database key and stall the shutdown hook. A failed initialization is surfaced as the
        // declared SQLException and never cached.
        HikariDataSource created = createDataSource();

        PoolEntry pool = null;
        PoolEntry idleEviction = null;
        boolean discardCreated = false;
        synchronized (DATA_SOURCES) {
            if (shuttingDown) {
                discardCreated = true;
            } else {
                PoolEntry existing = DATA_SOURCES.get(cacheKey);
                if (existing != null) {
                    // Another thread initialized the same key while we were building ours;
                    // reuse theirs and discard the redundant data source below.
                    existing.activeCalls++;
                    pool = existing;
                    discardCreated = true;
                } else {
                    pool = new PoolEntry(created);
                    DATA_SOURCES.put(cacheKey, pool);
                    if (DATA_SOURCES.size() > MAX_CACHED_POOLS) {
                        var eldest = DATA_SOURCES.entrySet().iterator();
                        PoolEntry evicted = eldest.next().getValue();
                        eldest.remove();
                        evicted.retired = true;
                        if (evicted.activeCalls == 0) {
                            evicted.closeStarted = true;
                            idleEviction = evicted;
                        } else {
                            RETIRED_POOLS.add(evicted);
                        }
                    }
                    pool.activeCalls++;
                }
            }
        }

        if (discardCreated) closeDataSource(created);
        if (idleEviction != null) closePool(idleEviction);
        if (pool == null) throw new SQLException("PostgreSQL pool cache is shutting down");
        return new PoolLease(pool);
    }

    private HikariDataSource createDataSource() throws SQLException {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        if (username != null && !username.isBlank()) {
            config.setUsername(username);
        }
        if (password != null && !password.isBlank()) {
            config.setPassword(password);
        }
        config.setMaximumPoolSize(3);
        config.setConnectionTimeout(5000);
        config.setIdleTimeout(600000);
        config.setReadOnly(true); // Optimization: Schema introspection is strictly read-only
        config.addDataSourceProperty("readOnlyMode", "always");
        try {
            return new HikariDataSource(config);
        } catch (RuntimeException e) {
            // HikariDataSource throws PoolInitializationException (a RuntimeException) when the
            // initial connection cannot be opened. Surface it as the declared SQLException so
            // callers see a consistent checked contract, and leave the cache untouched.
            throw new SQLException("Failed to initialize PostgreSQL connection pool", e);
        }
    }

    private static void closeDataSource(HikariDataSource dataSource) {
        try {
            dataSource.close();
        } catch (Exception e) {
            // Driver exception messages may contain connection URLs or credentials.
            LOGGER.log(
                    Logger.Level.DEBUG,
                    "Failed to close redundant PostgreSQL pool ({0})",
                    e.getClass().getName());
        }
    }

    public SchemaInfo inspectSchema(String schemaName) throws SQLException {
        String safeSchema = validateSchemaName(schemaName);
        try (PoolLease pool = acquirePool();
                Connection conn = pool.getConnection()) {
            List<TableInfo> tables = getTables(conn, safeSchema);
            List<IndexInfo> indexes = getIndexes(conn, safeSchema);
            List<ForeignKeyInfo> fks = getForeignKeys(conn, safeSchema);
            return new SchemaInfo(safeSchema, tables, indexes, fks);
        }
    }

    private List<TableInfo> getTables(Connection conn, String schemaName) throws SQLException {
        // Match information_schema.columns visibility when counting catalog attributes directly.
        String sql =
                """
            WITH schema_tables AS (
                SELECT t.table_name, c.oid, c.relkind, c.relowner, c.reltuples
                FROM information_schema.tables t
                JOIN pg_class c ON c.relname = t.table_name
                JOIN pg_namespace n ON n.oid = c.relnamespace AND n.nspname = t.table_schema
                WHERE t.table_schema = ? AND t.table_type = 'BASE TABLE'
            ), column_counts AS (
                SELECT a.attrelid, count(*) AS column_count
                FROM pg_catalog.pg_attribute a
                JOIN schema_tables t ON t.oid = a.attrelid
                WHERE a.attnum > 0 AND NOT a.attisdropped
                    AND (pg_catalog.pg_has_role(t.relowner, 'USAGE')
                        OR pg_catalog.has_column_privilege(
                            a.attrelid, a.attnum, 'SELECT, INSERT, UPDATE, REFERENCES'))
                GROUP BY a.attrelid
            )
            SELECT
                c.table_name,
                GREATEST(0, c.reltuples::bigint) AS estimated_row_count,
                CASE
                    WHEN c.relkind = 'p' THEN
                        COALESCE((
                            WITH RECURSIVE partition_tree(relid) AS (
                                SELECT c.oid
                                UNION ALL
                                SELECT inheritance.inhrelid
                                FROM pg_inherits AS inheritance
                                JOIN partition_tree AS parent
                                    ON inheritance.inhparent = parent.relid
                            )
                            SELECT SUM(pg_table_size(partition_tree.relid))::bigint
                            FROM partition_tree
                            WHERE NOT EXISTS (
                                SELECT 1
                                FROM pg_inherits AS child
                                WHERE child.inhparent = partition_tree.relid
                            )
                        ), 0)
                    ELSE pg_table_size(c.oid)
                END AS size_bytes,
                COALESCE(cols.column_count, 0) AS column_count
            FROM schema_tables c
            LEFT JOIN column_counts cols ON cols.attrelid = c.oid
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            ps.setString(1, schemaName);
            return executeCancellable(
                    ps,
                    () -> {
                        List<TableInfo> result = new ArrayList<>();
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                result.add(
                                        new TableInfo(
                                                rs.getString("table_name"),
                                                nonNegativeRowEstimate(
                                                        rs.getLong("estimated_row_count")),
                                                rs.getInt("column_count"),
                                                rs.getLong("size_bytes")));
                            }
                        }
                        return result;
                    });
        }
    }

    private List<IndexInfo> getIndexes(Connection conn, String schemaName) throws SQLException {
        String sql =
                """
            SELECT
                i.tablename AS table_name,
                i.indexname AS index_name,
                i.indexdef AS index_def,
                CASE
                    WHEN c.relkind = 'I' THEN
                        COALESCE((
                            WITH RECURSIVE partition_tree(relid) AS (
                                SELECT c.oid
                                UNION ALL
                                SELECT inheritance.inhrelid
                                FROM pg_inherits AS inheritance
                                JOIN partition_tree AS parent
                                    ON inheritance.inhparent = parent.relid
                            )
                            SELECT SUM(pg_relation_size(partition_tree.relid))::bigint
                            FROM partition_tree
                            WHERE NOT EXISTS (
                                SELECT 1
                                FROM pg_inherits AS child
                                WHERE child.inhparent = partition_tree.relid
                            )
                        ), 0)
                    ELSE pg_relation_size(c.oid)
                END AS size_bytes,
                ix.indisunique AS is_unique,
                ix.indisprimary AS is_primary
            FROM
                pg_indexes i
            JOIN pg_class c ON c.relname = i.indexname
            JOIN pg_namespace n ON n.oid = c.relnamespace AND n.nspname = i.schemaname
            JOIN pg_index ix ON ix.indexrelid = c.oid
            WHERE
                i.schemaname = ?
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            ps.setString(1, schemaName);
            return executeCancellable(
                    ps,
                    () -> {
                        List<IndexInfo> result = new ArrayList<>();
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                result.add(
                                        new IndexInfo(
                                                rs.getString("table_name"),
                                                rs.getString("index_name"),
                                                rs.getString("index_def"),
                                                rs.getLong("size_bytes"),
                                                rs.getBoolean("is_unique"),
                                                rs.getBoolean("is_primary")));
                            }
                        }
                        return result;
                    });
        }
    }

    private List<ForeignKeyInfo> getForeignKeys(Connection conn, String schemaName)
            throws SQLException {
        // Optimized pg_catalog query using LATERAL unnest to accurately map composite keys
        String sql =
                """
            SELECT
                c.conname AS constraint_name,
                c_src.relname AS source_table,
                a_src.attname AS source_column,
                n_tgt.nspname AS foreign_schema,
                c_tgt.relname AS foreign_table,
                a_tgt.attname AS foreign_column
            FROM pg_constraint c
            JOIN pg_namespace n ON n.oid = c.connamespace
            JOIN pg_class c_src ON c_src.oid = c.conrelid
            JOIN pg_class c_tgt ON c_tgt.oid = c.confrelid
            JOIN pg_namespace n_tgt ON n_tgt.oid = c_tgt.relnamespace
            CROSS JOIN LATERAL unnest(c.conkey, c.confkey) WITH ORDINALITY AS u(src_attnum, tgt_attnum, ord)
            JOIN pg_attribute a_src ON a_src.attrelid = c.conrelid AND a_src.attnum = u.src_attnum
            JOIN pg_attribute a_tgt ON a_tgt.attrelid = c.confrelid AND a_tgt.attnum = u.tgt_attnum
            WHERE c.contype = 'f'
            AND n.nspname = ?
            ORDER BY c_src.relname, c.conname, u.ord
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            ps.setString(1, schemaName);
            return executeCancellable(
                    ps,
                    () -> {
                        List<ForeignKeyInfo> result = new ArrayList<>();
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                result.add(
                                        new ForeignKeyInfo(
                                                rs.getString("source_table"),
                                                rs.getString("constraint_name"),
                                                rs.getString("source_column"),
                                                rs.getString("foreign_table"),
                                                rs.getString("foreign_column"),
                                                rs.getString("foreign_schema")));
                            }
                        }
                        return result;
                    });
        }
    }

    public MissingIndexAnalysis findMissingIndexes(String schemaName) throws SQLException {
        return findMissingIndexes(schemaName, DEFAULT_MIN_TABLE_SIZE_BYTES);
    }

    /**
     * Finds tables with more than 100 sequential scans and 10,000 tuples read, where sequential
     * scans exceed twice the index scans (or index scan statistics are absent). Tables must be at
     * least {@code minTableSizeBytes} bytes, including TOAST storage but excluding indexes. Use
     * zero to disable the table-size filter.
     */
    public MissingIndexAnalysis findMissingIndexes(String schemaName, long minTableSizeBytes)
            throws SQLException {
        if (minTableSizeBytes < 0) {
            throw new IllegalArgumentException("Minimum table size must be non-negative");
        }
        String safeSchema = validateSchemaName(schemaName);
        String sql =
                """
            SELECT
                relname AS table_name,
                seq_scan,
                seq_tup_read,
                idx_scan,
                idx_tup_fetch
            FROM
                pg_stat_user_tables
            WHERE
                schemaname = ?
                AND seq_scan > 100 AND seq_tup_read > 10000
                AND (idx_scan IS NULL OR seq_scan::numeric > 2 * idx_scan::numeric)
                AND pg_table_size(relid) >= ?
            ORDER BY
                seq_tup_read DESC
            LIMIT 20
            """;
        try (PoolLease pool = acquirePool();
                Connection conn = pool.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            ps.setString(1, safeSchema);
            ps.setLong(2, minTableSizeBytes);
            List<MissingIndexCandidate> candidates =
                    executeCancellable(
                            ps,
                            () -> {
                                List<MissingIndexCandidate> rows = new ArrayList<>();
                                try (ResultSet rs = ps.executeQuery()) {
                                    while (rs.next()) {
                                        rows.add(
                                                new MissingIndexCandidate(
                                                        rs.getString("table_name"),
                                                        rs.getLong("seq_scan"),
                                                        rs.getLong("seq_tup_read"),
                                                        rs.getLong("idx_scan"),
                                                        rs.getLong("idx_tup_fetch")));
                                    }
                                }
                                return rows;
                            });
            return new MissingIndexAnalysis(candidates);
        }
    }

    public SlowQueryAnalysis findSlowQueries() throws SQLException {
        return findSlowQueries(DEFAULT_SLOW_QUERY_LIMIT);
    }

    /**
     * Finds statements by descending cumulative execution time, returning at most {@code limit}.
     * The limit is clamped to between 1 and {@link #MAX_SLOW_QUERY_LIMIT}.
     */
    public SlowQueryAnalysis findSlowQueries(int limit) throws SQLException {
        int effectiveLimit = slowQueryLimit(limit);
        String extensionSchema = null;
        try (PoolLease pool = acquirePool();
                Connection conn = pool.getConnection()) {
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
                extensionSchema =
                        executeCancellable(
                                stmt,
                                () -> {
                                    try (ResultSet rs =
                                            stmt.executeQuery(
                                                    """
                                                    SELECT n.nspname AS schema_name
                                                    FROM pg_extension e
                                                    JOIN pg_namespace n ON n.oid = e.extnamespace
                                                    WHERE e.extname = 'pg_stat_statements'
                                                    """)) {
                                        return rs.next() ? rs.getString("schema_name") : null;
                                    }
                                });
            } catch (SQLException e) {
                if (Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                LOGGER.log(
                        Logger.Level.DEBUG,
                        "Could not check pg_stat_statements availability; assuming it is absent",
                        e);
            }

            if (extensionSchema == null) {
                return new SlowQueryAnalysis(false, List.of());
            }
            String quotedExtensionSchema = quoteIdentifier(extensionSchema);

            // Universal JSON-based query bypassing parse-time column validation for backward
            // compatibility (PG 12 / 13+)
            String sql =
                    """
                SELECT
                    query,
                    calls,
                    COALESCE(
                        (row_to_json(pss)->>'total_exec_time')::numeric,
                        (row_to_json(pss)->>'total_time')::numeric,
                        0.0
                    ) AS compatible_total_time,
                    COALESCE(
                        (row_to_json(pss)->>'mean_exec_time')::numeric,
                        (row_to_json(pss)->>'mean_time')::numeric,
                        0.0
                    ) AS compatible_mean_time,
                    COALESCE(
                        (row_to_json(pss)->>'max_exec_time')::numeric,
                        (row_to_json(pss)->>'max_time')::numeric,
                        0.0
                    ) AS compatible_max_time,
                    rows
                FROM
                    %s.pg_stat_statements pss
                WHERE
                    dbid = (SELECT oid FROM pg_database WHERE datname = current_database())
                ORDER BY
                    compatible_total_time DESC
                LIMIT ?
                """
                            .formatted(quotedExtensionSchema);
            List<SlowQueryInfo> slowQueries;
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
                stmt.setInt(1, effectiveLimit);
                slowQueries =
                        executeCancellable(
                                stmt,
                                () -> {
                                    List<SlowQueryInfo> rows = new ArrayList<>();
                                    try (ResultSet rs = stmt.executeQuery()) {
                                        while (rs.next()) {
                                            String rawQuery = rs.getString("query");
                                            String sanitizedQuery = sanitizeQuery(rawQuery);
                                            rows.add(
                                                    new SlowQueryInfo(
                                                            sanitizedQuery,
                                                            rs.getLong("calls"),
                                                            rs.getDouble("compatible_total_time"),
                                                            rs.getDouble("compatible_mean_time"),
                                                            rs.getDouble("compatible_max_time"),
                                                            rs.getLong("rows")));
                                        }
                                    }
                                    return rows;
                                });
            } catch (SQLException e) {
                if (Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                throw new SQLException("Failed to read pg_stat_statements: " + e.getMessage(), e);
            }
            return new SlowQueryAnalysis(true, slowQueries);
        }
    }

    static int slowQueryLimit(int limit) {
        return Math.clamp(limit, 1, MAX_SLOW_QUERY_LIMIT);
    }

    private static String quoteIdentifier(String identifier) throws SQLException {
        if (identifier.isEmpty() || identifier.indexOf('\0') >= 0) {
            throw new SQLException("Invalid pg_stat_statements schema identifier");
        }
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    // pg_class.reltuples is -1 until ANALYZE or VACUUM. Callers treat the value as a count.
    static long nonNegativeRowEstimate(long estimate) {
        return Math.max(0L, estimate);
    }

    static String sanitizeQuery(String query) {
        if (query == null) return null;
        // Redact literals in password statements, then every credential pattern the other
        // tool outputs are scrubbed for (bearer and basic tokens, API keys, JWTs, JDBC URLs).
        String sanitized =
                PASSWORD_LITERAL.matcher(query).replaceAll(match -> match.group(1) + "'***'");
        return SensitiveDataRedactor.redact(sanitized);
    }

    // The literal after PASSWORD or IDENTIFIED BY: a quoted string whose quote is escaped by
    // doubling it ('p''w'), an E'...' string with backslash escapes, or a dollar-quoted string
    // ($$pw$$, $tag$pw$tag$). Group 1 is the keyword that is kept.
    private static final Pattern PASSWORD_LITERAL =
            Pattern.compile(
                    "(password\\s*(?:=\\s*)?|identified\\s+by\\s*)"
                            + "(?:E'(?:''|\\\\.|[^'\\\\])*'"
                            + "|'(?:''|[^'])*'"
                            + "|\\$\\$.*?\\$\\$"
                            + "|\\$([A-Za-z_][A-Za-z0-9_]*)\\$.*?\\$\\2\\$)",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
}
