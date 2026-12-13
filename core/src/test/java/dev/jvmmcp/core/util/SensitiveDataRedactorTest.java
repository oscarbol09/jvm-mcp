package dev.jvmmcp.core.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SensitiveDataRedactorTest {

    @Test
    @DisplayName("Returns null or empty unchanged")
    void testNullOrEmpty() {
        assertThat(SensitiveDataRedactor.redact(null)).isNull();
        assertThat(SensitiveDataRedactor.redact("")).isEmpty();
        assertThat(SensitiveDataRedactor.redact("   ")).isEqualTo("   ");
    }

    @Test
    @DisplayName("Redacts Bearer and Basic authentication headers")
    void testAuthHeaders() {
        String input = "Authorization: Bearer my-super-secret-token-12345";
        assertThat(SensitiveDataRedactor.redact(input)).isEqualTo("Authorization: Bearer ***");

        String basic = "Authorization: Basic dXNlcjpwYXNzd29yZA==";
        assertThat(SensitiveDataRedactor.redact(basic)).isEqualTo("Authorization: Basic ***");
    }

    @Test
    @DisplayName("Preserves authentication prose instead of treating words as credentials")
    void testAuthProseIsNotRedacted() {
        String prose = "Basic authentication failed; basic information bearer token expired";
        assertThat(SensitiveDataRedactor.redact(prose)).isEqualTo(prose);

        String longerWords = "Basic authenticationRequired and Bearer authorizationFailure";
        assertThat(SensitiveDataRedactor.redact(longerWords)).isEqualTo(longerWords);
    }

    @Test
    @DisplayName("Redacts short credentials when explicitly in authorization headers")
    void testShortAuthorizationCredentials() {
        String input = "Authorization: Bearer abc\nAUTHORIZATION = Basic YTpi";
        assertThat(SensitiveDataRedactor.redact(input))
                .isEqualTo("Authorization: Bearer ***\nAUTHORIZATION = Basic ***");
    }

    @Test
    @DisplayName("Recognizes standalone Basic credentials and token-shaped Bearer values")
    void testStandaloneAuthCredentials() {
        String input = "Basic dXNlcjpwYXNz, Bearer eyJhbGciOiJIUzI1NiJ9.e30.signature123";
        assertThat(SensitiveDataRedactor.redact(input)).isEqualTo("Basic ***, Bearer ***");
        assertThat(SensitiveDataRedactor.redact("Bearer secretTokenXYZ")).isEqualTo("Bearer ***");
    }

    @Test
    @DisplayName("Does not redact arbitrary base64 text without a Basic username separator")
    void testNonCredentialBase64() {
        String input = "Basic YWJjZGVmZ2hp is not a username and password";
        assertThat(SensitiveDataRedactor.redact(input)).isEqualTo(input);
    }

    @Test
    @DisplayName("Keeps a missing header credential from consuming the next line")
    void testIncompleteAuthorizationHeader() {
        String input = "Authorization: Bearer\nBasic authentication failed";
        assertThat(SensitiveDataRedactor.redact(input)).isEqualTo(input);
    }

    @Test
    @DisplayName("Redacts JSON key-value secrets")
    void testJsonSecrets() {
        String json =
                "{\"username\": \"admin\", \"password\": \"SuperSecret123!\", \"apiKey\": \"ak_live_abcdef123456\"}";

        String redacted = SensitiveDataRedactor.redact(json);

        assertThat(redacted)
                .contains("\"password\": \"***\"")
                .contains("\"apiKey\": \"***\"")
                .contains("\"username\": \"admin\"");
    }

    @ParameterizedTest
    @CsvSource({
        "DB_PASSWORD, hunter2",
        "GITHUB_TOKEN, ghp_abc",
        "AWS_SECRET_ACCESS_KEY, abcd",
        "spring.datasource.password, db-pass",
        "clientSecret, y2",
        "secretKey, z3",
        "db_password, x1",
        "DBPassword, hunter2",
        "AWSSecretKey, aws-secret"
    })
    @DisplayName("Redacts prefixed, environment-style, and camelCase assignments")
    void testPrefixedAssignmentSecrets(String key, String secret) {
        String input = key + "=" + secret;

        assertThat(SensitiveDataRedactor.redact(input))
                .isEqualTo(key + "=***")
                .doesNotContain(secret);
    }

    @ParameterizedTest
    @CsvSource({
        "db_password, x1",
        "clientSecret, y2",
        "secretKey, z3",
        "spring.datasource.password, db-pass",
        "GITHUB_TOKEN, ghp_abc",
        "AWS_SECRET_ACCESS_KEY, abcd",
        "DBPassword, hunter2",
        "AWSSecretKey, aws-secret"
    })
    @DisplayName("Redacts prefixed, camelCase, and acronym-style JSON secret keys")
    void testJsonSecretsWithPrefixedKeys(String key, String secret) {
        String json = "{\"" + key + "\":\"" + secret + "\"}";

        assertThat(SensitiveDataRedactor.redact(json))
                .isEqualTo("{\"" + key + "\":\"***\"}")
                .doesNotContain(secret);
    }

    @Test
    @DisplayName("Does not redact ordinary words containing sensitive-looking prefixes")
    void testNonSensitiveKeyNames() {
        String assignments = "tokenizer=simple passwordless=true";

        assertThat(SensitiveDataRedactor.redact(assignments)).isEqualTo(assignments);

        String json = "{\"tokenizer\":\"simple\",\"passwordless\":\"true\"}";

        assertThat(SensitiveDataRedactor.redact(json)).isEqualTo(json);
    }

    @Test
    @DisplayName("Redacts assignment-based secrets")
    void testAssignmentSecrets() {
        String text = "Connecting with password=mySecretPass and token=xyz789";
        String redacted = SensitiveDataRedactor.redact(text);

        assertThat(redacted)
                .contains("password=***")
                .contains("token=***")
                .doesNotContain("mySecretPass")
                .doesNotContain("xyz789");
    }

    @Test
    @DisplayName("Redacts entire quoted assignment values containing spaces and separators")
    void testQuotedAssignmentSecrets() {
        String input =
                "password=\"Super Secret 2026!\" clientSecret='a phrase, with; punctuation'"
                        + " apiKey = \"a \\\"quoted\\\" secret\"";

        assertThat(SensitiveDataRedactor.redact(input))
                .isEqualTo("password=*** clientSecret=*** apiKey=***")
                .doesNotContain("Secret 2026", "phrase, with", "quoted");
    }

    @Test
    @DisplayName("Preserves benign quoted assignments containing spaces")
    void testNonSensitiveQuotedAssignments() {
        String input = "message=\"a harmless sentence\" tokenizer='some, ordinary; text'";

        assertThat(SensitiveDataRedactor.redact(input)).isEqualTo(input);
    }

    @Test
    @DisplayName("Redacts JDBC connection password in URLs")
    void testJdbcUrlPassword() {
        String url = "Connecting to jdbc:postgresql://postgres:secretDbPass123@localhost:5432/mydb";

        assertThat(SensitiveDataRedactor.redact(url))
                .contains("jdbc:postgresql://postgres:***@localhost:5432/mydb")
                .doesNotContain("secretDbPass123");
    }

    @Test
    @DisplayName("Redacts credentials in non-JDBC URI schemes")
    void testNonJdbcUriCredentials() {
        String mongo = "Mongo" + "PW123";
        String amq = "Amq" + "PW456";
        String redis = "Redis" + "PW789";
        String pg = "Pg" + "PW000";
        String https = "Https" + "PW111";

        String input =
                "uri is mongodb://admin:"
                        + mongo
                        + "@host:27017/db and "
                        + "amqp://amquser:"
                        + amq
                        + "@rabbit and "
                        + "redis://redisuser:"
                        + redis
                        + "@cache:6379 and "
                        + "postgres://pguser:"
                        + pg
                        + "@dbhost:5432/db and "
                        + "https://httpsuser:"
                        + https
                        + "@secure.example.com/x";

        assertThat(input)
                .contains(mongo)
                .contains(amq)
                .contains(redis)
                .contains(pg)
                .contains(https);

        String out = SensitiveDataRedactor.redact(input);

        assertThat(out)
                .doesNotContain(mongo)
                .doesNotContain(amq)
                .doesNotContain(redis)
                .doesNotContain(pg)
                .doesNotContain(https);

        assertThat(out)
                .contains("mongodb://admin:***@host:27017/db")
                .contains("amqp://amquser:***@rabbit")
                .contains("redis://redisuser:***@cache:6379")
                .contains("postgres://pguser:***@dbhost:5432/db")
                .contains("https://httpsuser:***@secure.example.com/x");
    }

    @Test
    @DisplayName("Redacts the whole password when it contains an @")
    void testPasswordContainingAt() {
        String pa = "pa" + "@ssword";
        String to = "to" + "@ken";

        String input =
                "conn jdbc:postgresql://u:"
                        + pa
                        + "@host:5432/db and "
                        + "mongodb://m:"
                        + to
                        + "@host/db and https://host/path?x=1";

        assertThat(input).contains(pa).contains(to);

        String out = SensitiveDataRedactor.redact(input);

        assertThat(out).doesNotContain(pa).doesNotContain(to);
        assertThat(out)
                .contains("jdbc:postgresql://u:***@host:5432/db")
                .contains("mongodb://m:***@host/db")
                .contains("https://host/path?x=1");
    }

    @Test
    @DisplayName("Redacts standalone JWT tokens")
    void testJwtRedaction() {
        String part1 = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9";
        String part2 = "eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4ifQ";
        String part3 = "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";

        String jwt = String.join(".", part1, part2, part3);
        String log = "Active session token: " + jwt + " for user";

        assertThat(SensitiveDataRedactor.redact(log))
                .contains("Active session token: *** for user")
                .doesNotContain(part3);
    }

    @Test
    @DisplayName("Recursively redacts secrets in nested maps and lists")
    @SuppressWarnings("unchecked")
    void testRedactDeepWithNestedStructures() {
        Map<String, Object> innerMap = new LinkedHashMap<>();
        innerMap.put("dbUrl", "jdbc:postgresql://appuser:superSecretPass@localhost:5432/appdb");
        innerMap.put("normalKey", "harmlessValue");

        java.util.List<Object> list = new java.util.ArrayList<>();
        list.add("Authorization: Bearer secret-bearer-999");
        list.add(innerMap);
        list.add(12345);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("items", list);
        root.put("header", "Authorization: Basic dXNlcjpwYXNz");

        Object deepSanitized = SensitiveDataRedactor.redactDeep(root);

        assertThat(deepSanitized).isInstanceOf(Map.class);

        Map<String, Object> sanitizedMap = (Map<String, Object>) deepSanitized;

        assertThat(sanitizedMap.get("header")).isEqualTo("Authorization: Basic ***");

        java.util.List<Object> sanitizedList = (java.util.List<Object>) sanitizedMap.get("items");

        assertThat(sanitizedList.get(0)).isEqualTo("Authorization: Bearer ***");
        assertThat(sanitizedList.get(2)).isEqualTo(12345);

        Map<String, Object> sanitizedInner = (Map<String, Object>) sanitizedList.get(1);

        assertThat(sanitizedInner.get("dbUrl"))
                .isEqualTo("jdbc:postgresql://appuser:***@localhost:5432/appdb");
        assertThat(sanitizedInner.get("normalKey")).isEqualTo("harmlessValue");
    }

    @Test
    @DisplayName("Recursively redacts immutable sets without changing their input")
    void testRedactDeepWithNestedSet() {
        Set<Object> input =
                Set.of(
                        "password=secretOne",
                        "harmless",
                        Map.of("password", "secretTwo", "name", "db"));
        Map<?, ?> result =
                (Map<?, ?>) SensitiveDataRedactor.redactDeep(Map.of("items", List.of(input)));
        Object sanitized = ((List<?>) result.get("items")).get(0);

        assertThat(sanitized).isInstanceOf(Set.class).isNotSameAs(input);
        assertThat(sanitized)
                .isEqualTo(
                        Set.of(
                                "password=***",
                                "harmless",
                                Map.of("password", "***", "name", "db")));
        assertThat(input)
                .containsExactlyInAnyOrder(
                        "password=secretOne",
                        "harmless",
                        Map.of("password", "secretTwo", "name", "db"));
    }

    @Test
    @DisplayName("Preserves set encounter order and collapses redacted collisions")
    void testRedactDeepWithSetCollisions() {
        Set<String> input =
                new LinkedHashSet<>(List.of("first", "password=one", "password=two", "last"));

        Object sanitized = SensitiveDataRedactor.redactDeep(input);

        assertThat(sanitized).isInstanceOf(Set.class);
        assertThat(new java.util.ArrayList<>((Set<?>) sanitized))
                .isEqualTo(List.of("first", "password=***", "last"));
    }

    @Test
    @DisplayName("Redacts acronym-style camelCase secret keys in deep maps")
    @SuppressWarnings("unchecked")
    void testDeepRedactionWithAcronymStyleKeys() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("DBPassword", "hunter2");
        input.put("AWSSecretKey", "aws-secret");
        input.put("tokenizer", "simple");
        input.put("passwordless", "true");

        Map<String, Object> redacted =
                (Map<String, Object>) SensitiveDataRedactor.redactDeep(input);

        assertThat(redacted)
                .containsEntry("DBPassword", "***")
                .containsEntry("AWSSecretKey", "***")
                .containsEntry("tokenizer", "simple")
                .containsEntry("passwordless", "true");
    }

    @Test
    @DisplayName("Redacts numeric and array secrets regardless of their value type")
    @SuppressWarnings("unchecked")
    void testDeepRedactionWithNonStringSecrets() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("pin", 123456);
        input.put("authToken", 987654321L);
        input.put("dbPassword", new char[] {'p', 'a', 's', 's'});
        input.put("clientSecret", new byte[] {1, 2, 3});
        input.put("ordinaryCount", 123);

        Map<String, Object> result = (Map<String, Object>) SensitiveDataRedactor.redactDeep(input);
        assertThat(result)
                .containsEntry("pin", "***")
                .containsEntry("authToken", "***")
                .containsEntry("dbPassword", "***")
                .containsEntry("clientSecret", "***")
                .containsEntry("ordinaryCount", 123);
        assertThat(SensitiveDataRedactor.redactDeep(new StringBuilder("password=hunter2")))
                .isEqualTo("password=***");
    }

    @Test
    @DisplayName("Redacts standalone AWS, GitHub and Slack credentials")
    void testCloudTokensInDiagnosticText() {
        String aws = "AKIA" + "AB12".repeat(4);
        String github = "ghp_" + "Ab12".repeat(9);
        String slack = "xoxb-123456789012-987654321098-" + "Ab12".repeat(6);

        assertThat(
                        SensitiveDataRedactor.redact(
                                "AWS " + aws + " GitHub " + github + " Slack " + slack))
                .isEqualTo("AWS *** GitHub *** Slack ***");
        assertThat(SensitiveDataRedactor.redact("AKIA123 ghp_short xoxb-123"))
                .isEqualTo("AKIA123 ghp_short xoxb-123");
    }

    @Test
    @DisplayName("Redacts complete and truncated PEM private key blocks")
    void testPemPrivateKeys() {
        String block =
                "-----BEGIN OPENSSH PRIVATE KEY-----\nsynthetic-key-bytes\n"
                        + "-----END OPENSSH PRIVATE KEY-----";
        assertThat(SensitiveDataRedactor.redact("start\n" + block + "\nend"))
                .isEqualTo("start\n***\nend");
        assertThat(SensitiveDataRedactor.redact("-----BEGIN RSA PRIVATE KEY-----\nsecret-data"))
                .isEqualTo("***");
        assertThat(SensitiveDataRedactor.redact("-----BEGIN CERTIFICATE-----\npublic"))
                .isEqualTo("-----BEGIN CERTIFICATE-----\npublic");
    }

    @Test
    @DisplayName("redactDeep terminates safely on cyclic graphs and excessive nesting depth")
    @SuppressWarnings("unchecked")
    void testDeepRedactionHandlesCyclesAndExcessiveDepth() {
        Map<String, Object> cyclic = new LinkedHashMap<>();
        cyclic.put("token", "secret123");
        cyclic.put("self", cyclic);

        Map<String, Object> redactedCyclic =
                (Map<String, Object>) SensitiveDataRedactor.redactDeep(cyclic);
        assertThat(redactedCyclic.get("token")).isEqualTo("***");
        assertThat(redactedCyclic.get("self")).isEqualTo("[cyclic]");

        // Shared non-cyclic DAG references must still be traversed normally.
        Map<String, Object> shared = Map.of("password", "hunter2");
        List<Object> dag = List.of(shared, shared);
        List<Object> redactedDag = (List<Object>) SensitiveDataRedactor.redactDeep(dag);
        assertThat(redactedDag)
                .containsExactly(Map.of("password", "***"), Map.of("password", "***"));

        Object deep = "ok";
        for (int i = 0; i < 150; i++) {
            deep = List.of(deep);
        }
        Object deepInput = deep;
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> SensitiveDataRedactor.redactDeep(deepInput))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("depth");
    }

    @Test
    @DisplayName("Redacts Authorization values written as JSON properties, any token case")
    void testJsonAuthorizationHeaders() {
        assertThat(SensitiveDataRedactor.redact("{\"Authorization\": \"Bearer supersecrettoken\"}"))
                .isEqualTo("{\"Authorization\": \"Bearer ***\"}");
        assertThat(SensitiveDataRedactor.redact("{\"authorization\":\"Basic YTpi\"}"))
                .isEqualTo("{\"authorization\":\"Basic ***\"}");
    }

    @Test
    @DisplayName("Redacts numeric and boolean JSON values of sensitive keys only")
    void testNumericJsonSecrets() {
        assertThat(SensitiveDataRedactor.redact("{\"pin\": 123456, \"authToken\": 987654321}"))
                .isEqualTo("{\"pin\": \"***\", \"authToken\": \"***\"}");
        assertThat(SensitiveDataRedactor.redact("{\"password\": true}"))
                .isEqualTo("{\"password\": \"***\"}");
        String ordinary = "{\"count\": 42, \"ratio\": 0.5e-3, \"enabled\": true, \"tokenizer\": 7}";
        assertThat(SensitiveDataRedactor.redact(ordinary)).isEqualTo(ordinary);
    }

    @Test
    @DisplayName("JDBC URL redaction stops at the URL: an unrelated '@' later in the text is kept")
    void testJdbcUrlRedactionStaysInsideTheUrl() {
        String plain = "jdbc:postgresql://localhost:5432/db user=alice contact=ops@example.com";
        assertThat(SensitiveDataRedactor.redact(plain)).isEqualTo(plain);
        assertThat(
                        SensitiveDataRedactor.redact(
                                "jdbc:postgresql://admin:p@ss123@localhost:5432/db"))
                .isEqualTo("jdbc:postgresql://admin:***@localhost:5432/db");
        assertThat(
                        SensitiveDataRedactor.redact(
                                "jdbc:mysql://root:hunter2@db:3306/app ping ops@example.com"))
                .isEqualTo("jdbc:mysql://root:***@db:3306/app ping ops@example.com");
    }

    @Test
    @DisplayName("Redacts a long lowercase standalone Bearer token")
    void testStandaloneLowercaseBearerToken() {
        assertThat(SensitiveDataRedactor.redact("token was Bearer supersecrettoken!"))
                .isEqualTo("token was Bearer ***!");
    }

    @Test
    @DisplayName("Redacts JSON authorization values without a scheme")
    void testJsonAuthorizationWithoutScheme() {
        assertThat(SensitiveDataRedactor.redact("{\"authorization\": \"supersecrettoken\"}"))
                .isEqualTo("{\"authorization\": \"***\"}");
    }

    @Test
    @DisplayName("Redacts colon-style secret assignments")
    void testColonAssignmentSecrets() {
        String redacted = SensitiveDataRedactor.redact("password: hunter2pass");
        assertThat(redacted).contains("password: ***").doesNotContain("hunter2pass");

        String ordinary = "note: a harmless sentence";
        assertThat(SensitiveDataRedactor.redact(ordinary)).isEqualTo(ordinary);
    }

    record Credentials(String user, String password, java.util.List<String> tokenValues) {}

    @Test
    @DisplayName("Redacts secrets inside records, Optionals and other Iterables deeply")
    void testDeepRedactionRecordsOptionalAndIterables() {
        Object redacted =
                SensitiveDataRedactor.redactDeep(
                        new Credentials(
                                "alice",
                                "hunter2pass",
                                java.util.List.of("tok123456789", "visible")));
        assertThat(redacted).isInstanceOf(Credentials.class);
        Credentials creds = (Credentials) redacted;
        assertThat(creds.user()).isEqualTo("alice");
        assertThat(creds.password()).isEqualTo("***");
        assertThat(creds.tokenValues()).containsExactly("***", "***");

        Object optional =
                SensitiveDataRedactor.redactDeep(java.util.Optional.of("password=hunter2pass"));
        assertThat(optional).isEqualTo(java.util.Optional.of("password=***"));

        Object deque =
                SensitiveDataRedactor.redactDeep(
                        new java.util.ArrayDeque<>(java.util.List.of("token=abc123456")));
        assertThat(deque).isInstanceOf(java.lang.Iterable.class);
        assertThat(deque.toString()).contains("token=***");
    }

    record OptionalCredentials(String user, java.util.Optional<String> password) {}

    record SetCredentials(String user, java.util.Set<String> tokenValues) {}

    @Test
    @DisplayName("Redacts sensitive Optional and Set record components")
    void testDeepRedactionSensitiveOptionalAndSetComponents() {
        Object redactedOptional =
                SensitiveDataRedactor.redactDeep(
                        new OptionalCredentials("alice", java.util.Optional.of("hunter2pass")));
        assertThat(redactedOptional).isInstanceOf(OptionalCredentials.class);
        assertThat(((OptionalCredentials) redactedOptional).password())
                .isEqualTo(java.util.Optional.of("***"));

        Object redactedOptionalEmpty =
                SensitiveDataRedactor.redactDeep(
                        new OptionalCredentials("alice", java.util.Optional.empty()));
        assertThat(((OptionalCredentials) redactedOptionalEmpty).password())
                .isEqualTo(java.util.Optional.empty());

        Object redactedSet =
                SensitiveDataRedactor.redactDeep(
                        new SetCredentials(
                                "alice",
                                new java.util.LinkedHashSet<>(java.util.List.of("tok1", "tok2"))));
        assertThat(redactedSet).isInstanceOf(SetCredentials.class);
        assertThat(((SetCredentials) redactedSet).tokenValues()).containsExactly("***");
    }
}
