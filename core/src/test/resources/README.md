# Core Test Resource Fixtures

This directory contains deterministic, non-production test fixtures used by the `jvm-mcp-core` test suite. None of these artifacts contain production secrets or executable agent bytecode.

## `actuator-test-keystore.p12`

- **Size:** 2,580 bytes
- **Format:** PKCS12 keystore containing a single self-signed X.509 certificate and RSA-2048 private key (`SHA384withRSA`)
- **Contents / Metadata:**
  - Alias: `test`
  - Keystore & key password: `changeit`
  - Subject / Issuer: `CN=localhost`
  - Subject Alternative Name (SAN): `DNS:localhost`, `IP:127.0.0.1`
- **Purpose:** Loaded strictly from classpath (`/actuator-test-keystore.p12`) by `ActuatorClientTest` and `ActuatorProbeTest` to spin up an in-process loopback `HttpsServer` for TLS protocol negotiation tests.
- **Reproducible generation command:**

```bash
keytool -genkeypair \
  -alias test \
  -keyalg RSA \
  -keysize 2048 \
  -sigalg SHA384withRSA \
  -dname "CN=localhost" \
  -ext "SAN=dns:localhost,ip:127.0.0.1" \
  -validity 36500 \
  -storetype PKCS12 \
  -keystore core/src/test/resources/actuator-test-keystore.p12 \
  -storepass changeit \
  -keypass changeit
```

## `agent/jvm-mcp-agent.jar`

- **Size:** 46 bytes
- **Contents:** Synthetic ASCII dummy placeholder (`PKdummy-jvm-mcp-agent-jar-content-for-testing\n`), prefixed with `PK` to mimic a ZIP/JAR magic header without containing valid ZIP archives or executable Java bytecode.
- **Purpose:** Deterministic placeholder fixture scoped in `.gitleaks.toml` so test-resource scans and fixture lookups remain predictable without shipping compiled binaries in source control.
