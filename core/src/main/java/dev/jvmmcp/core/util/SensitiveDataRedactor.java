package dev.jvmmcp.core.util;

import java.util.Base64;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Defensive utility that scrubs operational secrets (passwords, auth tokens, JDBC credentials, API
 * keys, and JWTs) from diagnostic reports, thread dumps, and actuator output before transmission
 * over MCP.
 */
public final class SensitiveDataRedactor {

    /*
     * Authorization headers identify credentials even when the token is short. Standalone
     * "Basic" and "Bearer" phrases need stricter checks to avoid redacting ordinary prose.
     */
    private static final Pattern AUTHORIZATION_PATTERN =
            Pattern.compile(
                    "(?i)(\\bauthorization[\"']?[ \\t]*[:=][ \\t]*[\"']?(?:bearer|basic)[ \\t]+)"
                            + "[^\\s,;\"']+");

    private static final Pattern BEARER_PATTERN =
            Pattern.compile(
                    "(?i)\\b(bearer[ \\t]+)([A-Za-z0-9\\-._~+/]{12,}={0,2})"
                            + "(?![A-Za-z0-9\\-._~+/=])");

    private static final Pattern BASIC_PATTERN =
            Pattern.compile("(?i)\\b(basic[ \\t]+)([A-Za-z0-9+/]{8,}={0,2})(?![A-Za-z0-9+/=])");

    /*
     * Matches JSON string-valued properties. The key is captured separately and checked with
     * isSensitiveKeyName(), so prefixed and camelCase secret names use the same policy as assignments
     * and deep-redaction map keys.
     */
    private static final Pattern JSON_SECRET_PATTERN =
            Pattern.compile(
                    "(\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*)"
                            + "(?:\"(?:[^\"\\\\]|\\\\.)*\"|-?[0-9][0-9.eE+-]*(?![A-Za-z0-9_])"
                            + "|true(?![A-Za-z0-9_])|false(?![A-Za-z0-9_]))");

    /*
     * Capture an assignment key, then determine whether it contains a sensitive identifier.
     * This supports prefixed keys and avoids false positives such as "tokenizer" and
     * "passwordless".
     */
    private static final Pattern ASSIGNMENT_PATTERN =
            Pattern.compile(
                    "(?<![A-Za-z0-9_.-])([A-Za-z0-9_.-]+)(\\s*=\\s*)"
                            + "(?:\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*'|[^'\"\\s,;&]+)");

    private static final Pattern JDBC_URL_PATTERN =
            Pattern.compile(
                    "(?i)(jdbc:[a-z:]+://[^\\s/:@]*:)([^\\s/]+)@", Pattern.CASE_INSENSITIVE);

    /*
     * Generic userinfo redaction for any scheme (mongodb, amqp, redis, postgres, https, ...).
     * The password group is greedy, so credentials containing '@' are handled using the last
     * '@' before the host. Runs after JDBC_URL_PATTERN.
     */
    private static final Pattern URI_USERINFO_PATTERN =
            Pattern.compile(
                    "(?i)\\b([a-z][a-z0-9+.\\-]*://[^\\s/:@]*:)([^\\s/]+)@",
                    Pattern.CASE_INSENSITIVE);

    private static final Pattern JWT_PATTERN =
            Pattern.compile("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]*\\b");

    private static final Pattern AWS_ACCESS_KEY_PATTERN =
            Pattern.compile("\\b(?:AKIA|ASIA)[A-Z0-9]{16}\\b");

    private static final Pattern GITHUB_TOKEN_PATTERN =
            Pattern.compile(
                    "(?<![A-Za-z0-9_])(?:gh[pousr]_[A-Za-z0-9_]{36,}|github_pat_[A-Za-z0-9_]{40,})"
                            + "(?![A-Za-z0-9_])");

    private static final Pattern SLACK_TOKEN_PATTERN =
            Pattern.compile(
                    "(?<![A-Za-z0-9_-])xoxb-[0-9]{11,13}-[0-9]{11,13}-[A-Za-z0-9]{24}"
                            + "(?![A-Za-z0-9_-])");

