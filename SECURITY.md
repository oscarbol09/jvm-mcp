# Security Policy

## Supported Versions

Only the latest release and active development branch receive security updates:

| Version | Supported |
| ------- | --------- |
| 1.2.x   | Yes       |
| 1.1.x   | No        |
| 1.0.x   | No        |
| < 1.0   | No        |

---

## Threat Model & Security Boundaries

`jvm-mcp` is designed as a local developer inspection tool with strong defense-in-depth boundaries:

1. **OS User & Process Isolation (Attach API & JMX):**
   By JVM kernel design, the JDK Attach API enforces matching OS user credentials (UID/GID). A standard user cannot attach to or inspect JVM processes owned by other users or root without explicit operating system privilege escalation. In addition, `JvmAttachService` validates that the target PID is a positive numeric identifier, confirms the process is alive in the operating system process table, verifies process user ownership via `ProcessHandle.info().user()` before initiating an attach, and enforces a 5-second attach timeout with asynchronous cleanup on abandonment. Passing `--restrict-pid` together with `--attach <pid>` in `serve` blocks PID-based tools from targeting any other PID and filters `list_jvms` to that single process. Host-to-container attachment across unshared PID/IPC namespaces is rejected by default. `JmxConnectionManager` validates that advertised `connectorAddress` targets use `service:jmx:rmi://` on loopback hosts and applies 10-second timeouts to both JMX connection handshakes and remote MBean operations.

2. **Sensitive Data Redaction in MCP Responses:**
   All diagnostic tool outputs, property dumps, and execution error messages returned through the MCP protocol are automatically sanitized by `SensitiveDataRedactor`:
   - Nested maps, lists, and array structures are recursively traversed and sanitized via `redactDeep`.
   - Authorization headers (`Bearer <token>`, `Basic <credentials>`) are masked.
   - Sensitive key-value pairs (passwords, tokens, API keys, secrets) in JSON responses and configuration dumps are redacted.
   - Embedded JDBC userinfo credentials (`jdbc:...://user:password@host`) are stripped.
   - JSON Web Tokens (`eyJ...`) are replaced with `***`.

