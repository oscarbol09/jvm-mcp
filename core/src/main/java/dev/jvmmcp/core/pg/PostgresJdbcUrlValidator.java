package dev.jvmmcp.core.pg;

import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Validates PostgreSQL JDBC URLs against SSRF vectors and restricts driver connection parameters to
 * an explicit allowlist of safe read-only introspection options.
 */
public final class PostgresJdbcUrlValidator {

    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static final Set<String> ALLOWED_PARAMETERS =
            Set.of(
                    "applicationname",
                    "connecttimeout",
                    "currentschema",
                    "logintimeout",
                    "readonlymode",
                    "sockettimeout",
                    "ssl",
                    "sslmode",
                    "targetservertype");

    private static final Set<String> ALLOWED_SSL_MODES =
            Set.of("prefer", "require", "verify-ca", "verify-full");

    // pgjdbc connection properties that load arbitrary classes, read local files, or override the
    // connection (its host, port or database, or a local service file). Matched against the
    // lower-cased parameter key.
    private static final Set<String> DANGEROUS_PARAMETERS =
            Set.of(
                    "allowencodingchanges",
                    "authenticationpluginclassname",
                    "classloaderstrategy",
                    "dbname",
                    "gsslib",
                    "host",
                    "jaasapplicationname",
                    "jaaslogin",
                    "kerberosservername",
                    "loggerfile",
                    "loggerlevel",
                    "options",
                    "pgdbname",
                    "pghost",
                    "pgport",
                    "port",
                    "service",
                    "socketfactory",
                    "socketfactoryarg",
                    "sslcert",
                    "sslfactory",
                    "sslfactoryarg",
                    "sslhostnameverifier",
                    "sslkey",
                    "sslpassword",
                    "sslpasswordcallback",
                    "sslrootcert",
                    "sspiserviceclass",
                    "usespnego",
                    "xmlfactoryfactory");

    private PostgresJdbcUrlValidator() {}

    public static void validate(String jdbcUrl) {
        validate(jdbcUrl, InetAddress::getAllByName);
    }