    private static final Pattern PEM_PRIVATE_KEY_PATTERN =
            Pattern.compile(
                    "-----BEGIN (?:RSA |EC |DSA |OPENSSH |ENCRYPTED )?PRIVATE KEY-----"
                            + ".*?(?:-----END (?:RSA |EC |DSA |OPENSSH |ENCRYPTED )?PRIVATE KEY-----|\\z)",
                    Pattern.DOTALL);

    /*
     * Sensitive identifiers must form a complete component delimited by the start/end of the key,
     * ".", "_" or "-". CamelCase names are normalized before matching. Thus "clientSecret" and
     * "secretKey" are sensitive, while "tokenizer" and "passwordless" are not.
     */
    private static final Pattern SENSITIVE_KEY_PATTERN =
            Pattern.compile(
                    "(?:^|[._-])(?:password|passwd|pwd|pin|secret|token|apikey|api[_-]?key|access[_-]?(?:key|token)|client[_-]?secret|private[_-]?key|auth[_-]?token|credential)(?:$|[._-])");

    private SensitiveDataRedactor() {}

    /**
     * Redacts known sensitive patterns from the provided text.
     *
     * @param text input diagnostic text or JSON
     * @return sanitized text with sensitive substrings replaced by '***'
     */
    public static String redact(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }

        String result = text;
        result = PEM_PRIVATE_KEY_PATTERN.matcher(result).replaceAll("***");
        result = AUTHORIZATION_PATTERN.matcher(result).replaceAll("$1***");
        result = redactStandaloneAuth(result, BEARER_PATTERN, false);
        result = redactStandaloneAuth(result, BASIC_PATTERN, true);
        result = redactJsonSecrets(result);
        result = redactAssignments(result);
        result = JDBC_URL_PATTERN.matcher(result).replaceAll("$1***@");
        result = URI_USERINFO_PATTERN.matcher(result).replaceAll("$1***@");
        result = JWT_PATTERN.matcher(result).replaceAll("***");
        result = AWS_ACCESS_KEY_PATTERN.matcher(result).replaceAll("***");
        result = GITHUB_TOKEN_PATTERN.matcher(result).replaceAll("***");
        result = SLACK_TOKEN_PATTERN.matcher(result).replaceAll("***");