3. **Spring Boot Actuator HTTP Protection & SSRF Mitigation:**
   When querying Actuator endpoints:
   - Target URLs are strictly restricted to `http` and `https` schemes targeting `localhost` or literal loopback IP addresses (preventing DNS rebinding). Arbitrary URI schemes (`file:`, `ftp:`, `gopher:`) and external hostnames are rejected.
   - Userinfo, query parameters, and fragments are rejected in base URLs to prevent URI confusion.
   - HTTP redirect following is strictly disabled (`HttpClient.Redirect.NEVER`) to prevent redirect bypass attacks to internal networks or cloud metadata services (`169.254.169.254`).
   - Endpoint paths reject directory traversal attempts (`..` or `\`), and batch metric lookups are capped at 50 metrics per request.
   - In MCP `serve` mode, `ACTUATOR_*` environment credentials are only sent when `--actuator` is explicitly configured and are rejected on cross-origin tool `url` arguments. In CLI discovery (`ActuatorProbe.probe`), fallback ports (`8080`, `8081`, `9090`) never receive `Authorization` headers, and VM-advertised ports authenticate only after an explicit `401`/`403` challenge.
   - Response bodies are capped at 30 MB to prevent memory exhaustion from Billion Laughs or HTTP payload tarpits.
   - Plaintext HTTP credential warnings are emitted when Basic or Bearer authentication is provided over non-TLS endpoints.

4. **PostgreSQL JDBC Security & Schema Sanitization:**
   When executing database introspection tools (`inspect_pg_schema`, `find_missing_indexes`, `find_slow_queries`), connection strings and identifiers are strictly validated:
   - Must strictly begin with `jdbc:postgresql://`.
   - Host must be a literal loopback host (`localhost`, `127.0.0.1`, `::1`, `0:0:0:0:0:0:0:1`) resolving only to loopback addresses. Multi-host syntax, embedded userinfo and a `#` fragment (pgjdbc reads parameters after it) are rejected.
   - Connection parameters are enforced by `PostgresJdbcUrlValidator` using an explicit allowlist of safe read-only `pgjdbc` options (`applicationName`, `connectTimeout`, `currentSchema`, `loginTimeout`, `readOnlyMode`, `socketTimeout`, `ssl`, `sslmode` restricted to `prefer`/`require`/`verify-ca`/`verify-full`, `targetServerType`), while explicitly flagging high-risk properties (such as `socketFactory`, `sslrootcert`, `sslkey`, `sslpassword`, `options`, `host`/`PGHOST`, `port`/`PGPORT`, `dbname`/`PGDBNAME`, `xmlFactoryFactory`, `jaasLogin`, `kerberosServerName`, `useSpnego`).
   - HikariCP pools set `setReadOnly(true)` together with `readOnlyMode=always` so PostgreSQL sessions enforce read-only execution even under `autoCommit=true`.
   - In MCP `serve` mode, `PGUSER`/`PG_USER`/`PGPASSWORD`/`PG_PASSWORD` environment credentials are only used when `--pg` is explicitly configured and are rejected on cross-target tool `url` arguments (`host:port` mismatch).
   - Target schema names are strictly validated against standard SQL identifier rules (`^[a-zA-Z_][a-zA-Z0-9_]*$`, max 63 characters) to eliminate SQL injection vectors.
   - SQL queries in slow query reports are sanitized to redact sensitive literals.
   - All statement executions enforce a strict 10-second JDBC query timeout (`setQueryTimeout(10)`).

5. **Resource Bounding & Execution Timeouts:**
   - Transport level: `BoundedLineReader` streams incoming stdio requests in fixed 8KB chunks, strictly counting UTF-8 bytes up to a hard ceiling of 4MB. Oversized lines are discarded and drained without accumulating in memory, completely preventing OOM attacks before line completion.
   - Diagnostic tools execute on virtual threads with an enforced 15-second timeout and bounded concurrency (8 slots), preventing hung sockets or blocking calls from freezing the MCP transport. `ToolRegistry` retains concurrency slots while cancelled workers finish and recovers orphaned permits after a 15-second grace period if a native call ignores interruption; `ToolRegistry` implements `AutoCloseable` for clean executor termination.
   - `HeapHistogramReader` defaults to 50 entries and caps the class list at 1,000. It parses class rows in the first 100,000 lines (including headers), then looks only for the JVM's `Total` line up to a hard limit of 1,000,000 lines overall. If the reader passes 100,000 lines without finding a valid total by the end of the scan, it reports truncation.
   - CLI and tool arguments are bounded against integer overflow and negative values via `ToolArgs`.

6. **Algorithmic Complexity & ReDoS Defense:**
   - Wildcard matching in `GlobMatcher` collapses consecutive wildcards and bounds pattern length to 256 characters to avoid quadratic regex backtracking (ReDoS).
   - The embedded `SimpleJson` parser limits serialization recursion depth (`MAX_SERIALIZATION_DEPTH = 100`) to prevent thread stack overflow (`StackOverflowError`).

---

## Reporting a Vulnerability

We take security seriously. If you discover a security vulnerability in `jvm-mcp`, please follow responsible disclosure:

1. **Do not open a public GitHub issue.**
2. Report the vulnerability privately via **GitHub Private Vulnerability Reporting** on this repository:
   - Navigate to **Security** -> **Advisories** -> **Report a vulnerability**.
   - Alternatively, email the maintainer directly at `oscarbolanos09@gmail.com` with the subject `[SECURITY] JVM-MCP Vulnerability Report`.
3. Include:
   - Steps to reproduce the issue.
   - Proof-of-concept code or minimal reproduction environment.
   - Affected operating system and JVM version.

### Response Timeline
- **Initial Response:** Within 48 hours.
- **Triage & Status Update:** Within 5 business days.
- **Fix & Public Advisory:** Coordinated release within 14 days of confirmed reproduction.