    static void validate(String jdbcUrl, HostResolver resolver) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:postgresql://")) {
            throw new IllegalArgumentException(
                    "Invalid PostgreSQL JDBC URL: must start with jdbc:postgresql://");
        }

        // Multi-host SSRF is enforced on the parsed authority below (rawAuthority check).
        // A naive comma check on the whole URL string is intentionally NOT done here because
        // commas are legal inside query parameter values (e.g. ?currentSchema=tenant,public)
        // and would otherwise reject valid single-host URLs.
        String uriStr = jdbcUrl.substring(5); // strip "jdbc:"
        URI uri;
        try {
            uri = URI.create(uriStr);
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "Malformed PostgreSQL JDBC URL: " + e.getMessage(), e);
        }

        // pgjdbc does not treat '#' as a fragment delimiter, so anything after it is still read
        // as connection parameters while URI.getRawQuery() ignores it.
        if (uri.getRawFragment() != null) {
            throw new IllegalArgumentException(
                    "Security Protection: JDBC URL fragments ('#') are prohibited");
        }

        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Embedded userinfo in JDBC URL is prohibited");
        }

        String rawAuthority = uri.getRawAuthority();
        if (rawAuthority != null && rawAuthority.contains(",")) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Multi-host JDBC URLs are prohibited");
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("SSRF Protection: Missing host in JDBC URL");
        }
        String cleanHost =
                host.startsWith("[") && host.endsWith("]")
                        ? host.substring(1, host.length() - 1)
                        : host;
        boolean isLiteralLoopback =
                cleanHost.equalsIgnoreCase("localhost")
                        || cleanHost.equals("127.0.0.1")
                        || cleanHost.equals("::1")
                        || cleanHost.equals("0:0:0:0:0:0:0:1");

        if (!isLiteralLoopback) {
            throw new IllegalArgumentException(
                    "SSRF Protection: JDBC URL host must target localhost or loopback (got: "
                            + host
                            + ")");
        }

        try {
            InetAddress[] addresses = resolver.resolve(cleanHost);
            if (addresses == null || addresses.length == 0) {
                throw new IllegalArgumentException(
                        "SSRF Protection: Host resolved to no addresses: " + host);
            }
            for (InetAddress addr : addresses) {
                if (!addr.isLoopbackAddress()) {
                    throw new IllegalArgumentException(
                            "SSRF Protection: Resolved address "
                                    + addr.getHostAddress()
                                    + " for host '"
                                    + host
                                    + "' is not a loopback address");
                }
            }
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(
                    "SSRF Protection: Unable to resolve host '" + host + "': " + e.getMessage(), e);
        }

        validateQueryParameters(uri.getRawQuery());
    }

    private static void validateQueryParameters(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return;
        }
        List<QueryParameter> parameters = parseParameters(rawQuery);

        // First pass rejects explicit high-risk driver properties and sslmode=disable so callers
        // receive specific diagnostics even when paired with unlisted parameters like password=.
        for (QueryParameter param : parameters) {
            if (DANGEROUS_PARAMETERS.contains(param.name())
                    || ("sslmode".equals(param.name()) && "disable".equals(param.value()))) {
                throw new IllegalArgumentException(
                        "Security Protection: Dangerous JDBC connection parameter detected: "
                                + param.name());
            }
        }

        for (QueryParameter param : parameters) {
            if (!ALLOWED_PARAMETERS.contains(param.name())) {
                throw new IllegalArgumentException(
                        "Security Protection: Unsupported JDBC connection parameter: "
                                + param.name());
            }
            if ("sslmode".equals(param.name()) && !ALLOWED_SSL_MODES.contains(param.value())) {
                throw new IllegalArgumentException(
                        "Security Protection: Unsupported sslmode value; allowed modes: prefer, require, verify-ca, verify-full");
            }
            // pgjdbc parses URL query parameters before Hikari's dataSourceProperties, so
            // ?readOnlyMode=ignore|transaction would override the "always" we set in code and
            // leave the introspection session writable. Only "always" keeps it read-only.
            if ("readonlymode".equals(param.name()) && !"always".equals(param.value())) {
                throw new IllegalArgumentException(
                        "Security Protection: readOnlyMode must be 'always'; '"
                                + param.value()
                                + "' would allow writes on the introspection connection");
            }
            if ("currentschema".equals(param.name())) {
                validateCurrentSchema(param.value());
            }
        }
    }

    /**
     * Rejects a {@code currentSchema} value that would hijack {@code search_path}. A value such as
     * {@code untrusted,pg_catalog} pushes an attacker-controlled schema ahead of {@code
     * pg_catalog}, letting a shadow function resolve before the built-in it impersonates. Only
     * well-formed schema identifiers are allowed, and {@code pg_catalog} may not be listed
     * explicitly.
     */
    private static void validateCurrentSchema(String value) {
        if (value.isBlank()) {
            throw new IllegalArgumentException(
                    "Security Protection: currentSchema must not be empty");
        }
        for (String rawSchema : value.split(",", -1)) {
            String schema = rawSchema.trim();
            if (schema.isEmpty()) {
                throw new IllegalArgumentException(
                        "Security Protection: currentSchema must not contain empty entries");
            }
            if (schema.equals("pg_catalog")) {
                throw new IllegalArgumentException(
                        "Security Protection: currentSchema must not reorder pg_catalog in the search_path");
            }
            // Value is already lower-cased; a valid unquoted PostgreSQL identifier is a letter or
            // underscore followed by letters, digits, underscores or dollar signs (max 63 bytes).
            if (schema.length() > 63 || !schema.matches("[a-z_][a-z0-9_$]*")) {
                throw new IllegalArgumentException(
                        "Security Protection: Invalid currentSchema identifier: " + schema);
            }
        }
    }

    private static List<QueryParameter> parseParameters(String rawQuery) {
        List<QueryParameter> parameters = new ArrayList<>();
        for (String pair : rawQuery.split("&", -1)) {
            if (pair.isEmpty()) {
                continue;
            }
            int separator = pair.indexOf('=');
            String rawName = separator < 0 ? pair : pair.substring(0, separator);
            String rawValue = separator < 0 ? "" : pair.substring(separator + 1);
            // Locale.ROOT: with a Turkish default locale "FILE".toLowerCase() yields a dotless
            // i, which would slip "LOGGERFILE" past validation.
            String name = decodeParameter(rawName).toLowerCase(Locale.ROOT).trim();
            String value = decodeParameter(rawValue).toLowerCase(Locale.ROOT).trim();
            parameters.add(new QueryParameter(name, value));
        }
        return parameters;
    }

    private static String decodeParameter(String value) {
        // The URI was already parsed, so every percent escape here is well-formed.
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private record QueryParameter(String name, String value) {}
}
