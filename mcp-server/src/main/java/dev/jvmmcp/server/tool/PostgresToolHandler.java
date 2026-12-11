package dev.jvmmcp.server.tool;

import dev.jvmmcp.core.pg.PostgresSchemaReader;
import dev.jvmmcp.core.util.SimpleJson;
import java.lang.System.Logger;
import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Handles PostgreSQL inspection tools: inspect_pg_schema, find_missing_indexes, find_slow_queries.
 */
public class PostgresToolHandler implements ToolHandler {

    @FunctionalInterface
    public interface SchemaReaderFactory {
        PostgresSchemaReader create(String url, String user, String password) throws Exception;
    }

    private static final Logger LOGGER = System.getLogger(PostgresToolHandler.class.getName());
    private static final int DEFAULT_POSTGRES_PORT = 5432;
    private static final long MAX_MIN_TABLE_SIZE_MB = Long.MAX_VALUE / (1024L * 1024L);

    private final SchemaReaderFactory readerFactory;
    private final Function<String, String> envProvider;
    private final String defaultUrl;
    private final boolean requireConfiguredUrlForEnvAuth;
    private final AtomicBoolean warnedUnboundEnvAuth = new AtomicBoolean();

    public PostgresToolHandler() {
        this(PostgresSchemaReader::new, System::getenv);
    }

    public PostgresToolHandler(SchemaReaderFactory readerFactory) {
        this(readerFactory, System::getenv);
    }

    public PostgresToolHandler(
            SchemaReaderFactory readerFactory, Function<String, String> envProvider) {
        this(readerFactory, envProvider, null, false);
    }

    public PostgresToolHandler(
            SchemaReaderFactory readerFactory,
            Function<String, String> envProvider,
            String defaultUrl,
            boolean requireConfiguredUrlForEnvAuth) {
        this.readerFactory = readerFactory;
        this.envProvider = envProvider;
        this.defaultUrl = defaultUrl;
        this.requireConfiguredUrlForEnvAuth = requireConfiguredUrlForEnvAuth;
    }

    private boolean hasDefaultUrl() {
        return defaultUrl != null && !defaultUrl.isBlank();
    }

    private List<String> requiredUrlArguments() {
        return hasDefaultUrl() ? List.of() : List.of("url");
    }

    private Map<String, Object> urlSchema() {
        if (hasDefaultUrl()) {
            return Map.of(
                    "type",
                    "string",
                    "description",
                    "JDBC URL (e.g. jdbc:postgresql://localhost:5432/db)",
                    "default",
                    defaultUrl);
        }
        return Map.of(
                "type",
                "string",
                "description",
                "JDBC URL (e.g. jdbc:postgresql://localhost:5432/db)");
    }

    @Override
    public List<String> toolNames() {
        return List.of("inspect_pg_schema", "find_missing_indexes", "find_slow_queries");
    }

