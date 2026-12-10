# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- **Windows installer regression suite in CI** (#342, #402): Added `tests/install_windows_test.ps1` covering installer help output, unsupported architecture rejection, path normalization, and uninstall cleanup, executed in `.github/workflows/ci.yml` on `windows-latest`.
- **Rosetta 2 translation check in `DoctorCommand`** (#380, #403): Added macOS `x86_64` `sysctl.proc_translated` detection in `DoctorCommand` with regression tests in `DoctorCommandTest` to warn users running an Intel JDK under Rosetta 2 to switch to a native `arm64` JDK.
- **Turkish-locale regression test for `DoctorCommand.checkJvmVendor`** (#350, #383): Added `shouldCheckJvmVendorInTurkishLocale` in `DoctorCommandTest` to verify IBM/OpenJ9 detection under `tr-TR`.

### Changed
- **CI/CD permissions, Docker gating, and supply-chain pins**: Restricted `.github/workflows/ci.yml` to `contents: read` and `.github/workflows/release.yml` to `contents: read` globally with `contents: write` scoped to `publish-release`; gated `.github/workflows/docker.yml` `main` pushes behind successful `CI` `workflow_run` execution; pinned `semgrep==1.189.0`; added `distributionSha256Sum` for Maven `3.10.2` in `.mvn/wrapper/maven-wrapper.properties`; and aligned action version comments across workflow pins.
- **Debug logging for ignored catch blocks in `core/attach`** (#214, #469, #483): Added `System.Logger` `Level.DEBUG` diagnostics in `FrameworkDetector` and `JvmAttachService` (`PostgresSchemaReader`'s pool-close catches were already updated in #482) without altering fallback behavior or writing to `stdout`, backed by `JvmAttachServiceTest`.
- **Release action and Maven test dependency updates** (#479, #480): Bumped `softprops/action-gh-release` to `v3.0.5` (`88b783939ccdbabad21b9a37510aed7fad5f2e60`) in `.github/workflows/release.yml`, and updated `org.awaitility:awaitility` to `4.4.0` and `org.mockito:mockito-core`/`mockito-junit-jupiter` to `5.25.0` in `pom.xml`.
- **Debug logging for ignored catch blocks in `core/jmx` and `core/model`** (#214, #470, #477): Added `System.Logger` `Level.DEBUG` diagnostics with local context across `HeapHistogramReader`, `HikariMXBeanClient`, `JmxConnectionManager`, `ThreadMXBeanClient`, `VirtualThreadDumpReader`, and `ThreadStackFrame` without altering return values or writing to `stdout`.
- **Documentation, template, and Homebrew license synchronization** (#439, #448): Aligned `README.md` (loopback-only Docker/Actuator SSRF policy and cumulative `find_slow_queries` ranking), `CONTRIBUTING.md`, `SECURITY.md`, `ROADMAP.md`, `docs/index.html`, `homebrew/jvm-mcp.rb` (`license "MIT"`), and `.github/ISSUE_TEMPLATE/bug_report.yml` with the `1.2.0` codebase.
- **GitHub Pages Actions dependency updates** (#396): Bumped `actions/configure-pages` to `v6.0.0`, `actions/upload-pages-artifact` to `v5.0.0`, and `actions/deploy-pages` to `v5.0.1` with immutable commit SHAs in `.github/workflows/pages.yml`.
- **Maven, Spotless, and PostgreSQL JDBC driver updates** (#395): Bumped `org.postgresql:postgresql` to `42.7.15`, `spotless-maven-plugin` to `3.12.0`, and Apache Maven Wrapper distribution to `3.10.2`.

### Fixed
- **Bounded attach/JMX timeouts, JMX loopback validation, and `ToolRegistry` slot recovery**: Added a 5-second timeout with asynchronous late-attach `detach()` cleanup in `JvmAttachService`, validated `service:jmx:rmi://` loopback targets and added 10-second per-operation timeouts on remote `MBeanServerConnection` proxies in `JmxConnectionManager`, and added a 15-second abandonment grace period in `ToolRegistry` so hung native calls cannot permanently exhaust the 8 execution slots.
- **Installer target path safety and staging**: Added `validate_install_dir` (`install.sh`, `uninstall.sh`) and `Assert-SafeInstallDir` (`install.ps1`, `uninstall.ps1`) to reject root, system, `$HOME`/`USERPROFILE`, and ancestor directories before deletion, and switched `install.sh` upgrades to temporary staging with rollback.
- **PostgreSQL JDBC allowlist, `readOnlyMode=always`, and Pitest coverage**: Extracted `PostgresJdbcUrlValidator` (covered by `PostgresJdbcUrlValidatorTest` under Pitest) with an explicit safe parameter allowlist and fail-closed empty DNS checks, and set `readOnlyMode=always` in `PostgresSchemaReader` so read-only sessions apply under HikariCP `autoCommit=true`.
- **Actuator DNS-rebinding defense, batch metric cap, and credential origin binding**: Restricted `ActuatorClient` and `ActuatorProbe` to `localhost` or literal loopback IPs, shared `ActuatorTlsSupport`, capped `getMetricsBatch` at 50 metrics, bound `ACTUATOR_*` environment credentials in `serve` to the `--actuator` origin, and stopped sending `Authorization` headers to fallback probe ports in `ActuatorProbe.probe`.
- **Large numeric string clamping and fractional rejection in `ToolArgs.getIntArg`** (#311, #464, #484): Parsed string inputs via `new BigDecimal(s.trim())` so large integral strings clamp consistently with `Number` inputs, and rejected non-integral values with `IllegalArgumentException`, backed by `ToolArgsTest`.
- **Abandoned `JMXConnector` cleanup and guaranteed `VirtualMachine.detach()` in `JmxConnectionManager`** (#419, #485): Coordinated caller/worker connector ownership in `connectWithTimeout` via `AtomicBoolean`/`AtomicReference` to close late connectors once on timeout or interruption, preserved primary initialization errors while suppressing secondary close failures, and wrapped `connector.close()` in `try`/`finally` in `close()` so `virtualMachine.detach()` always runs.
- **Deferred closure of evicted PostgreSQL pools in `PostgresSchemaReader`** (#417, #482): Added reference-counted `PoolLease` handles around connection acquisition, queries, and JDBC cleanup so LRU-evicted `HikariDataSource` pools remain open until active calls finish and close outside the `DATA_SOURCES` monitor, backed by concurrent lifecycle tests in `PostgresSchemaReaderPoolLifecycleTest` and updated `README.md`.
- **Unconditional `--top` validation in `MemoryCommand` and empty `metrics/` guard in `ActuatorCommand`** (#432, #463, #481): Validated `--top` (`1..HeapHistogramReader.MAX_TOP_N`) in `MemoryCommand` even when `--histogram` is omitted, and rejected empty comma-only `metrics/` arguments (such as `metrics/,`) with exit code `1` in `ActuatorCommand`.
- **Explicit `null` and padded `minTableSizeMb` handling in `PostgresToolHandler`** (#311, #465, #478): Checked `args.get("minTableSizeMb") != null` instead of `containsKey` so explicit `null` falls back to the 1 MiB default, and trimmed `rawMinTableSizeMb.toString()` before the `BigDecimal` whole-number check.
- **Pre-attach argument validation, Spring filter bounds, and Actuator `url` schema default** (#430, #458, #459, #460, #476): Parsed and validated `get_heap_histogram.limit` and `get_thread_diagnostics.topCpuLimit` in `JvmDiagnosticToolHandler` and `list_spring_beans.filter` (`GlobMatcher.requireSupportedLength`) in `SpringBeansToolHandler` before `attachService.attach(...)`, added `maxLength: 256` to `filter`, kept `IllegalArgumentException` unmasked from JMX connection errors, and exposed `"default"` on `ActuatorToolHandler`'s `url` schema when `--actuator` is configured.
- **Partitioned index leaf size aggregation in `PostgresSchemaReader.getIndexes`** (#418, #468, #474): Added recursive `pg_inherits` traversal for partitioned indexes (`c.relkind = 'I'`) to sum leaf partition sizes instead of reporting `0` bytes, backed by a nested-partition test in `PostgresSchemaReaderIT`.
- **Composite foreign-key column ordinality in `PostgresSchemaReader.getForeignKeys`** (#418, #467, #473): Added `WITH ORDINALITY` to `unnest(c.conkey, c.confkey)` and `ORDER BY c_src.relname, c.conname, u.ord` so composite foreign keys preserve declared column order, backed by `PostgresSchemaReaderIT`.
- **Default PID fallback for explicit `null` `pid` in `resolvePid`** (#311, #466, #472): Checked `args.get("pid") != null` instead of `args.containsKey("pid")` in `JvmDiagnosticToolHandler` and `SpringBeansToolHandler` so `{"pid": null}` falls back to `defaultPid` when configured.
- **Scoped `-jar` and modular main-class detection in `FrameworkDetector`** (#422, #447): Parsed JVM launch tokens sequentially in `FrameworkDetector.extractJarPath` so `-jar` is only matched as a launch directive (skipping separate-argument JVM options), and stripped module prefixes (`module/class`) before framework package matching while preserving `Locale.ROOT` normalization.
- **JSON `Authorization`, numeric/boolean JSON secrets, and bounded JDBC URL userinfo redaction in `SensitiveDataRedactor`** (#414, #457): Extended `AUTHORIZATION_PATTERN` to accept quoted JSON property keys/values, extended `JSON_SECRET_PATTERN` to mask numeric and boolean values on sensitive keys, and bounded `JDBC_URL_PATTERN` userinfo groups (`[^\s/:@]*:` / `[^\s/]+@`) so unrelated `@` characters outside URLs are preserved.
- **Read-only contention fallback and null/short array guards in `ThreadMXBeanClient`** (#420, #456): Extracted `enableContentionMonitoringIfSupported` to catch `SecurityException` and `UnsupportedOperationException` in `findBlockedThreads` with nullable `blockedTimeMs`, added a null chunk guard in `getThreadSummary`, and returned `null` from `readBatchCpuTimes` on null or mismatched-length arrays to fall back to per-thread CPU reads.
- **Actuator auth control-character rejection, blank/malformed URL handling, and CLI stderr redaction** (#415, #455): Rejected ISO control characters in `ActuatorAuth.validate()`, guarded `null`/blank URLs and sanitized malformed URI errors in `ActuatorClient.normalizeBaseUrl`, emitted JSON `null` for blank HTTP `200` responses in `ActuatorClient.getMetricsBatch`, and wrapped caught exception messages in `SensitiveDataRedactor.redact` across `ActuatorCommand` and `PgCommand`.
- **Bounded `Throwable` error recovery and recursion guards in `SensitiveDataRedactor`** (#427, #452): Caught `Throwable` across `McpDispatcher` and `McpTransport` (worker dispatch, JSON serialization, and response writes) to emit `-32603` internal error responses without terminating request processing, and bounded `SensitiveDataRedactor.redactDeep` with cycle detection and `MAX_REDACTION_DEPTH = 100`.
- **Strict UTF-8 decoding in `BoundedLineReader`** (#428, #453): Configured `CodingErrorAction.REPORT` in `BoundedLineReader` so malformed UTF-8 byte sequences throw `CharacterCodingException` and emit `-32700` parse errors while keeping `McpTransport` running.
- **JSON-RPC 2.0 batch dispatch, lifecycle tracking, and `params` validation in `McpDispatcher`** (#426, #451): Added JSON-RPC 2.0 batch array dispatch (`Optional<Object> dispatch`) with `McpTransport` array serialization, batch recovery, and RFC 8259 line-blank checks, validated structured object `params` on lifecycle/tool methods, and tracked server initialization via `AtomicReference<LifecycleState>`.
- **Closed schema enforcement (`additionalProperties: false`) in `ToolRegistry`** (#429, #454): Rejected unexpected tool arguments against declared `ToolSchema` properties upfront in `ToolRegistry.execute` before acquiring concurrency slots or attaching to target JVMs.
- **RFC 8259 whitespace, finite numbers, and unpaired surrogate handling in `SimpleJson`** (#425, #450): Enforced RFC 8259 §2 whitespace in `SimpleJson.parse`, rejected non-finite numbers and overflowing `double` values, and properly escaped unpaired UTF-16 surrogates in `SimpleJson.toJson`.
- **Schema-qualified `pg_stat_statements` lookup in `findSlowQueries`** (#416, #449): Resolved the extension schema via `pg_extension` joined to `pg_namespace` and quoted the identifier when querying `pg_stat_statements` outside `search_path`.
- **Locale-independent lowercase comparisons and null memory pool guards** (#423, #446): Switched `toLowerCase()` calls to `Locale.ROOT` across `FrameworkDetector`, `JvmAttachService`, and `MemoryMXBeanClient`, and skipped incomplete `MemoryPoolInfo` entries in `MemoryMXBeanClient.evaluatePressure`.
- **JDBC URL `#` fragment rejection and expanded pgjdbc denylist** (#407, #408, #409, #444): Rejected URL `#` fragments upfront before pgjdbc parsing, added `host`, `PGHOST`, `port`, `PGPORT`, `dbname`, `PGDBNAME`, `xmlFactoryFactory`, `jaasLogin`, `kerberosServerName`, and `useSpnego` to `DANGEROUS_PARAMETERS`, and updated `SECURITY.md`.
- **Escaped-quote and dollar-quoted password redaction in `sanitizeQuery`** (#410, #443): Extended `PostgresSchemaReader.sanitizeQuery` (`PASSWORD_LITERAL`) to scrub PostgreSQL `''`, `E'...'`, and dollar-quoted (`$$...$$`, `$tag$...$tag$`) password literals.
- **CRLF byte-limit parity in `BoundedLineReader`** (#428, #442): Held a trailing `\r` at `maxBytes + 1` until checking for `\n` so CRLF lines permit up to `maxBytes` content bytes like LF lines.
- **HikariCP `EXHAUSTED` classification when `active >= max`** (#424, #441): Updated `HikariMXBeanClient.analyzeHealth` to classify pools with waiting threads as `EXHAUSTED` whenever `active >= max`.
- **Linear two-pointer glob matching without regex backtracking** (#413, #440): Replaced regex evaluation in `GlobMatcher.matches` with an iterative two-pointer code-point walk preserving ASCII case-insensitive and `DOTALL` semantics without ReDoS backtracking.
- **Non-fatal advisory `doctor` check in `install.ps1`** (#354, #406): Extracted `Invoke-AdvisoryDoctor` to log an advisory warning on failure and reset `$global:LASTEXITCODE = 0`, backed by `Test-AdvisoryDoctorHelper` in `tests/install_windows_test.ps1`.
- **Closed bounded integer schemas and behavioral annotations across all 15 MCP tools** (#210, #405): Converted integral parameters (`pid`, `limit`, `offset`, `threshold_ms`, `topCpuLimit`, `minTableSizeMb`) to `integer` with enforced bounds and defaults, added `additionalProperties: false`, readable `title` fields, and `annotations` (`readOnlyHint`, `openWorldHint`, `destructiveHint`, `idempotentHint`), backed by `ToolSchemaContractTest` and updated `README.md`.
- **InvocationTargetException fallback in `HeapHistogramReader`** (#347, #394): Caught `InvocationTargetException` in `HeapHistogramReader.readHistogram` to fall back to the JMX `DiagnosticCommand` MBean while unwrapping and propagating `InterruptedException`.
- **Windows installer PATH normalization and session cleanup** (#338, #402): Normalized trailing separators and case-insensitive Windows path matching in `install.ps1` and `uninstall.ps1`, preventing duplicate `User` PATH entries and clearing matching entries from `$env:Path` on uninstall.
- **PostgreSQL missing-index heuristic ratio threshold** (#176, #404): Updated `PostgresSchemaReader.findMissingIndexes` to require `seq_scan::numeric > 2 * idx_scan::numeric` so balanced high-traffic tables are not flagged and large scan counts avoid `bigint` overflow.
- **Metaspace pressure reporting in `MemoryPressure`** (#376, #401): Added `metaspaceUsageRatio` alongside `heapUsageRatio` (preserving the 5-arg `MemoryPressure` constructor for backward compatibility) and updated `MemoryMXBeanClient` and `MemoryCommand` output.
- **Homebrew placeholder checksum validation before release** (#341, #400): Added a `REPLACE_WITH_` sha256 guard in `.github/workflows/release.yml` and manifest regression tests in `tests/release_manifest_test.py` executed in CI.
- **Relative framework JAR detection without `--target-cwd`** (#349, #399): Updated `FrameworkDetector` to resolve relative JAR paths against the current working directory when `targetWorkingDirectory` is `null` while preserving explicit working-directory precedence.
- **Batched CPU-time reads and bounded stacks in `getTopCpuThreads`** (#369, #398): Added `com.sun.management.ThreadMXBean` batch reads (`getThreadUserTime`/`getThreadCpuTime`) with per-thread fallback and delayed `getThreadInfo(..., 10)` stack collection to only the top `limit` threads.
- **Bounded shallow scan in `findBlockedThreads`** (#344, #397): Replaced `dumpAllThreads(true, true)` in `ThreadMXBeanClient.findBlockedThreads` with 500-thread `getThreadInfo(chunk, 0)` batches, requesting full lock/stack details only for `BLOCKED` candidates and rechecking thread state on the second read.
- **Virtual-thread classification in `VirtualThreadDumpReader`** (#358, #393): Required a `java.lang.VirtualThread.run` stack frame for threads absent from `platformThreadIds` so newly spawned platform threads are not misclassified as virtual threads.
- **Bounded symlink resolution in Linux/macOS launcher** (#356, #390): Added a 25-iteration loop guard (`LOOP_COUNT`) in `.github/workflows/release.yml`'s embedded bash launcher so circular symbolic links exit non-zero with a clear error message to stderr instead of spinning indefinitely.
- **TOAST-aware minimum size filter in `findMissingIndexes`** (#336, #392): Replaced `pg_relation_size(relid)` with `pg_table_size(relid)` in `PostgresSchemaReader.findMissingIndexes` so TOAST storage counts toward `minTableSizeBytes`, aligning with `getTables`.
- **URI fragment rejection in `ActuatorClient.fetchEndpoint`** (#343, #391): Rejected non-null `relativeUri.getRawFragment()` upfront in `ActuatorClient.fetchEndpoint` with an `IllegalArgumentException`, matching `normalizeBaseUrl` and `ActuatorProbe.validateUrl`.
- **Duplicate `/actuator` segment avoidance in `ActuatorProbe.candidateBeansUrls`** (#372, #389): Returned only `<base>/beans` when the normalized base URL ends with `/actuator` instead of probing `<base>/actuator/beans` first.
- **Multiline glob wildcard matching in `GlobMatcher.compileGlob`** (#377, #388): Enabled `Pattern.DOTALL` alongside `Pattern.CASE_INSENSITIVE` so `*` and `?` wildcards match across line terminators.
- **PostgreSQL DDL/DCL password literal redaction in `sanitizeQuery`** (#374, #387): Extended `PostgresSchemaReader.sanitizeQuery` to match `PASSWORD` with an optional `=` and `IDENTIFIED BY '...'` literals so `ALTER USER ... WITH PASSWORD` and `CREATE ROLE ... PASSWORD` are scrubbed.
- **GC pause collector matching and null safety** (#375, #386): Switched `MemoryMXBeanClient.isPauseCollector` to `Locale.ROOT` case-insensitive matching for `concurrent` and `cycles`, and counted `null` collector names conservatively as pause collectors instead of throwing `NullPointerException`.
- **Locale-independent Actuator `metrics/` CLI routing** (#371, #385): Updated `ActuatorCommand` to lowercase `metrics/` route prefixes using `Locale.ROOT` so uppercase `METRICS/...` arguments resolve properly in Turkish and Azerbaijani locales.
- **Secret redaction inside `Set` collections** (#373, #384): Added `Set<?>` handling to `SensitiveDataRedactor.redactDeep` returning a new `LinkedHashSet` while preserving encounter order and input immutability.
- **Unified JSON envelope for `get_thread_diagnostics`** (#353, #382): Combined `summary`, `deadlocks`, and `topCpuThreads` into a single JSON object text block in `JvmDiagnosticToolHandler` and updated the `README.md` tool summary.
- **Trailing PATH semicolon sanitization in `install.ps1`** (#378, #381): Filtered empty and whitespace-only segments before joining `User` PATH and `$env:Path` in `install.ps1` to prevent `;;` entries.
- **Actuator base-path `/actuator` prefix resolution in `fetchEndpoint`** (#352, #367): Avoided duplicating `/actuator/` when `baseUrl` already ends with `/actuator` across `getHealth()`, `getStartup()`, and `fetchEndpoint("/actuator/...")`.
- **Hikari pool config `ObjectName` lookup** (#346, #368): Replaced global `type=Pool` substring replacement in `HikariMXBeanClient.getMaximumPoolSize` with `ObjectName` domain and `getKeyPropertyList()` construction so only the `type` property changes when a pool name contains `type=Pool`.
- **Cross-schema PostgreSQL foreign-key target schema** (#345, #366): Added `foreignSchema` to `PostgresModels.ForeignKeyInfo` (preserving the 5-argument constructor) and joined `pg_namespace` on `confrelid`'s relation in `PostgresSchemaReader.getForeignKeys`.
- **Combined `--threshold-ms` and `--dump --json` output in `ThreadsCommand`** (#339, #365): Emitted a composite JSON object (`blockedThreads` and `threadDump`) when combining a positive `--threshold-ms` with `--dump` and `--json` while preserving single-report JSON shapes.
- **Locale-independent case normalization in `DoctorCommand`** (#350, #363): Switched `os.name` and JVM vendor/VM name `toLowerCase()` calls to `Locale.ROOT` so Linux and IBM/OpenJ9 checks work in Turkish and Azerbaijani locales.
- **`JAVA VERSION` column in `ListCommand` table output** (#351, #362): Added the `JAVA VERSION` column (with `N/A` fallback when `null`) after `PID` and sized the separator dynamically from the header width without altering `--json` output.
- **Single-host JDBC URLs with commas in query parameters** (#348, #364): Removed the redundant whole-URL comma check in `PostgresSchemaReader.validateJdbcUrl` so valid query parameters with commas pass while `uri.getRawAuthority().contains(",")` still blocks multi-host SSRF URLs.
- **Actuator metrics path resolution when base URL ends with `/actuator`** (#337, #361): Added `ActuatorClient.metricsPath()` across `getMetrics`, `getMetric`, and `getMetricsBatch` so `/actuator` is not duplicated when already present in `baseUrl`.
- **`SimpleJson` serialization depth errors inside records** (#355, #360): Narrowed record component reflection handling to `ReflectiveOperationException` and moved recursive `toJson` calls outside the `try` block so depth-limit `IllegalArgumentException` failures propagate instead of silently serializing `null`.
- **Standard JMX unquoting for Hikari pool names** (#357, #359): Updated `HikariMXBeanClient.extractPoolName` to decode quoted `name` properties via `ObjectName.unquote` (with substring fallback) instead of leaving escaped quotes and backslashes intact.
- **Single-aggregation PostgreSQL column counts** (#104, #331): Replaced the correlated `information_schema.columns` subquery in `PostgresSchemaReader.getTables` with a `pg_catalog.pg_attribute` CTE respecting `pg_has_role` and `has_column_privilege` while preserving TOAST/partitioned size calculation and `GREATEST(0, c.reltuples::bigint)` row estimates.

## [1.2.0] - 2026-11-28

### Added
- **Selectable heap histogram GC mode** (#205): Added `liveOnly` (default `true`) to `get_heap_histogram` and `--all` to `jvm-mcp memory --histogram`. Live-only HotSpot histograms can trigger a full stop-the-world GC; all-object mode passes `-all`, includes unreachable objects, and avoids that collection. The selected mode is included in `HeapHistogram.liveOnly`.
- **Thread CPU time diagnostics and top CPU consumer reporting** (#69, #245): Extended `ThreadDetail` with `cpuTimeNs` and `userTimeNs`. Added `ThreadMXBeanClient.getTopCpuThreads(pid, limit)` using monotonic sampling and shallow stack capture (depth 10). Added CLI `--top-cpu` flag in `ThreadsCommand` and exposed `topCpuLimit` argument (bounded 1–100, default 5) in `get_thread_diagnostics` MCP tool.
- **Serve CLI defaults and dynamic tool schemas** (#56): `ServeCommand` accepts `--actuator <url>` and `--attach <pid>`. Tool definition schemas omit `url` and `pid` from `required` fields when defaults are supplied, allowing AI clients to invoke tools without redundant parameters. Added an `AtomicBoolean` guard in `detachOnce` and explicit shutdown hook deregistration in the `finally` block to prevent duplicate detachment.
- **Opt-in virtual thread inspection** (#219): Added `--virtual` flag to `ThreadsCommand` and `includeVirtualThreads` (boolean, default `false`) to `get_thread_diagnostics`. Implemented bounded parsing with a 16MB threshold (`MAX_DUMP_BYTES`) throwing `DumpTooLargeException` to prevent memory exhaustion on target processes with high virtual thread counts, skipping virtual thread dumps on target JVMs running Java < 21.
- **Java version inference from JVM executable paths** (#212): `JvmAttachService.inferJavaVersion` infers Java specification versions from canonical binary paths for OpenJDK, Temurin, Zulu, Corretto, Liberica, and GraalVM across platforms (`bin/java` and `bin/java.exe`).
- **Spring bean pagination and summary** (#217): `list_spring_beans` accepts `limit` (default 200, max 2000), `offset` and `summary`. Paginated responses include `totalBeans`, `returnedBeans` and `truncated`; summary mode returns per-context bean counts and the top 10 packages. `get_bean_detail` passes `beanName` to the parser so only matching name/alias candidates are built.
- **Blocked thread contention MCP tool** (#134, #334): Exposed `get_blocked_threads` in `JvmDiagnosticToolHandler` delegating to `ThreadMXBeanClient.findBlockedThreads(thresholdMs)`, validating that optional `threshold_ms` is non-negative before attaching.

### Changed
- **GitHub Actions `setup-java` update** (#329): Bumped `actions/setup-java` from `6.2.0` to `6.3.0` (`d1374f8ac74474200d16ef8ecee22c7ae7a51880`) in `.github/workflows/ci.yml` and `.github/workflows/release.yml`.
- **Maven Wrapper update** (#328): Bumped `org.apache.maven:apache-maven` distribution in `.mvn/wrapper/maven-wrapper.properties` from `3.10.0` to `3.10.1`.
- **Pitest Maven plugin bump** (#300): Bumped `org.pitest:pitest-maven` from 1.30.1 to 1.30.2 in `pom.xml`.
- **GitHub Actions dependency updates** (#301): Bumped `docker/login-action` to 4.8.0 (`8aa5831fb8d48d8f76594c7ddde61ae58019f550`) and `softprops/action-gh-release` to 3.0.4 (`8a0cd651e5b2365bd640854a3fa5dfc70e4875f3`) in `.github/workflows/docker.yml` and `release.yml`.
- **Spotless Maven plugin and Setup-Java action bumps** (#289, #290): Bumped `spotless-maven-plugin` to 3.11.0 and `actions/setup-java` to 6.2.0 in CI workflows.
- **Docker login-action dependency bump** (#270): Bumped `docker/login-action` to 4.7.0 (`81c6f93d4bc991e510b342a00b419b3bb4efc5c6`) in `.github/workflows/docker.yml`.
- **Maven plugin dependency updates** (#269): Bumped `maven-surefire-plugin` and `maven-failsafe-plugin` to 3.6.1, and `jacoco-maven-plugin` to 0.8.16 in `pom.xml`.
- **Spotless code formatting enforcement** (#222): Integrated `spotless-maven-plugin` with Google Java Format (AOSP style) bound to Maven `verify` across all monorepo modules. Corrected duplicate imports and tab/space mixed indentation in `ListCommand`.
- **Docker GitHub Actions dependency updates** (#243): Bumped `setup-qemu-action` (v4.4.0), `setup-buildx-action` (v4.4.1), `login-action` (v4.6.0), `metadata-action` (v6.2.0), and `build-push-action` (v7.4.0) with immutable commit SHAs in `.github/workflows/docker.yml`.

### Fixed
- **Non-negative PostgreSQL row estimates for unanalyzed tables** (#64, #333): Clamped `c.reltuples` via `GREATEST(0, ...)` and `PostgresSchemaReader.nonNegativeRowEstimate` so unanalyzed tables report `0` rows instead of `-1`.
- **PostgreSQL slow-query total execution time ranking** (#118, #332): Added `totalTimeMs` to `PostgresModels.SlowQueryInfo`, ordered `PostgresSchemaReader.findSlowQueries` by cumulative execution time (`compatible_total_time`), and added `pg_stat_statements` integration coverage.
- **PostgreSQL foreign-key table name resolution** (#72, #327): Joined `pg_catalog.pg_class` directly in `PostgresSchemaReader.getForeignKeys` to read `relname` across schemas and quoted table names instead of stripping prefixes from `regclass::text`.
- **Unix installer checksum normalization, option guards, and archive path checks** (#313, #330): `install.sh` now matches `RELEASE_ASSET` strictly via anchored `awk` matching (supporting binary `*asset` markers), compares SHA-256 hashes case-insensitively, validates missing option arguments (`--version`, `--install-dir`, `--bin-dir`), and checks tar archive listings for bare `..` or trailing `/..` entries before removing any existing installation.
- **Actuator endpoint context-path isolation and batch metric traversal checks** (#306, #326): `ActuatorClient.fetchEndpoint` now rejects absolute and authority-bearing endpoint URIs before resolution and ensures normalized paths stay within the base servlet context path. `getMetric` and `getMetricsBatch` share upfront metric validation (rejecting null/blank values, `.`, `..`, `/`, and `\`) and `%20` path-segment encoding.
- **TOAST and partitioned table storage sizes in PostgreSQL schema inspection** (#174, #325): `PostgresSchemaReader.getTables()` now uses `pg_table_size()` for ordinary tables to include TOAST storage and recursively sums leaf partitions across `pg_inherits` for partitioned parents (`relkind = 'p'`), keeping index sizes separate.
- **Graceful stdin EOF drain and correlated internal errors in MCP transport** (#207, #324): `McpTransport` now derives its shutdown grace window from `ToolRegistry`'s timeout plus five seconds (20 seconds by default) so accepted requests finish before `shutdownNow()`, and handles unexpected dispatch or serialization failures with JSON-RPC internal error `-32603` carrying the original valid request ID while keeping notifications silent.
- **Unified heap histogram Attach-first with JMX fallback** (#166, #323): Extracted shared `readHistogram(VirtualMachine, MBeanServerConnection, ...)` overloads in `HeapHistogramReader` to try HotSpot `executeJCmd` first and fall back to the `DiagnosticCommand` MBean only on reflective/module-access failures, consolidating `MemoryCommand` and `JvmDiagnosticToolHandler`.
- **Actuator probe URL validation, SSRF rejection surfacing, and slash normalization** (#307, #322): `ActuatorProbe.fetchFromUrl` now validates scheme (`http`/`https`), loopback host, and absence of userinfo, query parameters, and fragments before normalizing URLs, propagating `IllegalArgumentException` instead of masking security rejections as `ACTUATOR_UNREACHABLE`. `candidateBeansUrls` strips all trailing slashes, and `BeansCommand` reports validation errors cleanly to stderr with exit code 1.
- **PostgreSQL JDBC property denylist, `Locale.ROOT` normalization, and secret-safe errors** (#304, #321): `PostgresSchemaReader.validateJdbcUrl` now splits raw query pairs before URL-decoding, normalizes parameter keys with `Locale.ROOT`, blocks additional dangerous pgjdbc properties (`authenticationPluginClassName`, `sslhostnameverifier`, `sslpassword`, `service`, `jaasApplicationName`, `gsslib`, `sspiServiceClass`, `classLoaderStrategy`), and reports only the offending parameter name without echoing raw query values.
- **Scoop manifest URL update and minimal Windows jpackage staging** (#303, #320): `.github/workflows/release.yml` now updates the versioned download URL in `scoop/jvm-mcp.json` alongside version and hash while preserving the autoupdate template, and stages only the shaded JAR into a dedicated `jpackage-input` directory for Windows builds.
- **EC TLS and Flight Recorder modules in standalone jlink runtime** (#302, #319): Added `jdk.crypto.ec` and `jdk.jfr` to the `jlink --add-modules` list in `.github/workflows/release.yml` (matching `Dockerfile`) with a post-build module verification guard, restoring EC/ECDSA HTTPS handshakes and `DiagnosticCommand` MBean operations in standalone binary distributions.
- **Worker permit lifecycle and post-shutdown handling in tool registry** (#310, #318): `ToolRegistry` now tracks worker state using an `AtomicReference<WorkerState>` (`PENDING`, `RUNNING`, `CANCELLED`). Timeouts and interrupts only release concurrency permits immediately if the worker was still pending; running workers release their permit upon actual exit in their worker thread, eliminating concurrency over-allocation races. Invocations after `ToolRegistry.close()` return a clean error result instead of throwing `RejectedExecutionException`.
- **Actuator authentication validation and metrics parameter documentation** (#309, #316): `ActuatorToolHandler` now instantiates `ActuatorAuth` directly, ensuring mutual exclusivity between bearer tokens and username/password credentials while allowing blank `ACTUATOR_TOKEN` values to fall back to Basic authentication. Updated `get_actuator_metrics` tool description to document the `metrics` parameter accurately instead of `metricName`.
- **JSON-RPC request ID type precedence and blank tool name validation** (#312, #314): `McpDispatcher.handleRequest` validates `id` type precedence before version or method checks, guaranteeing non-standard ID types (arrays, objects, booleans) are never echoed back in error responses per JSON-RPC 2.0 specifications, and strictly validates that `tools/call` tool names are non-blank.
- **PostgreSQL URL authority check and malformed URL passthrough** (#305, #317): `PostgresUrls.withDefaultDatabase` now restricts default database rewriting to hierarchical `jdbc:postgresql://` URLs with non-null authority, leaving other JDBC schemes (e.g. MySQL), opaque URLs, and malformed query strings untouched so downstream validation can report them accurately.
- **Spring Beans tool discovery failure propagation** (#308, #315): `SpringBeansToolHandler.get_bean_detail` now inspects the report's `discoverySource` and surfaces `NOT_AVAILABLE` discovery errors directly instead of erroneously reporting "Bean not found" when Spring JMX endpoints are disabled or unexposed.
- **Cloud credentials and diagnostic secret redaction** (#66, #299): `SensitiveDataRedactor` now masks non-string secrets, `CharSequence` values, cloud authentication tokens (AWS, GCP, Azure), and PEM certificate/private key blocks in diagnostic output and logs.
- **Virtual thread execution state extraction** (#280, #298): `VirtualThreadDumpReader.parseVirtualThreads` now extracts the actual execution state from thread dump data (`threadMap.get("state")` falling back to `"WAITING"` when missing or null) instead of hardcoding `"VIRTUAL"`, aligning with standard `java.lang.Thread.State` names (`RUNNABLE`, `WAITING`, `TIMED_WAITING`).
- **TLS 1.3 protocol negotiation for insecure Actuator endpoints** (#278, #286): Updated `ActuatorClient` and `ActuatorProbe` to request `SSLContext.getInstance("TLSv1.3")`, enabling TLS 1.3 negotiation while maintaining TLS 1.2 fallback and resolving static application security audit (SAST) warnings.
- **Installer shell PATH block cleanup on uninstall** (#172, #297): `install.sh --uninstall` and `uninstall.sh` now cleanly remove installer-managed PATH export blocks delimited by `# >>> jvm-mcp >>>` and `# <<< jvm-mcp <<<` from shell profile files (`~/.bashrc`, `~/.zshrc`, `~/.bash_profile`, `~/.profile`), preserving file permissions and failing safely on malformed markers.
- **Top histogram count default initialization** (1a2568b): Initialized `topN = 20` directly at field declaration in `MemoryCommand` to guarantee consistent defaults when instantiated programmatically or in unit tests without PicoCLI parser invocation, preventing false-positive 0-value validation rejections.
- **GC pause time ratio in memory pressure evaluation** (#89, #296): `evaluatePressure` now calculates the GC overhead alarm ratio using stop-the-world pause duration only, excluding concurrent cycle collectors (`Concurrent` or `Cycles`) to prevent false-positive alarms under G1 and ZGC while retaining full CPU time in `totalGcTimeMs`. Ignores negative readings (`-1`) and caps the ratio at 100% of JVM uptime.
- **Timed-out tool executions now interrupt their worker** (#204, #295): `ToolRegistry` cancelled a `CompletableFuture`, whose `cancel(true)` never interrupts the running task, so timed-out tools kept their JMX/JDBC/HTTP connections alive. Tool execution now uses `ExecutorService.submit` with a real `Future`, restores the caller interrupt flag, and bounds concurrent executions to 8 with an `isError` response when saturated. Long-running handlers became interruption-aware: PostgreSQL cancels the in-flight statement, the heap histogram parser aborts, and JMX connection attempts have a timeout.
- **Histogram top count validation in memory CLI** (#281, #293): `MemoryCommand` validates `--top` between 1 and `HeapHistogramReader.MAX_TOP_N` (1000) when combined with `--histogram`, rejecting invalid bounds with an explicit error message and exit code 1 before attempting process attachment.
- **Servlet context path preservation in Actuator client** (#273, #292): `ActuatorClient.fetchEndpoint` normalizes base URLs with a trailing slash and strips leading slashes from sub-paths, preventing `URI.resolve()` from discarding custom servlet context paths (e.g. `/api`, `/my-service/`) while maintaining SSRF origin validation.
- **Consistent database environment variable fallback in PostgreSQL CLI** (#277, #291): Extracted `PostgresUrls.withDefaultDatabase` to unify `PGDATABASE` and legacy `PG_DATABASE` resolution between `PgCommand` and `PostgresToolHandler`, ensuring explicit database names in JDBC URLs are preserved and URL query parameters remain intact.
- **Extended Java version inference for macOS bundles and version managers** (#275, #288): `JvmAttachService.inferJavaVersion` now resolves versions from macOS `.jdk/Contents/Home` layouts and SDKMAN, asdf, mise, and jabba candidates directories (`.../java/<install-dir>/bin/java`) via `versionFromDirName`, maintaining conservative matching for unrecognized layouts.
- **Doctor CLI resiliency on bare JRE environments** (#276, #287): `DoctorCommand` catches `LinkageError` when listing JVM processes to prevent unhandled `NoClassDefFoundError` crashes when invoked on runtimes without the `jdk.attach` module, cleanly outputting actionable remediation instructions and exiting with code 1.
- **Complete quoted secret assignment redaction** (#274, #285): `SensitiveDataRedactor` matches complete quoted string values containing whitespace and delimiters (e.g. `password="my secret key;"`), preventing partial trailing tokens from leaking in log output.
- **Rejection of non-object tool arguments in MCP dispatcher** (#282, #283): `McpDispatcher.processMethod` now explicitly checks that `arguments` in `tools/call` requests is a JSON object. Non-object arguments (e.g. strings, arrays, numbers, or booleans) return standard JSON-RPC error `-32602 (Invalid params)` with descriptive error message, preventing malformed requests from silently falling back to an empty parameter map.
- **Startup VirtualMachine detachment in server mode** (#247, #272): `ServeCommand` validates target process attachability at startup and immediately detaches the `VirtualMachine`, eliminating dangling attach pipes and redundant shutdown-hook cleanup while preserving per-tool attachment lifecycles.
- **Opt-in virtual-thread dump collection** (#251, #271): `ThreadMXBeanClient.getThreadDump` no longer unconditionally invokes `VirtualThreadDumpReader` on all target JVMs. Added an explicit opt-in parameter (`includeVirtualThreads`, defaulting to `false`) in the `get_thread_dump` MCP tool schema and `--virtual` support for `jvm-mcp threads <pid> --dump`, checking `java.specification.version >= 21` before writing diagnostic JSON dumps to disk.
- **False-positive Basic and Bearer auth redaction in prose** (#203, #268): `SensitiveDataRedactor` distinguishes explicit `Authorization:` headers from standalone phrases. Requires valid base64 with a username-password separator (`:`) for standalone `Basic` and token-like character heuristics for `Bearer`, preventing ordinary sentences mentioning authentication from being rewritten to `Basic ***` or `Bearer ***`.
- **Executable JAR detection with command-line arguments** (#246, #267): `FrameworkDetector.extractJarPath` now parses the launch target through `firstCommandToken` after stripping optional `-jar `, resolving manifest detection accurately when Spring Boot, Quarkus, or Micronaut applications are launched with trailing program arguments.
- **Actuator probe redirect hardening and CLI TLS detection** (#253, #266): Configured `HttpClient.Redirect.NEVER` in `ActuatorProbe` to eliminate SSRF redirect pivoting, and added command-line argument parsing for `server.ssl.enabled` and `management.server.ssl.enabled` from `sun.java.command` to prioritize HTTPS probing when TLS is configured via CLI flags.
- **Blocked thread contention threshold filtering and CLI validation** (#250, #265): `ThreadMXBeanClient.findBlockedThreads` excludes threads with unmonitored or unknown blocked time (`blockedTimeMs == null`) when a positive threshold is requested, preventing them from bypassing the filter. `ThreadsCommand` validates `--threshold-ms` as a non-negative `long`, rejecting negative thresholds with exit code 1.
- **Heap histogram support in JSON output and error exit codes** (#249, #264): `MemoryCommand` now honors `--histogram` when combined with `--json`, returning a structured payload with `summary` and `histogram` (or `histogramError`) and exiting with code 1 if histogram retrieval fails.
- **Null-safe bean sorting and array package normalization in MCP tools** (#252, #263): `SpringBeansToolHandler` uses null-safe comparators for `contextId` and `name` during pagination and summary generation to prevent `NullPointerException`, and strips array-descriptor prefixes and bracket suffixes so array types resolve cleanly to their element type's package.
- **Mode-specific JSON output in `ThreadsCommand`** (#248, #262): `jvm-mcp threads <pid> --json` now respects mode flags (`--dump`, `--deadlocks`, `--top-cpu`, `--blocked`/`--threshold-ms`), serializing the requested diagnostic model instead of prematurely returning high-level `ThreadSummary`.
- **RFC 9110 HTTP content-encoding decoding** (#255, #261): `HttpPayloadHandlers` decodes multiple comma-separated `Content-Encoding` values in reverse application order, supports legacy `x-gzip` and `identity`, and fails fast with `IOException` on unsupported compression algorithms.
- **Strict numeric bounding and boolean parsing in MCP tool arguments** (#257, #260): `ToolArgs.getIntArg` compares against bounds using `BigDecimal` before integer narrowing to prevent 32-bit truncation overflow. `getLongArg` enforces exact long representation via `BigDecimal#longValueExact()`, rejecting fractional and out-of-range floats. `getBooleanArg` strictly parses `"true"` and `"false"`, rejecting non-boolean tokens.
- **Spring bean discovery failure exit code and remediation** (#256, #259): `BeansCommand` exits with code 1 and writes the failure reason and remediation advice to stderr when Spring bean discovery source starts with `NOT_AVAILABLE` or `ACTUATOR_UNREACHABLE`, keeping empty matched query results as exit code 0.
- **Canonical environment defaults and credentials in PostgreSQL MCP tools** (#254, #258): Added optional `user` and `password` properties to PostgreSQL tool schemas, resolving credentials with precedence (explicit argument -> `PGUSER` / `PGPASSWORD` -> `PG_USER` / `PG_PASSWORD`). Automatically injects default database from `PGDATABASE` or `PG_DATABASE` when JDBC URL omits database path.
- **Framework detection accuracy and relative JAR resolution** (#209): Restricted framework identification in `FrameworkDetector` to recognized main-class and launcher patterns for Spring Boot, Quarkus, and Micronaut, eliminating false positives caused by command-line substring matching (e.g. `QuarkusMigrationTool`). Resolved relative JAR paths using `/proc/<pid>/cwd` on Linux when available.
- **Preserved JMX connection failure causes** (#213): Exceptions thrown during `VirtualMachine.startLocalManagementAgent()` are now chained as the root cause in the resulting `IOException`. Added connector cleanup when `getMBeanServerConnection()` fails.
- **Spring bean discovery failure diagnostics** (#216): `list_spring_beans` now reports discovery failures as structured error payloads (`isError: true`) with remediation advice instead of returning an empty list as a successful result.
- **Strict RFC 8259 JSON parsing** (#202): `SimpleJson` rejects duplicate object keys, unescaped control characters in strings, invalid escape sequences, and numbers with leading zeros.
- **Prefixed and snake_case secret redaction** (#199): `SensitiveDataRedactor` redacts prefixed and snake_case secret names (`DB_PASSWORD`, `clientSecret`, `AWSSecretKey`) while eliminating false positives on words like `tokenizer` and `passwordless`.
- **Robust loopback IP validation** (#68): `ActuatorClient` validates loopback addresses via `InetAddress.isLoopbackAddress()`, covering the entire `127.0.0.0/8` subnet and IPv6 `::1`.
- **JSON-RPC primitive error classification** (#206): `McpDispatcher` differentiates `-32700 Parse error` (malformed JSON) from `-32600 Invalid Request` for valid JSON primitives that are not JSON-RPC objects.
- **Strict transport validation in `ServeCommand`** (#208): Validates `--transport` before attaching and exits cleanly with usage code on unsupported values (e.g. `websocket`).
- **Main class extraction for executable JARs** (#211): Ignores arguments passed to executable JARs (`-jar`) when identifying the application entry point in `JvmAttachService`.
- **Spring bean detail lookup disambiguation** (#218): Exact case-sensitive bean lookup takes priority; case-insensitive resolution is only used when unambiguous; throws `AmbiguousBeanMatchException` on collisions across contexts.
- **Persistent thread contention monitoring** (#70): Retains contention monitoring state across queries in `ThreadMXBeanClient` without resetting cumulative counters or creating thread races.
- **Corrupted `.gitignore` and build context size** (#221): Removed NUL-byte UTF-16 corruption from `.gitignore`, normalized `.gitattributes` to LF, and added `scratch/` and `brag-output-*` to `.dockerignore`.
- **HikariCP empty pool list diagnostics** (#215): `list_hikari_pools` now returns a structured object, `{"pools": [...], "note": ...}`, instead of a bare array. When no HikariCP MBeans are registered (the Spring Boot default), `pools` is empty and `note` explains how to enable them; when pools are available, `note` is `null` and the existing metrics are returned under `pools`.
- **Credential redaction in non-JDBC connection URIs** (#200): `SensitiveDataRedactor` only scrubbed `jdbc:` URLs, so credentials embedded in `mongodb://`, `amqp://`, `redis://`, `postgres://`, `https://` (e.g. `spring.data.mongodb.uri`, `DATABASE_URL`) were forwarded to the model unredacted, and a password containing `@` was only partially masked. Added a generic userinfo pattern that redacts any scheme and splits on the last `@` before the host, so `u:pa@ss@host` becomes `u:***@host`.
- **JSON Serialization of File Paths and Scalars** (#201): Serialized file paths (`java.nio.file.Path`, `File`, `URI`, temporal accessors, and scalars) as escaped JSON strings instead of recursively iterating their name elements.
- **Docker Image Startup Failure** (#171): Replaced the `eclipse-temurin:21-jre-alpine` runtime with a `jlink`-assembled JRE on `alpine:3.24`. The stock JRE lacks `jdk.attach`, so every command (including `--version`) failed at startup with `NoClassDefFoundError: com/sun/tools/attach/VirtualMachine`. The custom runtime also includes `jdk.crypto.ec` for HTTPS Actuator endpoints and `jdk.jfr` so the `DiagnosticCommand` MBean works for self-inspection, and the `linux/amd64` image shrinks from ~290MB to ~113MB.

## [1.1.1] - 2026-10-22

### Added
- **Windows PowerShell One-Line Installer (`install.ps1`)**:
  - Direct installation via `irm .../install.ps1 | iex` with cryptographic SHA-256 integrity verification.
  - Architecture enforcement (x86_64/AMD64).
  - Staged atomic deployment with rollback capability on failure.
  - Automatic `User PATH` registration.
  - Parameterized execution support: `-Version`, `-InstallDir`, `-Uninstall`, and `-Help`.
- **Windows & Unix Uninstallers (`uninstall.ps1`, `uninstall.sh`)**:
  - Dedicated uninstallation scripts providing clean binary removal and environment PATH cleanup.
- **Universal Installer Flags in `install.sh`**:
  - Added CLI flag parsing for `--version <tag>`, `--uninstall`, `--install-dir <dir>`, `--bin-dir <dir>`, and `--help`.
  - Added idempotent cleaning before unpacking to prevent orphaned files during in-place upgrades.
- **Official Scoop Package Manager Manifest**:
  - Published `bucket/jvm-mcp.json` in `oscarbol09/homebrew-tap` repository and template in `scoop/jvm-mcp.json`.
  - Automated Scoop manifest generation and publication as a release asset in `.github/workflows/release.yml`.
- **Multi-Architecture Container Image (GHCR)**:
  - Multi-stage `Dockerfile` based on hardened `eclipse-temurin:21-jre-alpine` and unprivileged execution (`UID:GID 10001:10001`).
  - GitHub Actions workflow `.github/workflows/docker.yml` building and publishing multi-arch images (`linux/amd64`, `linux/arm64`) to `ghcr.io/oscarbol09/jvm-mcp`.

### Fixed
- **Windows Console Subsystem in `jpackage`**:
  - Added `--win-console` flag in `.github/workflows/release.yml` so that `jvm-mcp.exe` properly binds `stdin`, `stdout`, and `stderr` in PowerShell, CMD, and GUI process runners (Claude Desktop, Cursor).
- **GitHub Actions macOS x86_64 Runner Migration**:
  - Upgraded retired `macos-13` runner to `macos-15-intel` in `release.yml`, resolving indefinite queue stalls for Intel macOS builds.
- **PowerShell Remote Parameter Execution**:
  - Documented parameterized script invocation via `& ([scriptblock]::Create((irm ...)))`.

## [1.1.0] - 2026-10-21

### Added
- **MCP Server Modular Architecture**:
  - Deconstructed `ServeCommand.java` (from a 503-line god class down to 70 lines) into clean, single-responsibility modules:
    - `dev.jvmmcp.server.transport.McpTransport`: Manages non-blocking stdio loop, virtual threads per task executor, and synchronized response framing.
    - `dev.jvmmcp.server.protocol.McpDispatcher`: Implements JSON-RPC 2.0 protocol negotiation (`initialize`, `ping`, `tools/list`, `tools/call`) and structured error taxonomy.
    - `dev.jvmmcp.server.tool.ToolRegistry` & `ToolHandler`: Extensible plug-and-play tool registry and domain handler interfaces.
    - Domain tool handlers: `JvmDiagnosticToolHandler`, `SpringBeansToolHandler`, `PostgresToolHandler`, and `ActuatorToolHandler`.
    - `dev.jvmmcp.server.tool.ToolArgs`: Boundary-checked, type-safe argument parsing utilities.
- **Multi-Platform Readiness Diagnostics**:
  - Enhanced `jvm-mcp doctor` with JVM runtime vendor detection (HotSpot vs OpenJ9 / IBM Semeru), Docker container isolation checks (`/.dockerenv`, `/run/.containerenv`), and Linux `yama/ptrace_scope` verification.
  - Added dedicated unit tests for all diagnostic check methods in `DoctorCommandTest`.
- **Release Matrix Expansion & Automated Homebrew Tap Synchronization**:
  - Expanded GitHub Actions release build matrix to include macOS Intel (`macos-13`) and Linux ARM64 (`ubuntu-24.04-arm`), producing all 4 UNIX archives + Windows executable.
  - Added automated SHA-256 checksum injection in `release.yml` that synchronizes `homebrew/jvm-mcp.rb` from `checksums.txt` and publishes the updated formula as an atomic release asset.
- **Platform Compatibility Matrix**:
  - Documented explicit operating system, JDK vendor, container, and security permission compatibility in `README.md`.
- **Concurrency & Thread Safety**:
  - Dispatched incoming MCP JSON-RPC tool requests to Java 21 Virtual Threads (`Executors.newVirtualThreadPerTaskExecutor()`) to eliminate Head-of-Line blocking on ping heartbeats during long-running tool executions.
  - Added synchronized monitor locking (`synchronized (responseLock)`) for all outbound stdio JSON-RPC responses to prevent frame interleaving.
- **Dynamic Versioning**:
  - Implemented runtime version resolution (`Package.getImplementationVersion()` with `/version.properties` and fallback) and Picocli `IVersionProvider` for `jvm-mcp --version`.
- **Homebrew Formula**:
  - Upgraded `homebrew/jvm-mcp.rb` with standard multi-architecture blocks (`on_macos`, `on_linux`, `aarch64`, `amd64`) and `libexec` symlink layout.

### Changed
- **Harmonized Quality Gates & Test Suite**:
  - Raised `mcp-server` PIT mutation testing threshold from 25% to **70%** (achieving 73% kill rate across 347 mutations).
  - Raised `mcp-server` JaCoCo branch coverage threshold from 55% to **65%** (achieving 82% branch coverage and 93% instruction coverage).
  - Expanded `mcp-server` test suite from 80 to **165 tests** with 0 failures and 0 errors.
  - Managed `maven-jar-plugin` version (3.4.2) in root POM plugin management, eliminating Maven model warnings.
- **Build Architecture & Hygiene**:
  - Formally retired obsolete `native` module from the Maven reactor following the architectural transition to `jlink`/`jpackage`.
  - Captured unhandled runtime exceptions with standard JSON-RPC `-32603` (Internal Error) responses instead of unhandled thread terminations.
  - Bound SLF4J logging strictly to `System.err` via `simplelogger.properties` in `mcp-server` to keep `stdout` pure for JSON-RPC transport framing.
  - Centralized test dependencies in root POM using `testcontainers-bom` to prevent fractured partial updates.
- **Accurate Project Positioning**:
  - Updated documentation to emphasize "Zero runtime framework overhead with self-contained packaging and zero target-application modifications" over generic "zero-dependency" claims.

### Fixed
- **Null Map Key Serialization in `SimpleJson`** (#164): Serializes maps containing `null` keys as `"null": <value>` instead of throwing `NullPointerException`.
- **PostgreSQL JDBC Security Hardening** (#160): Expanded JDBC URI validation in `PostgresSchemaReader` to block CVE-2022-21724 attack vectors and dangerous properties (`loggerFile`, `loggerLevel`, `allowEncodingChanges`, `socketFactoryArg`, `sslFactoryArg`).
- **Resilient Numeric Parsing for LLM Tool Call Arguments** (#162): `ToolArgs.getLongArg()` and `getIntArg()` now parse string-formatted numbers returned by LLMs (e.g. `"12345"`).
- **Descriptive Error Formatting for Missing Beans** (#112): `SpringBeansToolHandler.get_bean_detail` now returns `{ "isError": true, "content": [...] }` when the requested bean is not found instead of returning an empty or ambiguous payload.
- **Actuator Command Usability & Security** (#165, #167, #115):
  - Sanitized validation messages in `ActuatorAuth` to be generic and leak-proof.
  - Added CLI option aliases `--actuator-user`, `--actuator-password`, `--actuator-token` to `ActuatorCommand`.
  - Added loopback URL detection to eliminate false unencrypted HTTP warnings when querying local loopback addresses (`127.0.0.1`, `::1`).
  - Added whitespace trimming for comma-separated metrics in `ActuatorCommand` and `ActuatorToolHandler`.
- **McpTransport Executor Hygiene & Charset Handling** (#61): Wrapped executor termination in `finally` to prevent executor thread leaks on early I/O errors and ensured UTF-8 `PrintStream` wrapping.
- **CLI VirtualMachine Detach Lifecycle** (#55): Protected `MemoryCommand` and `ThreadsCommand` with guaranteed `finally` detachment when JMX initialization fails.
- **Actuator Transparent GZIP & Deflate Decompression** (#103): Supported transparent GZIP and Deflate streaming decompression in `ActuatorClient` with decompression bomb protection.
- **BeansCommand Environment Variable Support** (#161): Supported `ACTUATOR_USER`, `ACTUATOR_PASSWORD`, `ACTUATOR_TOKEN` in `BeansCommand`.
- **Universal Installer Fresh macOS PATH Persistence** (#62): `install.sh` now creates `~/.zshrc` or `~/.bashrc` when neither exists and provides clear diagnostics on 404 release downloads.
- **End-to-End Spring Boot & MCP Integration Testing**: Added `SpringBootMockE2EIntegrationTest` validating MCP handshake, tool listing, actuator health, metrics with GZIP decompression, and Spring beans inspection over JSON-RPC.
- **Parseable Deadlock Report in `get_thread_diagnostics`**: the second content block is now the deadlock report's JSON alone. It used to start with `Deadlock Report: `, so a client parsing each block as JSON failed on it.
- **Thread Summary with No Thread IDs**: `ThreadMXBeanClient.getThreadSummary` treats a `null` from `getAllThreadIds()` as no threads and returns zero state counts instead of throwing `NullPointerException`.
- **Heap Usage Ratio in `MemoryPressure`**: `heapUsageRatio` now holds the heap's own used/max ratio. It used to carry the larger of the heap and Metaspace/Class Space ratios, so a full Metaspace over a near-idle heap read as 96% heap usage. The pressure level and recommendation still follow the fuller of the two.
- **Main Class of Modular Launches**: `jvm-mcp list` and `list_jvms` now show `module/Main` for a JVM started with `-m`, `--module` or `--module=`, instead of the flag itself (`-m`).
- **Actuator Port from Command-Line Arguments**: `ActuatorProbe` now also reads `--server.port=` and `--management.server.port=` (or their `-D` forms) from `sun.java.command`, so a service started with `java -jar app.jar --server.port=8085` is found on 8085 instead of only 8080, 8081 and 9090.
- **Array Types in Heap Histograms**: `get_heap_histogram` and `jvm-mcp memory --histogram` now name arrays as Java types (`byte[]`, `java.lang.String[]`, `java.lang.Object[][]`) instead of the JVM descriptors `jcmd` prints (`[B`, `[Ljava.lang.String;`, `[[Ljava.lang.Object;`).
- **Credentials in Slow-Query Output**: `find_slow_queries` and `jvm-mcp pg` now pass each query through `SensitiveDataRedactor`, so bearer and basic tokens, API keys, JWTs and JDBC credentials in a slow query are redacted, not only `password = '...'` literals.
- **Mixed-Case Schema Names in PostgreSQL Tools**: `validateSchemaName` now folds the name to lowercase, as PostgreSQL does for unquoted identifiers, so `--schema Sales` finds the tables of `sales` instead of reporting none.
- **Defensive JSON Parsing in `SimpleJson`**: Malformed numbers (`-`, `1.`, `1e`, `-1.5e-`) and truncated or non-hexadecimal `\u` escapes now fail with a positioned `IllegalArgumentException` instead of leaking `NumberFormatException`; non-ASCII digits are no longer routed into the number parser.
- **Unbounded JVM Memory Reporting**: `MemoryUsageInfo` now reports `maxMb` and `usedPercent` as `-1` when JMX exposes no upper bound (`max == -1`, e.g. non-heap memory or an unbounded pool such as Metaspace) instead of substituting committed bytes as the limit; `jvm-mcp memory` renders those quotas as `unbounded` (with `N/A` percent where a ratio is shown). A `max` of `0` remains a real numeric bound and existing bounded output is unchanged.

### Removed
- **Redundant Scripts**: Removed obsolete `scripts/install.sh` and duplicate `.github/homebrew/jvm-mcp.rb`.

### Security
- **PostgreSQL JDBC SSRF & RCE Hardening**: Implemented canonical URI validation in `PostgresSchemaReader`:
  - Rejects `userinfo` evasion attempts and multi-host syntax.
  - Enforces loopback host resolution (`localhost`, `127.0.0.1`, `::1`).
  - Strips dangerous driver properties (`socketFactory`, `sslrootcert`, `sslkey`, `sslpassword`, `options=`).
  - Sanitizes SQL text in slow query reports to redact embedded passwords.
- **ReDoS Mitigation**: Hardened `GlobMatcher` by collapsing consecutive wildcards (`*+` -> `*`) and bounding maximum pattern length to 256 characters.
- **JSON Recursion Boundary**: Implemented `MAX_SERIALIZATION_DEPTH = 100` in `SimpleJson` to guard against `StackOverflowError` caused by cyclic object graphs.

---

## [1.0.1] - 2026-10-09

### Added
- Multi-OS GitHub Actions release matrix compiling stripped JREs via `jlink` (Linux/macOS) and `jpackage` app-images (Windows).
- Universal installation script `install.sh` for one-command installation via `curl | bash`.
- Homebrew formula specification for multi-architecture macOS and Linux installation.

### Fixed
- Fixed IPv6 vs IPv4 loopback resolution timeouts in MockWebServer during GitHub Actions CI runs.
- Guarded JMX client connections with `try-with-resources` to prevent file descriptor leaks.

---

## [1.0.0] - 2026-10-09

### Added
- Core Attach API discovery engine (`JvmAttachService`) detecting local JVM processes, PIDs, and frameworks (Spring Boot, Quarkus, Micronaut).
- Memory inspection engine (`MemoryMXBeanClient`) reporting heap/non-heap regions, GC pauses, and allocation pressure.
- Thread diagnostics engine (`ThreadMXBeanClient`) reporting thread states, full stack dumps, and detecting circular deadlocks.
- Spring Boot ApplicationContext inspection (`SpringBeansClient`) listing beans, autowired dependencies, and initialization scopes via dynamic JMX.
- HikariCP connection pool diagnostics (`HikariMXBeanClient`) analyzing pool saturation, active connections, and clock leap heuristics.
- PostgreSQL schema inspector (`PostgresSchemaReader`) reporting table structures, row estimates, missing indexes, and slow queries.
- Remote Actuator client (`ActuatorClient`) querying `/health`, `/metrics`, and `/startup` endpoints with Basic/Bearer auth support.
- In-house JSON-RPC 2.0 stdio server (`ServeCommand`) implementing the Model Context Protocol (MCP).
- Terminal CLI interface powered by Picocli (`list`, `memory`, `threads`, `beans`, `pg`, `actuator`, `serve`).
