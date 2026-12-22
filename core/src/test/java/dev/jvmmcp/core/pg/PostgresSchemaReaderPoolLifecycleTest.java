package dev.jvmmcp.core.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.MockedConstruction;

@Timeout(30)
class PostgresSchemaReaderPoolLifecycleTest {
    private final String urlPrefix = "jdbc:postgresql://localhost/issue417_" + UUID.randomUUID();
    private final List<PostgresSchemaReader> readers = new ArrayList<>();
    private final List<CountDownLatch> gates = new ArrayList<>();
    private final Map<HikariDataSource, Fixture> fixtures = new IdentityHashMap<>();
    private final Map<HikariDataSource, HikariConfig> configs = new IdentityHashMap<>();
    private ExecutorService workers;
    private MockedConstruction<HikariDataSource> pools;
    private Object cacheMonitor;
    private final AtomicBoolean initHeldCacheMonitor = new AtomicBoolean();
    private final AtomicReference<RuntimeException> pendingInitFailure = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        workers = Executors.newVirtualThreadPerTaskExecutor();
        cacheMonitor = cache();
        // Construction mocks are thread-local: seed pools on this thread, then let workers
        // exercise the real shared cache and lifecycle with those pools.
        pools =
                mockConstruction(
                        HikariDataSource.class,
                        (pool, context) -> {
                            // Record whether initialization ran while holding the cache monitor
                            // (issue #501: it must not) and allow a test to simulate a failing
                            // HikariDataSource initialization.
                            if (Thread.holdsLock(cacheMonitor)) {
                                initHeldCacheMonitor.set(true);
                            }
                            RuntimeException failure = pendingInitFailure.getAndSet(null);
                            if (failure != null) {
                                throw failure;
                            }
                            Fixture fixture = fixture(pool);
                            fixtures.put(pool, fixture);
                            if (!context.arguments().isEmpty()
                                    && context.arguments().getFirst()
                                            instanceof HikariConfig config) {
                                configs.put(pool, config);
                            }
                            when(pool.getConnection()).thenReturn(fixture.connection());
                        });
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            gates.forEach(CountDownLatch::countDown);
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            readers.forEach(PostgresSchemaReader::close);
            try {
                Map<String, ?> cache = cache();
                synchronized (cache) {
                    cache.keySet().removeIf(key -> key.startsWith(urlPrefix));
                }
            } finally {
                pools.close();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void evictionWaitsForBlockedConnectionAcquisition(Operation operation) throws Exception {
        PostgresSchemaReader reader = seed(operation);
        Fixture fixture = latest();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = gate();
        when(fixture.pool().getConnection())
                .thenAnswer(
                        invocation -> {
                            entered.countDown();
                            await(release);
                            if (fixture.pool().isClosed())
                                throw new SQLException("Pool has been closed");
                            return fixture.connection();
                        });
        doAnswer(
                        invocation -> {
                            when(fixture.pool().isClosed()).thenReturn(true);
                            return null;
                        })
                .when(fixture.pool())
                .close();

        Future<?> call = call(operation, reader);
        await(entered);
        churn();

        verify(fixture.pool(), never()).close();
        assertThat(cache()).hasSize(5);
        release.countDown();
        call.get(5, TimeUnit.SECONDS);
        verify(fixture.pool()).close();
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void evictionWaitsForQueryAndConnectionCleanup(Operation operation) throws Exception {
        PostgresSchemaReader reader = seed(operation);
        Fixture fixture = latest();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = gate();
        blockQuery(fixture, entered, release);

        Future<?> call = call(operation, reader);
        await(entered);
        churn();

        verify(fixture.pool(), never()).close();
        verify(fixture.connection(), never()).close();
        release.countDown();
        call.get(5, TimeUnit.SECONDS);
        var order = inOrder(fixture.connection(), fixture.pool());
        order.verify(fixture.connection()).close();
        order.verify(fixture.pool()).close();
    }

    @Test
    void evictionWaitsForLastOfTwoCallsSharingAPool() throws Exception {
        PostgresSchemaReader reader = seed(Operation.MISSING_INDEXES);
        Fixture first = latest();
        Fixture second = fixture(first.pool());
        when(first.pool().getConnection()).thenReturn(first.connection(), second.connection());
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        CountDownLatch firstRelease = gate();
        CountDownLatch secondRelease = gate();
        blockQuery(first, firstEntered, firstRelease);
        blockQuery(second, secondEntered, secondRelease);

        Future<?> firstCall = call(Operation.MISSING_INDEXES, reader);
        await(firstEntered);
        Future<?> secondCall = call(Operation.MISSING_INDEXES, reader);
        await(secondEntered);
        churn();
        firstRelease.countDown();
        firstCall.get(5, TimeUnit.SECONDS);
        verify(first.pool(), never()).close();
        secondRelease.countDown();
        secondCall.get(5, TimeUnit.SECONDS);
        verify(first.pool(), times(1)).close();
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void failedAcquisitionReleasesEvictedPool(Operation operation) throws Exception {
        PostgresSchemaReader reader = seed(operation);
        Fixture fixture = latest();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = gate();
        SQLException failure = new SQLException("Connection unavailable");
        when(fixture.pool().getConnection())
                .thenAnswer(
                        invocation -> {
                            entered.countDown();
                            await(release);
                            throw failure;
                        });
        Future<SQLException> call =
                workers.submit(
                        () -> {
                            try {
                                operation.run(reader);
                                return null;
                            } catch (SQLException e) {
                                return e;
                            }
                        });
        await(entered);
        churn();
        verify(fixture.pool(), never()).close();
        release.countDown();

        assertThat((Throwable) call.get(5, TimeUnit.SECONDS)).isSameAs(failure);
        verify(fixture.pool()).close();
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void failedQueryReleasesEvictedPool(Operation operation) throws Exception {
        PostgresSchemaReader reader = seed(operation);
        Fixture fixture = latest();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = gate();
        SQLException failure = new SQLException("Query failed");
        when(fixture.statement().executeQuery())
                .thenAnswer(
                        invocation -> {
                            entered.countDown();
                            await(release);
                            throw failure;
                        });
        Future<SQLException> call =
                workers.submit(
                        () -> {
                            try {
                                operation.run(reader);
                                return null;
                            } catch (SQLException e) {
                                return e;
                            }
                        });
        await(entered);
        churn();
        release.countDown();

        SQLException result = call.get(5, TimeUnit.SECONDS);
        assertThat((Throwable) result).isNotNull();
        if (operation == Operation.SLOW_QUERIES) {
            assertThat(result.getCause()).isSameAs(failure);
        } else {
            assertThat((Throwable) result).isSameAs(failure);
        }
        verify(fixture.connection()).close();
        verify(fixture.pool()).close();
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void failedConnectionCleanupStillReleasesEvictedPool(Operation operation) throws Exception {
        PostgresSchemaReader reader = seed(operation);
        Fixture fixture = latest();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = gate();
        blockQuery(fixture, entered, release);
        SQLException failure = new SQLException("Connection close failed");
        doThrow(failure).when(fixture.connection()).close();
        Future<SQLException> call =
                workers.submit(
                        () -> {
                            try {
                                operation.run(reader);
                                return null;
                            } catch (SQLException e) {
                                return e;
                            }
                        });
        await(entered);
        churn();
        verify(fixture.pool(), never()).close();
        release.countDown();

        assertThat((Throwable) call.get(5, TimeUnit.SECONDS)).isSameAs(failure);
        verify(fixture.pool()).close();
    }

    @Test
    void interruptedCallCancelsStatementAndReleasesEvictedPool() throws Exception {
        PostgresSchemaReader reader = seed(Operation.MISSING_INDEXES);
        Fixture fixture = latest();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = gate();
        blockQuery(fixture, entered, release);
        doAnswer(
                        invocation -> {
                            release.countDown();
                            return null;
                        })
                .when(fixture.statement())
                .cancel();
        AtomicReference<Thread> caller = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Future<SQLException> call =
                workers.submit(
                        () -> {
                            caller.set(Thread.currentThread());
                            try {
                                reader.findMissingIndexes("public");
                                return null;
                            } catch (SQLException e) {
                                interrupted.set(Thread.currentThread().isInterrupted());
                                return e;
                            }
                        });
        await(entered);
        churn();
        verify(fixture.pool(), never()).close();
        caller.get().interrupt();

        assertThat((Throwable) call.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(InterruptedException.class);
        assertThat(interrupted).isTrue();
        verify(fixture.statement()).cancel();
        verify(fixture.connection()).close();
        verify(fixture.pool()).close();
    }

    @Test
    void slowPoolClosureDoesNotHoldCacheMonitor() throws Exception {
        PostgresSchemaReader reader = seed(Operation.MISSING_INDEXES);
        Fixture fixture = latest();
        CountDownLatch queryEntered = new CountDownLatch(1);
        CountDownLatch queryRelease = gate();
        CountDownLatch closeEntered = new CountDownLatch(1);
        CountDownLatch closeRelease = gate();
        blockQuery(fixture, queryEntered, queryRelease);
        doAnswer(
                        invocation -> {
                            closeEntered.countDown();
                            await(closeRelease);
                            return null;
                        })
                .when(fixture.pool())
                .close();

        Future<?> call = call(Operation.MISSING_INDEXES, reader);
        await(queryEntered);
        PostgresSchemaReader other = churn();
        queryRelease.countDown();
        await(closeEntered);
        call(Operation.MISSING_INDEXES, other).get(5, TimeUnit.SECONDS);
        closeRelease.countDown();
        call.get(5, TimeUnit.SECONDS);
        verify(fixture.pool()).close();
    }

    @Test
    void idleEvictionRespectsLruAndEvictedKeysCreateFreshPools() throws Exception {
        PostgresSchemaReader first = seed(Operation.MISSING_INDEXES);
        Fixture firstPool = latest();
        PostgresSchemaReader second = seed(Operation.MISSING_INDEXES);
        Fixture secondPool = latest();
        for (int i = 0; i < 3; i++) seed(Operation.MISSING_INDEXES);
        first.findMissingIndexes("public");
        seed(Operation.MISSING_INDEXES);

        verify(firstPool.pool(), never()).close();
        verify(secondPool.pool()).close();
        assertThat(cache()).hasSize(5);
        assertThat(pools.constructed()).hasSize(6);
        second.findMissingIndexes("public");
        assertThat(pools.constructed()).hasSize(7);
        assertThat(latest().pool()).isNotSameAs(secondPool.pool());
        assertThat(cache()).hasSize(5);
        verify(secondPool.pool(), times(1)).close();
    }

    @Test
    void retiredPoolIsNotReusedWhileItsCallIsStillRunning() throws Exception {
        PostgresSchemaReader reader = seed(Operation.MISSING_INDEXES);
        Fixture retired = latest();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = gate();
        blockQuery(retired, entered, release);

        Future<?> call = call(Operation.MISSING_INDEXES, reader);
        await(entered);
        churn();
        reader.findMissingIndexes("public");
        Fixture replacement = latest();

        assertThat(replacement.pool()).isNotSameAs(retired.pool());
        verify(retired.pool(), never()).close();
        release.countDown();
        call.get(5, TimeUnit.SECONDS);
        verify(retired.pool()).close();
        verify(replacement.pool(), never()).close();
        reader.findMissingIndexes("public");
        assertThat(pools.constructed()).hasSize(7);
        assertThat(cache()).hasSize(5);
    }

    @Test
    void poolCloseFailureDoesNotReplaceQueryFailureOrBreakCache() throws Exception {
        PostgresSchemaReader reader = seed(Operation.MISSING_INDEXES);
        Fixture fixture = latest();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = gate();
        SQLException queryFailure = new SQLException("Query failed");
        when(fixture.statement().executeQuery())
                .thenAnswer(
                        invocation -> {
                            entered.countDown();
                            await(release);
                            throw queryFailure;
                        });
        doThrow(new IllegalStateException("Close failed")).when(fixture.pool()).close();

        Future<SQLException> call =
                workers.submit(
                        () -> {
                            try {
                                reader.findMissingIndexes("public");
                                return null;
                            } catch (SQLException e) {
                                return e;
                            }
                        });
        await(entered);
        PostgresSchemaReader other = churn();
        release.countDown();
        assertThat((Throwable) call.get(5, TimeUnit.SECONDS)).isSameAs(queryFailure);
        verify(fixture.pool()).close();
        other.findMissingIndexes("public");
        assertThat(cache()).hasSize(5);
    }

    @Test
    void poolInitializationRunsOutsideCacheMonitor() throws Exception {
        seed(Operation.SCHEMA);
        assertThat(initHeldCacheMonitor)
                .as(
                        "HikariDataSource initialization must not run while holding the"
                                + " DATA_SOURCES monitor (issue #501)")
                .isFalse();
    }

    @Test
    void failedInitializationThrowsSqlExceptionAndIsNotCached() throws Exception {
        RuntimeException poolInitFailure = new RuntimeException("pool init failed");
        pendingInitFailure.set(poolInitFailure);
        String url = urlPrefix + "_failinit";
        PostgresSchemaReader reader = new PostgresSchemaReader(url, null, null);
        readers.add(reader);

        assertThatThrownBy(() -> reader.inspectSchema("public"))
                .isInstanceOf(SQLException.class)
                .hasRootCause(poolInitFailure);

        synchronized (cacheMonitor) {
            assertThat(cache().keySet()).noneMatch(key -> key.startsWith(url));
        }
    }

    @Test
    void blankCredentialsReuseTheNullCredentialPool() throws Exception {
        String url = urlPrefix + "_creds";
        PostgresSchemaReader withNulls = new PostgresSchemaReader(url, null, null);
        readers.add(withNulls);
        withNulls.inspectSchema("public");
        int constructedAfterFirst = pools.constructed().size();

        PostgresSchemaReader withBlanks = new PostgresSchemaReader(url, "   ", "   ");
        readers.add(withBlanks);
        withBlanks.inspectSchema("public");

        assertThat(pools.constructed())
                .as("blank username/password must map to the same cache key as null credentials")
                .hasSize(constructedAfterFirst);
    }

    @Test
    void poolConfigEnforcesReadOnlyAndPgJdbcReadOnlyModeAlways() throws Exception {
        seed(Operation.SCHEMA);
        HikariConfig config = configs.get(latest().pool());
        assertThat(config).isNotNull();
        assertThat(config.isReadOnly()).isTrue();
        assertThat(config.getDataSourceProperties().getProperty("readOnlyMode"))
                .isEqualTo("always");
    }

    private PostgresSchemaReader seed(Operation operation) throws Exception {
        PostgresSchemaReader reader =
                new PostgresSchemaReader(urlPrefix + "_" + readers.size(), null, null);
        readers.add(reader);
        operation.run(reader);
        Fixture fixture = latest();
        clearInvocations(fixture.pool(), fixture.connection(), fixture.statement());
        return reader;
    }

    private PostgresSchemaReader churn() throws Exception {
        PostgresSchemaReader last = null;
        for (int i = 0; i < 5; i++) last = seed(Operation.MISSING_INDEXES);
        return last;
    }

    private Future<?> call(Operation operation, PostgresSchemaReader reader) {
        return workers.submit(
                () -> {
                    operation.run(reader);
                    return null;
                });
    }

    private CountDownLatch gate() {
        CountDownLatch gate = new CountDownLatch(1);
        gates.add(gate);
        return gate;
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(10, TimeUnit.SECONDS)).as("worker synchronization").isTrue();
    }

    private static void blockQuery(Fixture fixture, CountDownLatch entered, CountDownLatch release)
            throws SQLException {
        ResultSet rows = mock(ResultSet.class);
        when(fixture.statement().executeQuery())
                .thenAnswer(
                        invocation -> {
                            entered.countDown();
                            await(release);
                            return rows;
                        });
    }

    private Fixture latest() {
        return fixtures.get(pools.constructed().getLast());
    }

    private static Fixture fixture(HikariDataSource pool) throws SQLException {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(mock(ResultSet.class));
        Statement extensionCheck = mock(Statement.class);
        ResultSet extension = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(extensionCheck);
        when(extensionCheck.executeQuery(anyString())).thenReturn(extension);
        when(extension.next()).thenReturn(true);
        when(extension.getString("schema_name")).thenReturn("public");
        return new Fixture(pool, connection, statement);
    }

    private static Map<String, ?> cache() throws Exception {
        var field = PostgresSchemaReader.class.getDeclaredField("DATA_SOURCES");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, ?> cache = (Map<String, ?>) field.get(null);
        return cache;
    }

    private record Fixture(
            HikariDataSource pool, Connection connection, PreparedStatement statement) {}

    private enum Operation {
        SCHEMA,
        MISSING_INDEXES,
        SLOW_QUERIES;

        void run(PostgresSchemaReader reader) throws SQLException {
            switch (this) {
                case SCHEMA -> reader.inspectSchema("public");
                case MISSING_INDEXES -> reader.findMissingIndexes("public");
                case SLOW_QUERIES -> reader.findSlowQueries();
            }
        }
    }
}