        return result;
    }

    private static String redactStandaloneAuth(String text, Pattern pattern, boolean basic) {
        Matcher matcher = pattern.matcher(text);
        StringBuffer redacted = new StringBuffer();

        while (matcher.find()) {
            String candidate = matcher.group(2);
            boolean credential =
                    basic ? isBasicCredential(candidate) : looksLikeBearerToken(candidate);
            String replacement = credential ? matcher.group(1) + "***" : matcher.group();
            matcher.appendReplacement(redacted, Matcher.quoteReplacement(replacement));
        }

        matcher.appendTail(redacted);
        return redacted.toString();
    }

    /*
     * A Basic credential is base64(username:password). Length alone would still mistake
     * "Basic authentication" for a secret because that word is valid base64 text.
     */
    private static boolean isBasicCredential(String value) {
        try {
            for (byte character : Base64.getDecoder().decode(value)) {
                if (character == ':') {
                    return true;
                }
            }
        } catch (IllegalArgumentException ignored) {
            // An undecodable word is not a standalone Basic credential.
        }
        return false;
    }

    private static boolean looksLikeBearerToken(String value) {
        // Avoid ordinary prose while accepting credential-like mixed-case identifiers.
        int uppercase = 0;
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (!Character.isLetter(character)) {
                return true;
            }
            if (Character.isUpperCase(character) && ++uppercase >= 2) {
                return true;
            }
        }
        return false;
    }

    private static String redactJsonSecrets(String text) {
        Matcher matcher = JSON_SECRET_PATTERN.matcher(text);
        StringBuffer redacted = new StringBuffer();

        while (matcher.find()) {
            String replacement = matcher.group();

            if (isSensitiveKeyName(matcher.group(2))) {
                replacement = matcher.group(1) + "\"***\"";
            }

            matcher.appendReplacement(redacted, Matcher.quoteReplacement(replacement));
        }

        matcher.appendTail(redacted);
        return redacted.toString();
    }

    private static String redactAssignments(String text) {
        Matcher matcher = ASSIGNMENT_PATTERN.matcher(text);
        StringBuffer redacted = new StringBuffer();

        while (matcher.find()) {
            String replacement = matcher.group();

            if (isSensitiveKeyName(matcher.group(1))) {
                // Preserve the existing normalized format expected by callers and tests.
                replacement = matcher.group(1) + "=***";
            }

            matcher.appendReplacement(redacted, Matcher.quoteReplacement(replacement));
        }

        matcher.appendTail(redacted);
        return redacted.toString();
    }

    private static boolean isSensitiveKeyName(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }

        /*
         * Pass 1: split uppercase acronym runs from following capitalized words.
         * Example: DBPassword -> DB_Password.
         *
         * Pass 2: split lowercase letters or digits from following uppercase letters.
         * Example: clientSecret -> client_Secret.
         *
         * Lowercase only after splitting so the original case boundaries are retained.
         */
        String normalized =
                key.replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2")
                        .replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                        .toLowerCase(Locale.ROOT);

        return SENSITIVE_KEY_PATTERN.matcher(normalized).find();
    }

    private static final int MAX_REDACTION_DEPTH = 100;

    /**
     * Recursively traverses and sanitizes nested data structures (Maps, Lists, Sets, Strings,
     * Arrays). Set elements that become equal after redaction collapse into one element.
     *
     * @param obj arbitrary object
     * @return deep-sanitized clone of the object
     */
    public static Object redactDeep(Object obj) {
        return redactDeep(obj, 0, new java.util.IdentityHashMap<>());
    }

    private static Object redactDeep(
            Object obj, int depth, java.util.IdentityHashMap<Object, Boolean> activeAncestors) {
        if (obj == null) {
            return null;
        }

        if (obj instanceof String s) {
            return redact(s);
        }

        if (obj instanceof CharSequence sequence) {
            return redact(sequence.toString());
        }

        boolean isComposite =
                obj instanceof java.util.Map<?, ?>
                        || obj instanceof java.util.List<?>
                        || obj instanceof java.util.Set<?>
                        || obj.getClass().isArray();
        if (!isComposite) {
            return obj;
        }

        if (activeAncestors.containsKey(obj)) {
            return "[cyclic]";
        }
        if (depth >= MAX_REDACTION_DEPTH) {
            throw new IllegalArgumentException(
                    "Exceeded maximum redaction depth (" + MAX_REDACTION_DEPTH + ")");
        }

        activeAncestors.put(obj, Boolean.TRUE);
        try {
            if (obj instanceof java.util.Map<?, ?> map) {
                java.util.Map<Object, Object> copy = new java.util.LinkedHashMap<>();

                for (java.util.Map.Entry<?, ?> entry : map.entrySet()) {
                    Object key = entry.getKey();
                    Object safeKey = key instanceof String sk ? redact(sk) : key;
                    Object val = entry.getValue();

                    if (key instanceof String sk && isSensitiveKeyName(sk)) {
                        copy.put(safeKey, "***");
                    } else {
                        copy.put(safeKey, redactDeep(val, depth + 1, activeAncestors));
                    }
                }

                return copy;
            }

            if (obj instanceof java.util.List<?> list) {
                java.util.List<Object> copy = new java.util.ArrayList<>(list.size());

                for (Object item : list) {
                    copy.add(redactDeep(item, depth + 1, activeAncestors));
                }

                return copy;
            }

            if (obj instanceof java.util.Set<?> set) {
                java.util.Set<Object> copy = new java.util.LinkedHashSet<>(set.size());

                for (Object item : set) {
                    copy.add(redactDeep(item, depth + 1, activeAncestors));
                }

                return copy;
            }

            int length = java.lang.reflect.Array.getLength(obj);
            java.util.List<Object> copy = new java.util.ArrayList<>(length);

            for (int i = 0; i < length; i++) {
                copy.add(
                        redactDeep(
                                java.lang.reflect.Array.get(obj, i), depth + 1, activeAncestors));
            }

            return copy;
        } finally {
            activeAncestors.remove(obj);
        }
    }
}
