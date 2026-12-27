# JVM-MCP

> **Self-contained Java 21 Model Context Protocol (MCP) server with zero runtime framework overhead.**  
> Provide Claude, Cursor, and AI coding assistants with real-time runtime context on memory, threads, Spring beans, and database connection pools without modifying target application code.

[![CI](https://github.com/oscarbol09/jvm-mcp/actions/workflows/ci.yml/badge.svg)](https://github.com/oscarbol09/jvm-mcp/actions/workflows/ci.yml)
[![Java Version](https://img.shields.io/badge/Java-21+-007396?logo=openjdk&logoColor=white)](https://jdk.java.net/21/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Interactive Playground](https://img.shields.io/badge/Interactive_Playground-Live_Simulator-blue?logo=googlechrome&logoColor=white)](https://oscarbol09.github.io/jvm-mcp/)

> 🎮 **Try the Interactive Playground:** Experience JVM-MCP directly in your browser without installing anything at [oscarbol09.github.io/jvm-mcp](https://oscarbol09.github.io/jvm-mcp/). Inspect live JSON-RPC 2.0 stdio traffic, deadlocks, Old Gen memory pressure, and HikariCP connection pools.

---

## Table of Contents

- [Why This Exists](#why-this-exists)
- [How It Works](#how-it-works)
- [Quickstart: MCP Client Setup](#quickstart-mcp-client-setup)
- [CLI Usage](#cli-usage)
- [Exposed MCP Tools](#exposed-mcp-tools)
- [Architectural Principles](#architectural-principles)
- [Security & Defense Boundaries](#security--defense-boundaries)
- [Platform & Runtime Compatibility Matrix](#platform--runtime-compatibility-matrix)
- [Known Limitations and Trade-offs](#known-limitations-and-trade-offs)
- [Contributing & Governance](#contributing--governance)
- [License](#license)

---

## Why This Exists

When debugging backend Java services with LLMs, static source code only tells half the story:
1. Deadlocks, thread starvation, and runaway thread allocations cannot be deduced purely from code syntax.
2. Memory leaks in Old Gen or sudden allocation spikes in Eden require live heap inspection.
3. Spring Boot bean initialization orders and active HikariCP pool saturation require dynamic runtime context.

Existing tools require heavy external APM agents, modifying `pom.xml` files to expose open Actuator/JMX endpoints, or manually running `jstack` / `jcmd` in a terminal and copy-pasting megabytes of unformatted text into prompts.

**JVM-MCP** attaches locally to target JVM processes using the standard JDK Attach API (`com.sun.tools.attach`), dynamically exposes diagnostic data over the standardized Model Context Protocol (JSON-RPC 2.0 stdio), and requires **zero modifications** to target applications.

---

## How It Works

Distributed as a standalone multi-platform bundle with a stripped custom runtime via `jlink`/`jpackage`. No pre-installed JDK is required on the client machine.

```text
+-----------------------------------------+
|      Claude Desktop / Cursor / IDE      |
+-----------------------------------------+
                     | JSON-RPC 2.0 (stdio)
                     v
+-----------------------------------------+
|               jvm-mcp                   | (Virtual Threads, < 150ms cold start)
+-----------------------------------------+
                     | Attach API / Dynamic JMX
                     v
+-----------------------------------------+
|       Target Java App (PID 45231)       | (Zero modifications or dependencies)
+-----------------------------------------+
```

---

## Installation

Pre-built standalone distributions include a minimal modular JRE via `jlink` (Linux/macOS) and `jpackage` (Windows). No pre-installed JDK is required on the host system.

### Recommended: Automated One-Line Installers

#### Linux & macOS
```bash
curl -fsSL https://raw.githubusercontent.com/oscarbol09/jvm-mcp/main/install.sh | bash
```
*Options supported: `--version <v1.1.0>`, `--uninstall`, `--install-dir <dir>`, `--bin-dir <dir>`.*

#### Windows (PowerShell)

Quick install:
```powershell
irm https://raw.githubusercontent.com/oscarbol09/jvm-mcp/main/install.ps1 | iex
```

Custom installation with arguments (specific version or custom directory):
```powershell
& ([scriptblock]::Create((irm https://raw.githubusercontent.com/oscarbol09/jvm-mcp/main/install.ps1))) -Version 1.2.0 -InstallDir "$env:LOCALAPPDATA\jvm-mcp"
```

---

### Package Managers

#### Homebrew (macOS & Linux)
```bash
brew tap oscarbol09/tap
brew install jvm-mcp
```
*(Or direct formula install: `brew install https://github.com/oscarbol09/jvm-mcp/releases/latest/download/jvm-mcp.rb`)*

#### Scoop (Windows)
```powershell
scoop bucket add oscarbol09 https://github.com/oscarbol09/homebrew-tap.git
scoop install jvm-mcp
```
*(Or single-step direct install: `scoop install https://raw.githubusercontent.com/oscarbol09/homebrew-tap/main/bucket/jvm-mcp.json`)*

---

### Verification: First Step After Installation

Immediately after installation, run the diagnostic tool to verify Java HotSpot runtime compatibility, user process boundaries, and Dynamic Attach API capabilities:

```bash
jvm-mcp doctor
```

Expected output:
```text
JVM-MCP Doctor
--------------
OS Name:       Linux / macOS / Windows
[OK] Java version 21 meets the minimum requirement (Java 21+).
[OK] HotSpot-compatible JVM detected. Dynamic Attach API fully supported.
[OK] Attach API is functioning.
[OK] Found local Java processes accessible to user.

Your system is ready to use JVM-MCP.
```

---

### Operating System Permissions & Troubleshooting

| Platform / Environment | Requirement & Operational Guidance |
| :--- | :--- |
| **All Platforms (User Isolation)** | Target JVM processes must run under the **same operating system user** as `jvm-mcp`. For security reasons, cross-user process attachment is blocked by JVM runtime specifications. |
| **Linux (`ptrace_scope`)** | Linux kernel YAMA restrictions may restrict dynamic attachment. Ensure `/proc/sys/kernel/yama/ptrace_scope` is `0` or grant `CAP_SYS_PTRACE`. |
| **Docker Containers** | When monitoring processes inside containers, run with `--pid=host` to share the host process namespace and `--cap-add=SYS_PTRACE`. |
| **macOS (SIP & Hardened Runtime)** | macOS process security requires `jvm-mcp` to run under the same interactive user session. |
| **Headless Spring Boot (no Attach API)** | When dynamic Attach API is restricted by environment security policies, use the **Actuator tools** (`get_actuator_health`, `get_actuator_metrics`, `get_actuator_startup`) over HTTP/HTTPS — to a base URL whose host resolves only to loopback addresses (SSRF protection) — without requiring local Attach API access. |

---

### Updating & Uninstallation

#### Updating
- **Linux & macOS**: Re-run the installer: `curl -fsSL https://raw.githubusercontent.com/oscarbol09/jvm-mcp/main/install.sh | bash`
- **Homebrew**: `brew update && brew upgrade jvm-mcp`
- **Windows (PowerShell)**: Re-run: `irm https://raw.githubusercontent.com/oscarbol09/jvm-mcp/main/install.ps1 | iex`
- **Scoop**: `scoop update jvm-mcp`

#### Uninstallation
- **Linux & macOS**:
  ```bash
  curl -fsSL https://raw.githubusercontent.com/oscarbol09/jvm-mcp/main/uninstall.sh | bash
  # Or: ./install.sh --uninstall
  ```
- **Windows (PowerShell)**:
  ```powershell
  irm https://raw.githubusercontent.com/oscarbol09/jvm-mcp/main/uninstall.ps1 | iex
  # Or: .\install.ps1 -Uninstall
  ```
- **Homebrew**: `brew uninstall jvm-mcp`
- **Scoop**: `scoop uninstall jvm-mcp`

---

### Alternative Channels

#### Docker / OCI Container (GHCR)

The official container image runs the same CLI and MCP server as the standalone archives. The Spring Boot Actuator and PostgreSQL tools keep the same SSRF loopback-only policy inside the container: a target URL whose host does not resolve to a loopback address is refused.

```bash
docker run -i --rm ghcr.io/oscarbol09/jvm-mcp:1.2.0 serve
```

> **Note on Local Targets**: The container runs under an unprivileged user (`jvmuser`, UID 10001) with a minimal JRE. Dynamic Attach API inspection of host processes from inside Docker requires host PID namespace sharing (`--pid=host`), `CAP_SYS_PTRACE`, and matching user boundaries. An Actuator or PostgreSQL service listening on the host's loopback is only reachable from the container with `--network=host`; a target on any other host is refused. For local JVM introspection, pre-compiled standalone archives or native installers are recommended.

#### Pre-Compiled Standalone Archives

Download release packages and corresponding `.sha256` checksums from [GitHub Releases](https://github.com/oscarbol09/jvm-mcp/releases):

| Platform / Architecture | Archive Name | Runtime Packaging |
| :--- | :--- | :--- |
| Linux (x86_64 / amd64) | `jvm-mcp-linux-amd64.tar.gz` | Modular JRE (`jlink`) + symlink-safe launcher |
| Linux (ARM64 / aarch64) | `jvm-mcp-linux-aarch64.tar.gz` | Modular JRE (`jlink`) + symlink-safe launcher |
| macOS (Apple Silicon ARM64) | `jvm-mcp-macos-aarch64.tar.gz` | Modular JRE (`jlink`) + symlink-safe launcher |
| macOS (Intel x86_64) | `jvm-mcp-macos-amd64.tar.gz` | Modular JRE (`jlink`) + symlink-safe launcher |
| Windows (x86_64 / amd64) | `jvm-mcp-windows-amd64.zip` | Standalone application image (`jpackage` .exe) |

Verify checksum and unpack:
```bash
# Example for Linux
sha256sum -c jvm-mcp-linux-amd64.tar.gz.sha256
tar -xzf jvm-mcp-linux-amd64.tar.gz
./jvm-mcp --version
```

#### Building From Source (Developers)

Requires JDK 21+ and Git:
```bash
git clone https://github.com/oscarbol09/jvm-mcp.git
cd jvm-mcp
./mvnw clean package -DskipTests

# Run the packaged fat JAR directly:
java -jar mcp-server/target/jvm-mcp-server-1.2.0.jar --version
```

---

## Quickstart: MCP Client Setup

### Claude Desktop

Add `jvm-mcp` to your `claude_desktop_config.json`:

```json
{
  "mcpServers": {
    "jvm-mcp": {
      "command": "jvm-mcp",
      "args": ["serve"]
    }
  }
}
```

*(If running from the repository fat JAR directly: `"command": "java", "args": ["-jar", "/path/to/jvm-mcp-server-1.2.0.jar", "serve"]`)*

> [!TIP]
> **Single-Target Mode (`--attach`, `--restrict-pid`, `--actuator`, `--pg`)**: If your AI pair-programming workflow focuses on a specific local application or service, pass defaults directly in `args`:
> ```json
> "args": ["serve", "--attach", "45231", "--restrict-pid"]
> ```
> or `"args": ["serve", "--actuator", "http://localhost:8080", "--pg", "jdbc:postgresql://localhost:5432/mydb"]`.
> When configured, the server marks `pid` and `url` as optional in tool schemas, so AI assistants can call tools without needing to pass or ask for target parameters every time. Explicit arguments in tool calls continue to take precedence unless `--restrict-pid` is enabled (which rejects any PID other than `--attach` and filters `list_jvms`). Environment credentials (`ACTUATOR_USER`, `ACTUATOR_PASSWORD`, `ACTUATOR_TOKEN`) in `serve` are bound strictly to the origin configured via `--actuator`, and PostgreSQL environment credentials (`PGUSER`, `PG_USER`, `PGPASSWORD`, `PG_PASSWORD`) are bound strictly to the target configured via `--pg`; both are omitted otherwise.

### Cursor / Windsurf

1. Open **Settings > Features > MCP**.
2. Click **+ Add New MCP Server**.
3. Name: `jvm-mcp`
4. Type: `command`
5. Command: `jvm-mcp serve`

Once configured, ask your AI: *"What Java processes are running?"* or *"Analyze the memory and detect deadlocks in PID 12345"*.

---

## CLI Usage

`jvm-mcp` doubles as a standalone diagnostic terminal CLI for local inspection:

```bash
# Verify local environment readiness and Attach API permissions
jvm-mcp doctor

# Discover running Java processes and frameworks
jvm-mcp list

# Inspect memory pools, GC pauses, and heap histogram (add --histogram for class histogram, --json for JSON)
jvm-mcp memory <pid> [--histogram] [--top=<n>] [--all] [--json]

# Diagnose thread states and detect deadlocks (add --top-cpu, --dump, --deadlocks, --blocked, --json, or --virtual for Loom)
jvm-mcp threads <pid> [--top-cpu] [--dump] [--deadlocks] [--blocked] [--virtual] [--json]

# Inspect Spring Boot ApplicationContext beans
jvm-mcp beans <pid> --filter "*Service*"

# Introspect PostgreSQL schema and find missing indexes via JDBC
jvm-mcp pg --url "jdbc:postgresql://localhost:5432/mydb" --action missing-indexes

# Query Spring Boot Actuator endpoints (loopback-only target)
jvm-mcp actuator --url "http://localhost:8080" metrics

# Run MCP stdio server with optional defaults and strict target bindings
jvm-mcp serve [--attach <pid>] [--restrict-pid] [--actuator <url>] [--pg <url>]
```

`serve --attach` accepts positive PIDs up to `Long.MAX_VALUE` and validates the
attachment before starting. A supplied `--actuator` URL is validated at startup
using the same HTTP(S) and localhost/literal-loopback checks as Actuator tools;
validation does not require the endpoint to be reachable. Nonpositive PIDs or
rejected URLs exit with code 1 before serving; malformed or overflowing PID arguments return
Picocli usage exit code 2. JVM shutdown closes the tool registry, allowing
active tool executions the existing bounded shutdown grace period. Normal exits
unregister the shutdown hook.

The memory pressure summary reports heap and Metaspace/Class Space utilization
separately. The pressure level follows the most saturated bounded pool, so a
critical Metaspace reading remains visible even when heap utilization is low.

When using `--json` with `jvm-mcp memory --histogram`, the output produces a
structured JSON document containing both the `summary` and the `histogram`.
The histogram includes a `liveOnly` field describing which object population was
counted. By default, live-only histograms can trigger a full stop-the-world GC on
HotSpot. Pass `--all` to include unreachable objects and avoid that GC:

```bash
jvm-mcp memory <pid> --histogram --all
```

The MCP `get_heap_histogram` tool exposes the same choice through
`liveOnly: false`; the default `true` preserves the existing live-object
semantics.

When using `--json` with `jvm-mcp threads`, the output serializes the specific
diagnostic model selected by `--dump`, `--deadlocks`, `--top-cpu`, or `--blocked`,
or a combined `{ "blockedThreads", "threadDump" }` object when `--dump` is paired with an explicit `--threshold-ms`.

When Spring bean discovery is unavailable, `jvm-mcp beans` exits with code 1 and
writes the failure reason and remediation advice to stderr, including with `--json`.
Successful discovery with no matching beans still exits with code 0.

For `jvm-mcp beans --actuator <url>`, use an HTTP or HTTPS URL whose host resolves
only to loopback addresses, such as `http://127.0.0.1:8080`. Userinfo credentials,
query parameters, and fragments are rejected; use the Actuator authentication
options or environment variables for credentials instead. Surrounding whitespace
and trailing slashes are removed. A base URL such as `http://localhost:8080/app///`
tries `/app/actuator/beans` followed by `/app/beans`; a full URL ending in `/beans`
(including trailing slashes) is used directly. Invalid URLs exit with code 1 and
an explicit validation error on stderr, with no success output or stack trace,
including when `--json` is specified.

---

## Exposed MCP Tools

The server exposes 15 diagnostic tools to AI assistants:

| Tool Name | Description | Arguments |
| :--- | :--- | :--- |
| `list_jvms` | Lists running JVMs with PID, display name, and detected framework (Spring Boot, Quarkus, Micronaut). | *None* |
| `get_memory_summary` | Live heap/non-heap regions, GC pauses, and memory pressure. | `pid` (integer, minimum 1) |
| `get_heap_histogram` | Top class instance counts and memory consumption. Live-only mode triggers a full stop-the-world GC on HotSpot; set `liveOnly=false` to avoid that GC and include unreachable objects. | `pid` (integer, minimum 1), `limit` (integer, optional, default 100, range 1..1000), `liveOnly` (boolean, optional, default `true`) |
| `get_thread_diagnostics` | One JSON object with `summary`, `deadlocks`, and `topCpuThreads`: thread states breakdown, deadlock detection, top CPU consumer ranking, and opt-in virtual threads summary (Java 21+). | `pid` (integer, minimum 1), `includeVirtualThreads` (boolean, optional, default `false`), `topCpuLimit` (integer, optional, default 5, max 100) |
| `get_thread_dump` | Thread dump with lock stack traces; platform-only by default, opt-in virtual-thread details on Java 21+. | `pid` (integer, minimum 1), `includeVirtualThreads` (boolean, optional, default `false`) |
| `get_blocked_threads` | Finds threads currently `BLOCKED` on intrinsic monitor locks, optionally filtering by a non-negative blocked duration threshold. Uses bounded shallow snapshots, fetching full stacks only for blocked candidates. | `pid` (integer, minimum 1), `threshold_ms` (integer, optional, default `0`, minimum 0) |
| `list_spring_beans` | Paginated Spring beans by context via JMX/Actuator, with `totalBeans` and `truncated`; `summary` returns per-context counts and top 10 packages instead. | `pid` (integer, minimum 1), `filter` (string, optional), `limit` (integer, optional, default 200, max 2000), `offset` (integer, optional, default 0, range 0..2147483647), `summary` (boolean, optional) |
| `get_bean_detail` | Detailed metadata, autowired dependencies, and scope of a bean. | `pid` (integer, minimum 1), `beanName` (string) |
| `list_hikari_pools` | HikariCP pool metrics, active/idle connections, and leak warnings. Returns a note when no HikariCP MBeans are registered. | `pid` (integer, minimum 1) |
| `inspect_pg_schema` | PostgreSQL table schema, columns, row estimates, and foreign keys, including the referenced schema. | `url` (string), `user` / `password` (string, optional), `schema` (string, optional) |
| `find_missing_indexes` | High sequential scan tables with low index usage via `pg_stat_user_tables`. | `url` (string), `user` / `password` (string, optional), `schema` (string, optional), `minTableSizeMb` (integer, optional, default 1, range 0..8796093022207) |
| `find_slow_queries` | Query profiles from `pg_stat_statements`, ranked by cumulative execution time. Reports total, mean, and maximum execution times in milliseconds. | `url` (string), `user` / `password` (string, optional), `limit` (integer, optional, default 20, range 1..100) |
| `get_actuator_health` | Recursively parsed Spring Boot `/actuator/health` component status. | `url` (string) |
| `get_actuator_metrics` | Batch or individual diagnostic metric values from `/actuator/metrics`. | `url` (string), `metrics` (string, optional, max 50 comma-separated names) |
| `get_actuator_startup` | Startup timeline and slowest beans from `/actuator/startup`. | `url` (string) |

Every tool publishes a human-readable `title` and an object `inputSchema` with
`additionalProperties: false`. Integral parameters use `integer` with the runtime
bounds and defaults; PID and blocked-duration values are capped at `Long.MAX_VALUE`.
A configured default PID is included in the schema. These schemas guide clients;
runtime parsing retains numeric-string support and limit clamping, and does not
reject unknown keys solely because of `additionalProperties: false`.

Tool annotations use `readOnlyHint: true` for `list_jvms`, PostgreSQL inspection,
and Actuator GET requests. PID-based JVM diagnostics and Spring bean inspection
use `readOnlyHint: false`, `destructiveHint: false`, and `idempotentHint: false`:
JMX access may start a management agent, thread diagnostics may enable monitoring,
and live heap histograms may trigger a full GC. Virtual-thread inspection may also
create temporary diagnostic files. These conservative hints describe diagnostic
side effects; they do not imply application-data writes.

`openWorldHint` is true for PostgreSQL, Actuator, and Spring bean inspection (which
can discover beans over HTTP), and false for JVM diagnostics. Titles and annotations
are additive metadata fields; clients that negotiate `2024-11-05` may ignore them.
Annotations are hints, not authorization controls or guarantees of side-effect-free
execution.

The server supports MCP protocol revisions `2026-07-28` and `2024-11-05`. On
`initialize` it answers with the version the client requests when that version is
supported, and falls back to `2024-11-05` for a missing or unknown version. Clients
can also call `server/discover` without initializing: it returns
`supportedVersions` (`["2026-07-28", "2024-11-05"]`), the `tools` capability, server
info under `_meta` and short instructions. `tools/list` and `tools/call` also work
without a prior `initialize` handshake, for stateless `2026-07-28` clients.

PostgreSQL tools resolve credentials from explicit `user` / `password` arguments first,
then `PGUSER` / `PGPASSWORD`, then the legacy `PG_USER` / `PG_PASSWORD` aliases.
An explicitly set empty credential is preserved. The required JDBC `url` determines
the target database; if it omits the database path, `PGDATABASE` is used, falling back
to `PG_DATABASE` only when the canonical variable is unset. With neither variable set,
the URL is passed through unchanged.

`list_spring_beans` sorts contexts by id and beans by name, then applies `offset` and
`limit` across all contexts. Out-of-range values are clamped to the allowed range.

`get_bean_detail` matches literal bean names and aliases, preferring exact case-sensitive
matches and using a case-insensitive fallback only when unambiguous. Its report builder
retains only matching candidates across contexts. HTTP discovery still downloads and
parses the full Actuator payload; unrelated bean-detail records are not constructed.

When Spring bean discovery fails (e.g. Spring Boot JMX MBeans are disabled and Actuator HTTP endpoints are unreachable), `list_spring_beans` returns `{ "isError": true, "content": [...] }` with an actionable diagnostic remediation guide instead of returning an empty list as a successful result.

`list_hikari_pools` returns a `pools` array plus an optional `note`. When HikariCP MBeans are not registered (the Spring Boot default), `pools` is empty and `note` explains how to expose them:

```json
{
  "pools": [],
  "note": "No HikariCP MBeans registered. Enable spring.datasource.hikari.register-mbeans=true or use get_actuator_metrics with hikaricp.connections.*"
}
```

When pools are available, `pools` contains the existing per-pool metrics and `note` is `null`.

PostgreSQL tools share an LRU cache of up to five reusable connection pools. Evicted pools
remain open until their in-flight connection acquisitions and database calls finish, so
the total number of live pools can temporarily exceed five. They close when the last call
releases its connection; JVM shutdown also cleans up cached and retired pools.

Missing-index analysis flags tables with more than 100 sequential scans and 10,000 tuples
read when sequential scans exceed twice the index scans, or index scan statistics are absent.
These are heuristic candidates for investigation, not proof that an index is missing.
Table size includes TOAST storage but excludes indexes, and defaults to a minimum of
1 MiB (1,048,576 bytes).
Set `minTableSizeMb` to `0` to include smaller tables, or choose a higher whole-number
threshold to filter them out. The CLI exposes the same setting:

```bash
jvm-mcp pg --url "jdbc:postgresql://localhost:5432/mydb" --action missing-indexes --min-table-size-mb 0
```

Java callers can use `findMissingIndexes(schemaName, minTableSizeBytes)` for a threshold in bytes.

Slow-query analysis returns the 20 statements with the highest cumulative execution time by default.
Set `limit` (or `--limit` on the CLI) to return between 1 and 100 of them:

```bash
jvm-mcp pg --url "jdbc:postgresql://localhost:5432/mydb" --action slow-queries --limit 5
```

---

## Architectural Principles

- **Virtual Threads & Thread-Safe Stdio:** Each incoming JSON-RPC request executes on a dedicated Java 21 Virtual Thread (`Executors.newVirtualThreadPerTaskExecutor()`). Outbound `stdout` writes are synchronized on a dedicated monitor lock to prevent frame interleaving.
- **Dynamic JDK Management Agent:** JMX access first checks the target JVM's `com.sun.management.jmxremote.localConnectorAddress` agent property. If no address is available, it calls `VirtualMachine.startLocalManagementAgent()` and rechecks the property. If the address still cannot be resolved, the connection fails with a diagnostic. No `management-agent.jar` fallback is used.
- **Zero Runtime Framework Overhead:** Operates with no heavy web or application frameworks (no Spring Boot runtime, Quarkus, Netty, Jackson, or reactive engines). It uses a lightweight custom JSON-RPC engine (`SimpleJson`), native JDK `HttpClient`, and Picocli for CLI execution, ensuring a cold start under 150ms.

---

## Security & Defense Boundaries

1. **OS Process Boundary & Privileged Access Control:** Enforces numeric PID validation (> 0), process liveness checks, and OS user matching (`ProcessHandle.info().user()`). Cross-user attachment without operating system elevation is strictly rejected.
2. **Automatic Sensitive Data Redaction:** All diagnostic tool outputs and execution error messages returned over MCP are filtered through `SensitiveDataRedactor` to sanitize Bearer tokens, Basic credentials, passwords, API keys, embedded JDBC passwords, and JWTs.
3. **Actuator SSRF & Path Traversal Mitigation:** Enforces strict `http`/`https` scheme validation, disables HTTP redirect following (`followRedirects: NEVER`) to eliminate cloud metadata/internal network pivoting, and rejects directory traversal in endpoints.
4. **PostgreSQL JDBC Hardening & Schema Validation:** Enforces `jdbc:postgresql://` protocol, validates loopback resolution, strips unsafe driver properties (`socketFactory`, `sslrootcert`, `options`), and validates schema names against standard SQL identifier patterns to prevent SQL injection.
5. **Resource Bounding & Execution Timeouts:** Heap histograms accept limits from 1 to 1,000 entries (default 100; parsing capped at 100,000 lines), arguments are bounded via `ToolArgs`, and all tool invocations execute with an enforced 15-second virtual thread timeout.
6. **ReDoS & Recursion Guards:** Sanitizes glob wildcards in `GlobMatcher` to prevent quadratic backtracking and bounds `SimpleJson` recursion depth to 100.

When stdin closes, the stdio server waits for accepted requests for up to the configured
tool timeout plus five seconds (20 seconds by default), returning sooner when all responses
finish. Remaining work is interrupted after this grace period. Unexpected dispatch and
response serialization failures produce a minimal JSON-RPC internal error (`-32603`)
with the original valid request ID; notifications remain silent. Malformed JSON still
produces a parse error (`-32700`). Delivery cannot be guaranteed if stdout is disconnected
or a request exceeds the shutdown grace period.

---

## Platform & Runtime Compatibility Matrix

| Runtime Environment | Architecture / Vendor | Status | Operational Notes |
| :--- | :--- | :--- | :--- |
| **Linux** | x86_64, aarch64 | Supported | Standard HotSpot Attach API. If `yama/ptrace_scope` is >= 1, non-child attach requires matching UID or `CAP_SYS_PTRACE`. Resolves relative JAR paths via `/proc/<pid>/cwd` when available. |
| **macOS** | Apple Silicon (aarch64), Intel (x86_64) | Supported | Native `jlink` minimal runtime distribution. |
| **Windows** | x86_64 | Supported | Self-contained `.exe` image via `jpackage`. |
| **OpenJDK / HotSpot** | Temurin, Corretto, Zulu, Oracle, Liberica, GraalVM | Full Support | Standard `jdk.attach` implementation with dynamic local management agent. Inactive connectors cleanly recycled on failure; Java version inferred from executable path. |
| **IBM Semeru / OpenJ9** | OpenJ9 / IBM J9 | Experimental | OpenJ9 uses `com.ibm.tools.attach`. Use Actuator HTTP mode if Attach API fails. |
| **Docker Containers** | Isolated namespaces | Conditional | Cross-namespace attach requires `--pid=host` or running `jvm-mcp` inside the container. Alternatively use Actuator mode. |

---

## Known Limitations and Trade-offs

- **Relative JAR Framework Detection:** Relative JAR paths are resolved against the target JVM's working directory when available (on Linux via `/proc/<pid>/cwd`). Otherwise, including on Windows and macOS, detection tries the path relative to jvm-mcp's own working directory. This is a best-effort fallback: different working directories can result in a missing JAR or inspection of a different same-named JAR. Missing or unreadable JARs retain class-name-based detection and otherwise fall back to `PLAIN_JAVA`.
- **Container Boundaries:** Direct host attachment across isolated Docker container namespaces fails due to separate PID and IPC namespaces. Attach from within the container namespace, use `--pid=host`, or use Actuator HTTP mode (`jvm-mcp actuator --url ...`).
- **Virtual Threads Visibility (Project Loom):** Standard platform thread metrics leverage `ThreadMXBean`; thread summaries and dumps are platform-only by default. For Java 21+ targets, opt-in virtual-thread summaries/details via `jvm-mcp threads <pid> --virtual` (including `--dump --virtual`) and `get_thread_diagnostics(includeVirtualThreads: true)` / `get_thread_dump(includeVirtualThreads: true)`. The target's `java.specification.version` must be known and 21+; unknown or pre-21 targets skip virtual-thread data. Diagnostic JSON files larger than 16 MiB are rejected before parsing and surface an error; this does not bound creation of the file itself. Full continuous carrier thread mapping and JVMTI state tracing are tracked under issue [#10](https://github.com/oscarbol09/jvm-mcp/issues/10).
- **Jlink / Jpackage Bundling:** GraalVM Native Image was evaluated and rejected because `jdk.attach` dynamically loads HotSpot C++ native libraries (`libattach.so` / `attach.dll`), violating Closed-World AOT assumptions. We distribute minimal bundles containing a stripped modular JRE via `jlink` (Linux/macOS) and `jpackage` app images (Windows), maintaining cross-platform parity with startup times under 150ms.

---

## Contributing & Governance

- [Discussions](https://github.com/oscarbol09/jvm-mcp/discussions): Ask questions, share MCP setups, and brainstorm ideas.
- [ROADMAP.md](ROADMAP.md): Milestones and active development phases.
- [CONTRIBUTING.md](CONTRIBUTING.md): Local environment setup, module architecture, and guide for adding MCP tools.
- [SECURITY.md](SECURITY.md): Vulnerability reporting policy and defense boundaries.
- [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md): Community standards (Contributor Covenant).

---

## License

This project is licensed under the terms of the **MIT License**. See the [`LICENSE`](LICENSE) file for details.

Copyright (c) 2026 oscarbol09 / JVM-MCP Contributors.