    @Override
    public List<Map<String, Object>> toolDefinitions() {
        return List.of(
                Map.of(
                        "name",
                        "inspect_pg_schema",
                        "title",
                        "Inspect PostgreSQL Schema",
                        "annotations",
                        Map.of("readOnlyHint", true, "openWorldHint", true),
                        "description",
                        "Inspects PostgreSQL schema, tables, indexes, and foreign keys",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of(
                                        "user",
                                                Map.of(
                                                        "type", "string",
                                                        "description",
                                                                "Database username (default: PGUSER, then PG_USER)"),
                                        "password",
                                                Map.of(
                                                        "type", "string",
                                                        "description",
                                                                "Database password (default: PGPASSWORD, then PG_PASSWORD)"),
                                        "url", urlSchema(),
                                        "schema",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "description",
                                                        "Target schema (default: public)")),
                                "required",
                                requiredUrlArguments())),
                Map.of(
                        "name",
                        "find_missing_indexes",
                        "title",
                        "Find Missing Indexes",
                        "annotations",
                        Map.of("readOnlyHint", true, "openWorldHint", true),
                        "description",
                        "Finds missing indexes by analyzing seq_scan and idx_scan metrics",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of(
                                        "user",
                                                Map.of(
                                                        "type", "string",
                                                        "description",
                                                                "Database username (default: PGUSER, then PG_USER)"),
                                        "password",
                                                Map.of(
                                                        "type", "string",
                                                        "description",
                                                                "Database password (default: PGPASSWORD, then PG_PASSWORD)"),
                                        "url", urlSchema(),
                                        "schema",
                                                Map.of(
                                                        "type",
                                                        "string",
                                                        "description",
                                                        "Target schema (default: public)"),
                                        "minTableSizeMb",
                                                Map.of(
                                                        "maximum",
                                                        MAX_MIN_TABLE_SIZE_MB,
                                                        "type",
                                                        "integer",
                                                        "minimum",
                                                        0,
                                                        "default",
                                                        1,
                                                        "description",
                                                        "Minimum table size in MiB (default: 1, 0 disables the size filter)")),
                                "required",
                                requiredUrlArguments())),
                Map.of(
                        "name",
                        "find_slow_queries",
                        "title",
                        "Find Slow Queries",
                        "annotations",
                        Map.of("readOnlyHint", true, "openWorldHint", true),
                        "description",
                        "Finds slow queries using pg_stat_statements",
                        "inputSchema",
                        Map.of(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                Map.of(
                                        "user",
                                                Map.of(
                                                        "type", "string",
                                                        "description",
                                                                "Database username (default: PGUSER, then PG_USER)"),
                                        "password",
                                                Map.of(
                                                        "type", "string",
                                                        "description",
                                                                "Database password (default: PGPASSWORD, then PG_PASSWORD)"),
                                        "url", urlSchema(),
                                        "limit",
                                                Map.of(
                                                        "type",
                                                        "integer",
                                                        "minimum",
                                                        1,
                                                        "maximum",
                                                        PostgresSchemaReader.MAX_SLOW_QUERY_LIMIT,
                                                        "default",
                                                        PostgresSchemaReader
                                                                .DEFAULT_SLOW_QUERY_LIMIT,
                                                        "description",
                                                        "Maximum number of slow queries to return (default: 20, max: 100)")),
                                "required",
                                requiredUrlArguments())));
    }

    @Override
    public Map<String, Object> execute(String toolName, Map<String, Object> args) throws Exception {
        String explicitUrl = ToolArgs.getStringArg(args, "url", false);
        boolean hasDefaultUrl = hasDefaultUrl();
        if (hasDefaultUrl) {
            PostgresSchemaReader.validateJdbcUrl(defaultUrl);
        }
        String url;
        if (explicitUrl == null || explicitUrl.isBlank()) {
            if (!hasDefaultUrl) {
                ToolArgs.getStringArg(args, "url", true);
            }
            url = defaultUrl;
        } else {
            url = explicitUrl;
        }
        PostgresSchemaReader.validateJdbcUrl(url);
        url = withDefaultDatabase(url);

        String userArg = ToolArgs.getStringArg(args, "user", false);
        String passwordArg = ToolArgs.getStringArg(args, "password", false);
        String user;
        String password;
        boolean envCredentialsUsed = false;

        if (requireConfiguredUrlForEnvAuth && !hasDefaultUrl) {
            warnIfUnboundEnvCredentialsPresent();
            user = userArg;
            password = passwordArg;
        } else {
            String envUser = firstEnv("PGUSER", "PG_USER");
            String envPassword = firstEnv("PGPASSWORD", "PG_PASSWORD");
            boolean usedEnvUser = userArg == null && envUser != null;
            boolean usedEnvPassword = passwordArg == null && envPassword != null;
            user = userArg != null ? userArg : envUser;
            password = passwordArg != null ? passwordArg : envPassword;
            envCredentialsUsed =
                    (usedEnvUser && !envUser.isEmpty())
                            || (usedEnvPassword && !envPassword.isEmpty());
        }

        if (hasDefaultUrl && envCredentialsUsed && !sameTarget(defaultUrl, url)) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Configured PostgreSQL environment credentials can only be used with the configured --pg target");
        }

        List<Map<String, Object>> content = new ArrayList<>();
        try (PostgresSchemaReader reader = readerFactory.create(url, user, password)) {
            if ("inspect_pg_schema".equals(toolName)) {
                String rawSchema = ToolArgs.getStringArg(args, "schema", false);
                String schema = PostgresSchemaReader.validateSchemaName(rawSchema);
                content.add(
                        Map.of(
                                "type",
                                "text",
                                "text",
                                SimpleJson.toJson(reader.inspectSchema(schema))));
            } else if ("find_missing_indexes".equals(toolName)) {
                String rawSchema = ToolArgs.getStringArg(args, "schema", false);
                String schema = PostgresSchemaReader.validateSchemaName(rawSchema);
                long minTableSizeBytes = PostgresSchemaReader.DEFAULT_MIN_TABLE_SIZE_BYTES;
                Object rawMinTableSizeMb = args == null ? null : args.get("minTableSizeMb");
                if (rawMinTableSizeMb != null) {
                    long minTableSizeMb = ToolArgs.getLongArg(args, "minTableSizeMb", true);
                    boolean wholeNumber;
                    try {
                        wholeNumber =
                                new BigDecimal(rawMinTableSizeMb.toString().trim())
                                                .compareTo(BigDecimal.valueOf(minTableSizeMb))
                                        == 0;
                    } catch (NumberFormatException e) {
                        wholeNumber = false;
                    }
                    if (minTableSizeMb < 0
                            || minTableSizeMb > MAX_MIN_TABLE_SIZE_MB
                            || !wholeNumber) {
                        throw new IllegalArgumentException(
                                "Argument 'minTableSizeMb' must be a non-negative integer that fits in bytes");
                    }
                    minTableSizeBytes = minTableSizeMb * 1024L * 1024L;
                }
                content.add(
                        Map.of(
                                "type",
                                "text",
                                "text",
                                SimpleJson.toJson(
                                        reader.findMissingIndexes(schema, minTableSizeBytes))));
            } else if ("find_slow_queries".equals(toolName)) {
                int limit =
                        ToolArgs.getIntArg(
                                args,
                                "limit",
                                PostgresSchemaReader.DEFAULT_SLOW_QUERY_LIMIT,
                                1,
                                PostgresSchemaReader.MAX_SLOW_QUERY_LIMIT);
                content.add(
                        Map.of(
                                "type",
                                "text",
                                "text",
                                SimpleJson.toJson(reader.findSlowQueries(limit))));
            } else {
                throw new IllegalArgumentException("Unknown postgres tool: " + toolName);
            }
        }

        return Map.of("content", content);
    }

    private void warnIfUnboundEnvCredentialsPresent() {
        String envUser = firstEnv("PGUSER", "PG_USER");
        String envPassword = firstEnv("PGPASSWORD", "PG_PASSWORD");
        boolean hasAnyEnvAuth =
                (envUser != null && !envUser.isBlank())
                        || (envPassword != null && !envPassword.isEmpty());
        if (hasAnyEnvAuth && warnedUnboundEnvAuth.compareAndSet(false, true)) {
            LOGGER.log(
                    Logger.Level.WARNING,
                    "Ignoring PGUSER/PGPASSWORD environment credentials because --pg is not configured.");
        }
    }

    private static boolean sameTarget(String firstUrl, String secondUrl) {
        URI first = parseJdbcUri(firstUrl);
        URI second = parseJdbcUri(secondUrl);
        return first.getHost().equalsIgnoreCase(second.getHost())
                && effectivePort(first) == effectivePort(second);
    }

    private static URI parseJdbcUri(String jdbcUrl) {
        URI uri = URI.create(jdbcUrl.substring("jdbc:".length()));
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Missing host in PostgreSQL JDBC URL");
        }
        return uri;
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : DEFAULT_POSTGRES_PORT;
    }

    private String firstEnv(String canonical, String legacy) {
        String value = envProvider.apply(canonical);
        return value != null ? value : envProvider.apply(legacy);
    }

    private String withDefaultDatabase(String url) {
        return PostgresUrls.withDefaultDatabase(url, envProvider);
    }
}
