# Loki MCP Server

[![build](https://github.com/igorolv/loki-mcp-server/actions/workflows/build.yml/badge.svg)](https://github.com/igorolv/loki-mcp-server/actions/workflows/build.yml)
[![Release](https://img.shields.io/github/v/release/igorolv/loki-mcp-server?include_prereleases)](https://github.com/igorolv/loki-mcp-server/releases/latest)
[![License](https://img.shields.io/github/license/igorolv/loki-mcp-server)](LICENSE)
[![Java 21](https://img.shields.io/badge/Java-21%2B-blue?logo=openjdk)](https://adoptium.net/)
[![MCP](https://img.shields.io/badge/MCP-server-8A2BE2)](https://modelcontextprotocol.io/)
[![Glama score](https://glama.ai/mcp/servers/igorolv/loki-mcp-server/badges/score.svg)](https://glama.ai/mcp/servers/igorolv/loki-mcp-server)
[![Listed on mcpservers.org](https://mcpservers.org/badge.svg)](https://mcpservers.org/servers/igorolv/loki-mcp-server)

This stdio MCP server gives an agent five tools to read logs from Grafana Loki (2.6.1 or 3.x), local directories, remote directories over SFTP, or configured Oracle/PostgreSQL database log tables via JDBC. All sources are read-only. `exportLogs` saves matches to a new file on the machine running the MCP server.

| Tool | Purpose |
|---|---|
| listConnections | Show configured stands, operator hints and effective tool limits |
| discoverLogs | Discover Loki stream labels and values, list matching files in a directory, or inspect configured JDBC log labels |
| queryLogs | Read newest or oldest bounded pages of a LogQL log query as compact text; raw=true previews returned lines and stream labels |
| countLogs | Count matching Loki lines, directory log records or JDBC log rows, optionally grouped by label, time bucket or both |
| exportLogs | Save matching lines to a local file, raw or rendered with a template |

Choose a connection with `listConnections` and pass its name to each data tool. Use the same log query for `queryLogs`, `countLogs` and `exportLogs`. A Loki query uses stream labels such as `{app="backend"} |= "ERROR"`; a local or SFTP directory uses `file` (for example `{file="DefaultServer.log"} |= "ERROR"`); a JDBC database connection uses its configured column labels or an empty selector (for example `{service="SBP"} |= "ERROR"` or `{} |= "Exception"`).

## Why Loki-shaped access to all logs

In real environments, investigating a single incident often crosses several kinds of log storage: modern services in Grafana Loki, legacy servers writing `.log`/`.out` files on local or remote hosts, and application or integration log tables stored in Oracle or PostgreSQL. Without a unified interface, an AI agent has to switch between Loki queries, shell or SFTP file reading, and dialect-specific SQL (`XMLSERIALIZE`, `CLOB` slicing, pagination).

This server gives agents a **single, universal read-only entry point** to all of those log sources in a uniform **Loki-like model**:

- **One workflow for every stand**: the same five tools, LogQL selectors and line filters, bounded chronological pages, time/label counts, and local file export work across Loki, local/SFTP directories and database tables.
- **Standardized path to Grafana Loki**: legacy file and database logs can be investigated today as if they were already in Loki; when a stand is later migrated to real Grafana Loki, agent prompts and investigation habits stay unchanged and only `connections.json` is updated.
- **Safe boundaries**: credentials, hosts, paths, JDBC URLs and SQL stay inside operator configuration, while the agent only chooses a named connection and runs bounded read-only queries.

## Build and run

JDK 21 or newer is required; the project uses a Java 21 toolchain and the Gradle wrapper.

~~~powershell
.\gradlew.bat bootJar
java -jar build/libs/loki-mcp-server.jar
~~~

On Linux/macOS use ./gradlew. The process waits for MCP JSON-RPC on stdin. stdout is reserved for JSON-RPC; diagnostics go to stderr and ~/.loki-mcp-server/logs/loki-mcp-server.log.

A prebuilt loki-mcp-server.jar is attached to every [release](https://github.com/igorolv/loki-mcp-server/releases/latest), so building is optional.

For Claude Code, registering the jar is one command:

~~~bash
claude mcp add --scope user loki -- java -jar /path/to/loki-mcp-server.jar
~~~

### Docker

The image is published to GHCR with every release. Put `connections.json` in `~/.loki-mcp-server` on the host before running the container.

~~~bash
docker run -i --rm -v "${HOME}/.loki-mcp-server:/data" ghcr.io/igorolv/loki-mcp-server:latest
~~~

To build and run the local image from this checkout, use Docker Compose 2.24 or newer.

~~~bash
docker compose build
docker compose run --rm -T loki-mcp-server
~~~

Compose mounts `~/.loki-mcp-server` at `/data`. Set `LOKI_MCP_HOST_DATA_DIR` to use another host directory. If `connections.json` references environment variables, put them in a local `.env` file next to `compose.yaml`. With `docker run`, pass `--env-file /path/to/loki.env` or `-e VARIABLE` before the image name. For local logs outside the mounted data directory, bind-mount the log directory read-only and use its container path in `connections.json`. For SFTP logs, the container needs network access to the SSH host. The default `tofu` policy writes first-seen keys to known_hosts under the mounted data directory; `strict` can use a mounted known_hosts file or a SHA256 `hostKey`; `none` needs no file and is intended only for isolated test stands.

An MCP client can launch either command. Keep `-i` for `docker run` and `-T` for Compose so the client exchanges JSON-RPC over stdio without a pseudo-terminal. For example, Codex can launch the local Compose service from any working directory with this configuration.

~~~toml
[mcp_servers.loki]
command = "docker"
args = ["compose", "-f", "C:/git/loki-mcp-server/compose.yaml", "run", "--rm", "-T", "loki-mcp-server"]
~~~

Loki URLs must be reachable from the container. For Loki on the Docker Desktop host, use `host.docker.internal` in place of `localhost`. Relative `formatFile` paths resolve from the directory containing `connections.json` inside the container. The host data directory must be writable by the container user (UID 10001). By default, `/data/logs` and `/data/exports` are the `logs` and `exports` subdirectories of that host directory. Other absolute export paths are container paths and need their own mounts to persist on the host.

## Connections

The server reads ~/.loki-mcp-server/connections.json, or the path in LOKI_MCP_CONNECTIONS_FILE. A minimal file:

~~~json
{
  "connections": {
    "dev": {
      "description": "Development",
      "hint": "Start with {app=\"backend\"}; inspect app values with discoverLogs.",
      "url": "http://localhost:3100",
      "timezone": "Europe/Moscow",
      "serviceLabels": ["app", "container"]
    }
  }
}
~~~

The [complete example](examples/connections.json) uses environment variables for nonlocal URLs and also shows `"type": "directory"` connections (`sskv-local`, `sskv-dev`, `remote-rtk`, `remote-ssv`) for local or SFTP WebLogic logs, plus `"type": "jdbc"` connections (`db-debug-log`, `db-ws-log`) backed by read-only Oracle or PostgreSQL `SELECT` queries declared in `jdbcTargets`. A directory connection exposes only the `file` label; `discoverLogs` lists the configured files with size and modification time, and that list is not filtered by the time window. An `sshTargets` entry holds the host, user and password from environment variables and a `hostKeyPolicy`: `tofu` by default (accept and store a first-seen key, reject a changed one), `strict` (known_hosts, a SHA256 host-key fingerprint, or both), or `none` (no host-key check; isolated test stands only). hint gives the model stand specific selectors and field advice. serviceLabels names the labels used to display a service in compact lines. Optional formatFile names one JSON file with JSON profiles, plain-line patterns and an optional framePattern; see [log-formats.json](examples/log-formats.json) and [weblogic-formats.json](examples/weblogic-formats.json). Optional exportFormat sets the default template for exportLogs when the tool call omits format. The connection file may set exportRoots to restrict export destinations, and per connection limits. Authentication and tenant headers are configured per connection; URLs, directories, SSH hosts, remote paths, JDBC URLs, SQL text and credentials never appear in tool responses or diagnostics. The full format is in [docs/connections.md](docs/connections.md).

The server loads configuration strictly at startup without contacting Loki or SSH hosts or scanning log directories. An unknown field, duplicate key, missing environment variable or invalid format file stops startup with a safe configuration error. Changes require a restart.

## Using the tools

1. Call listConnections, choose a stand and use its displayed time windows, queryLogs line cap and request timeout to plan calls.
2. For Loki, call discoverLogs(connection="dev") for label names, then discoverLogs(connection="dev", label="app") for values. When combinations matter, use discoverLogs(connection="dev", match="{app=\"backend\"}") for full stream label sets or add label="namespace" for namespace values among those sets. Keep match and its window narrow; these are stream labels, not log-line counts. Widen the window on a quiet stand when appropriate.
   For a directory connection, call `discoverLogs(connection="remote-rtk", label="file")`. It lists configured files newest first, with their size and modification time.
   For a JDBC connection, call `discoverLogs(connection="db-ws-log")` for configured label columns, then `discoverLogs(connection="db-ws-log", label="service")` for distinct values in the window.
3. Use a LogQL log query with countLogs to check volume and queryLogs to read lines. For example, {app="backend"} |= "ERROR"; groupBy="time", step="1d" gives UTC-aligned 24-hour buckets, and groupBy="app,time" gives counts by app and time. On Loki a named `| regexp` capture can supply a grouping label. For directory logs, use `groupBy="file"`, `"time"` or `"file,time"`, or omit it for a total. For JDBC logs, group by any configured label, `"time"` or `"<label>,time"`, or omit it for a total. Date markers distinguish buckets across midnight.
4. Narrow the query when a page is crowded. queryLogs defaults to the newest page; order="oldest" starts at the beginning of the window. Its footer gives an end for older lines or a start for newer ones. Boundary lines can repeat, and a timestamp containing more lines than a page needs a narrower query.
5. Call exportLogs when the user asks for a file. Pass the user's destination as directory, such as `C:\tmp\logs`, or omit it for the default export directory. Omitting format uses the connection's configured `exportFormat` template, if the operator set one, and raw otherwise. For directory logs, `format="raw"` writes the records assembled by the configured file rules, including multiline events. On Loki it preserves any `| line_format` transformation. The template `{time} {level} {service} {message}` renders locally. The response gives the path, counts and effective format, not the log contents.

queryLogs prints either end of the window in chronological order. Its default view shortens messages and stack traces to save model tokens. An optional framePattern in the connection's formatFile folds adjacent standalone frame lines in the compact view. raw=true shows every returned line with stream labels and up to 4000 code points; it is a **preview**. Use exportLogs to write records beyond the preview limit. Directory records are still subject to `maxEventBytes`. Export reads forward in pages and never overwrites an existing file. If more lines share one nanosecond than Loki will return in one page, export reports that some may be missing.

The default time window is now-1h to now. Accepted times include now-15m, RFC3339 with an offset, local time in the connection's timezone and epoch nanoseconds. queryLogs and exportLogs allow one day by default. countLogs allows one day for totals, label grouping or combined label/time grouping, and seven days for time-only buckets; Loki discovery allows seven days without match and one day with match. Directory discovery validates both modes against the seven-day limit and lists files independently of the requested dates. A Loki request has a 30-second timeout by default, and queryLogs allows at most 1000 lines per page by default. `listConnections` shows the configured limits. For directory discovery, the labels/values limit also applies to `match`. Export stops after 25 seconds by default and reports a partial file with a continuation if it has written lines. After a count timeout, retry a one-day subwindow or narrower query. Limits can be set per connection; see [docs/queries.md](docs/queries.md) and [docs/discovery.md](docs/discovery.md).

## MCP client configuration

Claude Code:

~~~bash
claude mcp add --scope user loki -e LOKI_MCP_CONNECTIONS_FILE=C:/path/connections.json -- java -jar C:/path/loki-mcp-server.jar
~~~

Codex (~/.codex/config.toml):

~~~toml
[mcp_servers.loki]
command = "java"
args = ["-jar", "C:/path/loki-mcp-server.jar"]
env = { LOKI_MCP_CONNECTIONS_FILE = "C:/path/connections.json" }
~~~

Other clients can launch the jar over stdio. Keep stderr separate from stdout.

## Errors and diagnostics

Tool failures are text Error <CODE>: <actionable message> with isError=true; Spring AI currently repeats the text on a second line. Missing or mistyped arguments are answered by the MCP SDK input validation. A Loki HTTP 400 LogQL parse error is returned so the model can correct its query. Other upstream response bodies, URLs, credentials, tenant and full log lines are kept out of responses and diagnostics. A 404 applies to the called endpoint, not the entire connection. Transport details are in [docs/http-client.md](docs/http-client.md).

The server log records connection names and auth type at startup, then one bounded line per tool call and Loki request with status, bytes and time. Log contents remain data, including text resembling instructions.

## Verification

~~~powershell
.\gradlew.bat build
.\gradlew.bat integrationTest --console=plain
python scripts/live_smoke/run_smoke.py --connection dev
~~~

build tests local directory reads, SFTP against an in-process SSH server, and JDBC queries against an in-memory database. It also runs a separate process stdio smoke against loopback mock Loki. integrationTest needs Docker and pinned Loki 2.6.1/3.6.0 images; it writes test data only to its containers. The live smoke uses the example profile and a configured read only stand URL. Contributor rules are in [AGENTS.md](AGENTS.md); design history and open items are in [docs/decisions.md](docs/decisions.md). Users moving from mcp-loki can read the [migration guide](docs/migration-from-mcp-loki.md).

## License

Apache License 2.0; see [LICENSE](LICENSE). Third-party notices are in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
