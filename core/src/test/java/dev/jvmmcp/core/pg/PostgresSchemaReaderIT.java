package dev.jvmmcp.core.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.jvmmcp.core.pg.PostgresModels.*;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class PostgresSchemaReaderIT {

    @Container
    private static final PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(
                            org.testcontainers.utility.DockerImageName.parse(
                                            System.getProperty(
                                                    "tc.postgres.image", "postgres:15-alpine"))
                                    .asCompatibleSubstituteFor("postgres"))
                    .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");

    private static PostgresSchemaReader reader;
    private static String cleanJdbcUrl;

    @BeforeAll
    static void setUp() throws Exception {
        try (Connection conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                Statement stmt = conn.createStatement()) {

            stmt.execute(
                    "CREATE TABLE users (id SERIAL PRIMARY KEY, username VARCHAR(50) UNIQUE NOT NULL)");
            stmt.execute(
                    "CREATE TABLE orders (id SERIAL PRIMARY KEY, user_id INT REFERENCES users(id), total DECIMAL)");
            stmt.execute("CREATE INDEX idx_orders_user_id ON orders(user_id)");

            stmt.execute(
                    "INSERT INTO users (username) SELECT 'test' || i FROM generate_series(1, 150) AS i");
            stmt.execute(
                    "INSERT INTO orders (user_id, total) SELECT i, i * 10.0 FROM generate_series(1, 150) AS i");

            // Create a "Large" table > 10MB to test the missing index size heuristic (Trick A)
            stmt.execute(
                    "CREATE TABLE large_table AS SELECT i AS id, md5(i::text) AS dummy_data FROM generate_series(1, 400000) AS i");
            // Do sequential scans on large_table to trigger missing index heuristics (needs > 100
            // seq scans)
            for (int i = 0; i < 105; i++) {
                stmt.execute("SELECT count(*) FROM large_table WHERE dummy_data = 'nonexistent'");
                stmt.execute("SELECT count(*) FROM users WHERE username = 'nonexistent'");
                stmt.execute("SELECT count(*) FROM orders WHERE total = -1");
            }

            // Generate some stats for pg_stat_user_tables
            stmt.execute("ANALYZE users");
            stmt.execute("ANALYZE orders");
            stmt.execute("ANALYZE large_table");
        }

        String rawUrl = postgres.getJdbcUrl();
        cleanJdbcUrl = rawUrl.contains("?") ? rawUrl.substring(0, rawUrl.indexOf('?')) : rawUrl;
        reader =
                new PostgresSchemaReader(
                        cleanJdbcUrl, postgres.getUsername(), postgres.getPassword());
    }

    @AfterAll
    static void tearDown() {
        // Container is stopped automatically by Testcontainers
    }

    @Test
    void testInspectSchema() throws Exception {
        SchemaInfo schemaInfo = reader.inspectSchema("public");
        assertThat(schemaInfo.schemaName()).isEqualTo("public");
        assertThat(schemaInfo.tables())
                .extracting(TableInfo::tableName)
                .contains("users", "orders", "large_table");

        assertThat(schemaInfo.foreignKeys()).hasSize(1);
        assertThat(schemaInfo.foreignKeys().getFirst().tableName()).isEqualTo("orders");
        assertThat(schemaInfo.foreignKeys().getFirst().foreignTableName()).isEqualTo("users");
        assertThat(schemaInfo.foreignKeys().getFirst().foreignSchema()).isEqualTo("public");
        assertThat(schemaInfo.foreignKeys().getFirst().sourceColumn()).isEqualTo("user_id");
        assertThat(schemaInfo.foreignKeys().getFirst().foreignColumn()).isEqualTo("id");
    }

    @Test
    void testForeignKeyNamesAcrossSchemasWithQuotedTables() throws Exception {
        try (Connection conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA issue_72_source");
            stmt.execute("CREATE SCHEMA issue_72_target");
            stmt.execute("CREATE TABLE issue_72_target.\"Account\" (id INT PRIMARY KEY)");
            stmt.execute(
                    "CREATE TABLE issue_72_source.\"Order Items\" (id INT PRIMARY KEY, account_id INT REFERENCES issue_72_target.\"Account\"(id))");
        }

        SchemaInfo schemaInfo = reader.inspectSchema("issue_72_source");
        assertThat(schemaInfo.tables()).extracting(TableInfo::tableName).contains("Order Items");
        assertThat(schemaInfo.foreignKeys()).hasSize(1);
        ForeignKeyInfo foreignKey = schemaInfo.foreignKeys().getFirst();
        assertThat(foreignKey.tableName()).isEqualTo("Order Items");
        assertThat(foreignKey.foreignTableName()).isEqualTo("Account");
        assertThat(foreignKey.foreignSchema()).isEqualTo("issue_72_target");
        assertThat(foreignKey.sourceColumn()).isEqualTo("account_id");
        assertThat(foreignKey.foreignColumn()).isEqualTo("id");
    }

    @Test
    void testCompositeForeignKeyPreservesColumnOrder() throws Exception {
        try (Connection conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                Statement stmt = conn.createStatement()) {

            stmt.execute("CREATE SCHEMA issue_418_fk");

            stmt.execute(
                    """
                        CREATE TABLE issue_418_fk.parent (
                        a INT,
                        b INT,
                        PRIMARY KEY (b, a)
                        )
                        """);

            stmt.execute(
                    """
                        CREATE TABLE issue_418_fk.child (
                        x INT,
                        y INT,
                        CONSTRAINT composite_fk
                                FOREIGN KEY (y, x)
                                REFERENCES issue_418_fk.parent (b, a)
                        )
                        """);
        }

        SchemaInfo schemaInfo = reader.inspectSchema("issue_418_fk");

        assertThat(schemaInfo.foreignKeys())
                .extracting(ForeignKeyInfo::sourceColumn, ForeignKeyInfo::foreignColumn)
                .containsExactly(tuple("y", "b"), tuple("x", "a"));
    }

    @Test
    void testColumnCountsAcrossLargeSchema() throws Exception {
        List<Tuple> expectedCounts = new ArrayList<>();
        try (Connection conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA column_counts");
            for (int i = 0; i < 128; i++) {
                String table = "sample_" + i;
                stmt.addBatch("CREATE TABLE column_counts." + table + " (id INT, label TEXT)");
                expectedCounts.add(tuple(table, 2));
            }
            stmt.executeBatch();
            stmt.execute("CREATE SCHEMA other_column_counts");
            stmt.execute("CREATE TABLE other_column_counts.sample_0 (id INT)");
            stmt.execute("CREATE TABLE column_counts.dropped_column (id INT, discarded TEXT)");
            stmt.execute("ALTER TABLE column_counts.dropped_column DROP COLUMN discarded");
            stmt.execute("CREATE TABLE column_counts.zero_columns ()");
        }
        expectedCounts.add(tuple("dropped_column", 1));
        expectedCounts.add(tuple("zero_columns", 0));

        assertThat(reader.inspectSchema("column_counts").tables())
                .extracting(TableInfo::tableName, TableInfo::columnCount)
                .containsExactlyInAnyOrderElementsOf(expectedCounts);
    }

    @Test
    void testColumnCountsRespectColumnPrivileges() throws Exception {
        String password = "local-test-password";
        try (Connection conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE ROLE column_counts_reader LOGIN PASSWORD '" + password + "'");
            stmt.execute("CREATE SCHEMA restricted_counts");
            stmt.execute("CREATE TABLE restricted_counts.partial_access (id INT, note TEXT)");
            stmt.execute("CREATE TABLE restricted_counts.delete_only (id INT)");
            stmt.execute("CREATE TABLE restricted_counts.hidden (id INT)");
            stmt.execute("GRANT USAGE ON SCHEMA restricted_counts TO column_counts_reader");
            stmt.execute(
                    "GRANT SELECT (id) ON restricted_counts.partial_access TO column_counts_reader");
            stmt.execute("GRANT DELETE ON restricted_counts.delete_only TO column_counts_reader");
        }

        try (PostgresSchemaReader restrictedReader =
                new PostgresSchemaReader(cleanJdbcUrl, "column_counts_reader", password)) {
            assertThat(restrictedReader.inspectSchema("restricted_counts").tables())
                    .extracting(TableInfo::tableName, TableInfo::columnCount)
                    .containsExactlyInAnyOrder(tuple("partial_access", 1), tuple("delete_only", 0));
        }
    }

    @Test
    void testTableSizeIncludesToastStorage() throws Exception {
        long mainForkSize;
        long expectedTableSize;
        try (Connection conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE toast_table (id SERIAL PRIMARY KEY, payload TEXT NOT NULL)");
            stmt.execute(
                    """
                    INSERT INTO toast_table (payload)
                    SELECT string_agg(md5(random()::text), '')
                    FROM generate_series(1, 10) AS row_values(row_number)
                    CROSS JOIN generate_series(1, 4096) AS chunks(chunk_number)
                    GROUP BY row_values.row_number
                    """);

            try (ResultSet rs =
                    stmt.executeQuery(
                            "SELECT pg_relation_size('public.toast_table'::regclass), "
                                    + "pg_table_size('public.toast_table'::regclass)")) {
                rs.next();
                mainForkSize = rs.getLong(1);
                expectedTableSize = rs.getLong(2);
            }
        }

        TableInfo table =
                reader.inspectSchema("public").tables().stream()
                        .filter(candidate -> candidate.tableName().equals("toast_table"))
                        .findFirst()
                        .orElseThrow();

        assertThat(expectedTableSize).isGreaterThan(mainForkSize);
        assertThat(table.sizeBytes()).isEqualTo(expectedTableSize);
    }

    @Test
    void testPartitionedTableSizeIncludesLeafPartitions() throws Exception {
        long expectedTableSize;
        try (Connection conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute(
                    """
                    CREATE TABLE partitioned_events (
                        id INTEGER NOT NULL,
                        payload TEXT NOT NULL
                    ) PARTITION BY RANGE (id)
                    """);
            stmt.execute(
                    """
                    CREATE TABLE partitioned_events_0_100
                    PARTITION OF partitioned_events
                    FOR VALUES FROM (0) TO (100)
                    """);
            stmt.execute(
                    """
                    CREATE TABLE partitioned_events_100_200
                    PARTITION OF partitioned_events
                    FOR VALUES FROM (100) TO (200)
                    """);
            stmt.execute(
                    "INSERT INTO partitioned_events (id, payload) "
                            + "SELECT i, md5(i::text) FROM generate_series(0, 199) AS i");
            stmt.execute(
                    "CREATE INDEX idx_partitioned_events_payload ON partitioned_events(payload)");

            try (ResultSet rs =
                    stmt.executeQuery(
                            """
                            SELECT pg_table_size('public.partitioned_events_0_100'::regclass)
                                    + pg_table_size('public.partitioned_events_100_200'::regclass)
                            """)) {
                rs.next();
                expectedTableSize = rs.getLong(1);
            }
        }

        TableInfo table =
                reader.inspectSchema("public").tables().stream()
                        .filter(candidate -> candidate.tableName().equals("partitioned_events"))
                        .findFirst()
                        .orElseThrow();

        assertThat(expectedTableSize).isPositive();
        assertThat(table.sizeBytes()).isEqualTo(expectedTableSize);
    }

    @Test
    void testPartitionedIndexSizeIncludesLeafPartitions() throws Exception {
        long expectedIndexSize;

        try (Connection conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(),
                                postgres.getUsername(),
                                postgres.getPassword());
                Statement stmt = conn.createStatement()) {

            stmt.execute("CREATE SCHEMA issue_418_idx");

            stmt.execute(
                    """
                                CREATE TABLE issue_418_idx.events (
                                id INT NOT NULL,
                                payload TEXT NOT NULL
                                ) PARTITION BY RANGE (id)
                                """);

            stmt.execute(
                    """
                                CREATE TABLE issue_418_idx.events_0_100
                                PARTITION OF issue_418_idx.events
                                FOR VALUES FROM (0) TO (100)
                                PARTITION BY RANGE (id)
                                """);

            stmt.execute(
                    """
                                CREATE TABLE issue_418_idx.events_0_50
                                PARTITION OF issue_418_idx.events_0_100
                                FOR VALUES FROM (0) TO (50)
                                """);

            stmt.execute(
                    """
                                CREATE TABLE issue_418_idx.events_50_100
                                PARTITION OF issue_418_idx.events_0_100
                                FOR VALUES FROM (50) TO (100)
                                """);

            stmt.execute(
                    """
                                CREATE TABLE issue_418_idx.events_100_200
                                PARTITION OF issue_418_idx.events
                                FOR VALUES FROM (100) TO (200)
                                """);

            stmt.execute(
                    """
                                INSERT INTO issue_418_idx.events (id, payload)
                                SELECT i, md5(i::text)
                                FROM generate_series(0, 199) AS i
                                """);

            stmt.execute(
                    """
                                CREATE INDEX idx_events_payload
                                ON issue_418_idx.events(payload)
                                """);

            try (ResultSet rs =
                    stmt.executeQuery(
                            """
                                        SELECT
                                        pg_relation_size(
                                                'issue_418_idx.events_0_50_payload_idx'::regclass)
                                        + pg_relation_size(
                                                'issue_418_idx.events_50_100_payload_idx'::regclass)
                                        + pg_relation_size(
                                                'issue_418_idx.events_100_200_payload_idx'::regclass)
                                        """)) {
                assertThat(rs.next()).isTrue();
                expectedIndexSize = rs.getLong(1);
            }
        }

        IndexInfo index =
                reader.inspectSchema("issue_418_idx").indexes().stream()
                        .filter(candidate -> candidate.indexName().equals("idx_events_payload"))
                        .findFirst()
                        .orElseThrow();

        assertThat(expectedIndexSize).isPositive();
        assertThat(index.sizeBytes()).isEqualTo(expectedIndexSize);
    }

    @Test
    void testFindMissingIndexesThreshold() throws Exception {
        MissingIndexAnalysis analysis = reader.findMissingIndexes("public");
        assertThat(analysis).isNotNull();

        // large_table should appear because it exceeds 10MB and we did a Seq Scan
        assertThat(analysis.candidates())
                .extracting(MissingIndexCandidate::tableName)
                .contains("large_table");

        // users and orders stay below the default 1 MiB threshold, even if they had seq scans
        assertThat(analysis.candidates())
                .extracting(MissingIndexCandidate::tableName)
                .doesNotContain("users", "orders");
    }

    @Test
    void testLruDataSourceEviction() throws Exception {
        // We simulate 6 distinct logical DBs by appending an application_name param
        for (int i = 1; i <= 6; i++) {
            String dynamicUrl = cleanJdbcUrl + "?ApplicationName=tenant_" + i;
            PostgresSchemaReader dynamicReader =
                    new PostgresSchemaReader(
                            dynamicUrl, postgres.getUsername(), postgres.getPassword());
            dynamicReader.inspectSchema("public"); // triggers getConnection()
        }

        // The cache capacity is 5. We inserted 6. The 1st one (tenant_1) should have been evicted.
        // We can't easily assert the static map is size 5 without reflection, but we can verify
        // no OutOfMemory occurs and the operations succeed. We can verify the logic via reflection
        // if necessary:
        try {
            java.lang.reflect.Field field =
                    PostgresSchemaReader.class.getDeclaredField("DATA_SOURCES");
            field.setAccessible(true);
            java.util.Map<?, ?> cache = (java.util.Map<?, ?>) field.get(null);
            assertThat(cache).hasSize(5);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void testFindSlowQueries() throws Exception {
        SlowQueryAnalysis analysis = reader.findSlowQueries();
        assertThat(analysis).isNotNull();
        assertThat(analysis.pgStatStatementsAvailable()).isFalse();
        assertThat(analysis.slowQueries()).isEmpty();
    }

    @Test
    void testFindSlowQueriesWithExtension() throws Exception {
        try (Connection conn =
                        DriverManager.getConnection(
                                cleanJdbcUrl, postgres.getUsername(), postgres.getPassword());
                Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE DATABASE slow_queries");
        }
        String url = cleanJdbcUrl.substring(0, cleanJdbcUrl.lastIndexOf('/') + 1) + "slow_queries";
        try (Connection conn =
                        DriverManager.getConnection(
                                url, postgres.getUsername(), postgres.getPassword());
                Statement stmt = conn.createStatement();
                PostgresSchemaReader slowReader =
                        new PostgresSchemaReader(
                                url, postgres.getUsername(), postgres.getPassword())) {
            stmt.execute("CREATE SCHEMA extensions");
            stmt.execute("CREATE EXTENSION pg_stat_statements SCHEMA extensions");
            try (ResultSet rs = stmt.executeQuery("SHOW search_path")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).doesNotContain("extensions");
            }
            for (int i = 0; i < 40; i++) {
                stmt.execute("SELECT pg_sleep(0.005) FROM generate_series(1, 1)");
            }
            stmt.execute("SELECT pg_sleep(0.02)");

            SlowQueryAnalysis analysis = slowReader.findSlowQueries(100);
            assertThat(analysis.pgStatStatementsAvailable()).isTrue();
            assertThat(analysis.slowQueries())
                    .extracting(SlowQueryInfo::totalTimeMs)
                    .isSortedAccordingTo(java.util.Comparator.reverseOrder());
            List<SlowQueryInfo> workloads =
                    analysis.slowQueries().stream()
                            .filter(query -> query.query().startsWith("SELECT pg_sleep"))
                            .toList();
            assertThat(workloads).hasSize(2);
            SlowQueryInfo frequent =
                    workloads.stream()
                            .filter(query -> query.calls() == 40)
                            .findFirst()
                            .orElseThrow();
            assertThat(frequent.totalTimeMs()).isPositive();
            assertThat(frequent.meanTimeMs()).isPositive();
            assertThat(frequent.maxTimeMs()).isPositive();
            assertThat(frequent.totalTimeMs()).isGreaterThanOrEqualTo(frequent.maxTimeMs());
            assertThat(frequent.totalTimeMs())
                    .isCloseTo(
                            frequent.meanTimeMs() * frequent.calls(),
                            org.assertj.core.data.Offset.offset(0.001));
        }
    }
}
