# Build, configuration and verification

Read this before building, running tests, changing dependencies, changing a configuration knob or updating verification instructions.

## Stack and build

The project targets Java 21, Gradle 9.3.1, Spring Boot 4.2.0 and Spring AI 2.1.0. Verify actual versions in `gradle/libs.versions.toml` and change dependencies through the version catalog. `bootJar` produces `build/libs/loki-mcp-server.jar`. Use the checked-in wrapper for builds.

```powershell
.\gradlew.bat classes
.\gradlew.bat test
.\gradlew.bat test --tests '<fully qualified test class>'
.\gradlew.bat bootJar
.\gradlew.bat build
.\gradlew.bat integrationTest --console=plain
java -jar build/libs/loki-mcp-server.jar
```

On Linux/macOS use `./gradlew`. Check that a suitable JDK and Docker are installed before assuming they are available. This development machine has previously supplied Java 21 from `C:\Program Files\BellSoft\LibericaJDK-21`; the project does not hard-code that path.

The jar waits for JSON-RPC on stdin. Keep stderr separate from stdout when an MCP client is attached. Logs go to stderr and `~/.loki-mcp-server/logs/loki-mcp-server.log`; `LOKI_MCP_DATA_DIR` changes the data directory. `LOKI_MCP_CONNECTIONS_FILE` changes the external connection file. The only `application.yml` defaults are local server settings and the MCP instructions; connection credentials and addresses remain external. See [connections-agent.md](connections-agent.md).

The Dockerfile builds `bootJar` with Java 21 in a separate stage and runs it with Java 21 as UID 10001. `compose.yaml` builds the same image locally and bind-mounts the host data directory at `/data`. See [Docker](../README.md#docker) for launch commands. For packaging changes, build the image and verify MCP initialization and tool discovery through `docker compose run --rm -T`, using a test connection file in the mounted directory.

## Verification by risk

For documentation-only changes, check links, the instruction index, consistency with code and Git, and the diff. Do not create tests that merely restate prose. For code changes, run focused tests related to the change. Public tool-contract changes also require text-output and stdio interaction checks. Once a check succeeds, do not repeat it without new changes or a concrete remaining risk.

The regular `test` task depends on `bootJar` and uses mocks, loopback HTTP or an in-process SSH server only. `StdioSmokeTest` starts the jar as a separate process and checks initialization, instructions, concurrent pings and calls, all five text tools, errors, response budgets, one export, refusal of an invalid file, default and override configuration paths, clean stdout and absence of secrets. Client transport tests are `LokiHttpClientTest` and `LokiResponseDecoderTest` (`--tests 'ru.it_spectrum.ai.loki.mcp.client.*'`); SSH directory access is covered by `SshDirectoryLogReaderTest`. Query, export and budget checks should cover identical timestamps, several streams, real duplicates, large stack traces, Unicode and the minimum response budget.

`integrationTest` is opt-in, requires Docker and pinned `grafana/loki:2.6.1` and `grafana/loki:3.6.0`, and ingests only into its own containers. A missing Docker is a failing task, not a skip; report it as an unavailable check rather than a pass. Live smoke is read-only against an explicitly configured Loki, outside build/test, with short windows and small limits:

```powershell
.\gradlew.bat bootJar
$env:LOKI_DEV_URL = "<url>"
python scripts/live_smoke/run_smoke.py --connection dev [--window now-24h] [--verbose]
```

The live script uses profiles from `examples/connections.json` and verifies that the stand URL appears neither in responses nor stderr. It needs Python 3.10+ and the standard library only. Record missing credentials or endpoints as unavailable checks. SSH directory connections need a separate manual read-only smoke against an explicitly configured target: check `discoverLogs`, `queryLogs`, `countLogs` and one `exportLogs`, and keep credentials and host paths out of the repository and diagnostics. TOFU may append the first-seen host key to the configured known_hosts file; keep that path writable and review the resulting file. Findings from real model use belong in [decisions.md](decisions.md#open-items).
