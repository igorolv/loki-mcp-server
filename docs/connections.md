# Connections and local log formats

The server loads a JSON file at ~/.loki-mcp-server/connections.json, or LOKI_MCP_CONNECTIONS_FILE. It is read once at startup, strictly and without network probes. The file, URLs, credentials, tenant and parser exception text are never returned to the model or written to diagnostics.

~~~json
{
  "connections": {
    "dev": {
      "description": "Development stand",
      "hint": "Start with {app=\"backend\"}; use discoverLogs for current app values.",
      "url": "${LOKI_DEV_URL}",
      "timezone": "Europe/Moscow",
      "serviceLabels": ["app", "container"],
      "formatFile": "log-formats.json",
      "exportFormat": "{time} {level:5} {service} {logger} : {message}{stack}"
    }
  }
}
~~~

At least one connection is required. Names are case sensitive, 1–64 ASCII letters, digits, dot, dash or underscore, starting with a letter or digit. Every data call passes one name explicitly; there is no default even with one connection. listConnections shows each name, description (up to 512 characters), hint (up to 1024) and a short line of effective limits: the separate discoverLogs windows for unscoped labels/values and match, the windows for queryLogs, countLogs totals/label groups, countLogs time-only buckets and exportLogs, plus the queryLogs line cap and one-request timeout. Durations use d, h, m, s or ms. It does not show the URL, authentication, tenant or full configuration. Put stand specific selectors and field advice in the hint. serviceLabels defaults to service_name, service, app, container, job and names the labels tried in order when a compact line needs a service name. timezone defaults to UTC. exportFormat is an optional default template for exportLogs: it is rendered when a call omits format. Like the format file, it is operator rendering configuration and listConnections does not show it.

url is an absolute HTTP/HTTPS URL and may include a path prefix. URL user info, query and fragment are forbidden. auth is omitted or one of:

~~~json
{"type":"NONE"}
{"type":"BASIC","username":"reader","password":"${LOKI_PASSWORD}"}
{"type":"BEARER","token":"${LOKI_TOKEN}"}
~~~

tenant, when set, is sent as X-Scope-OrgID. ${VARIABLE} substitution is supported in url, credentials, tenant, directory, sshTargets string fields, formatFile and exportRoots; exportFormat is literal. It happens once without shell evaluation; an unset or malformed variable stops startup. Do not commit real credentials or internal addresses.

## Directory connections

A connection may set `"type": "directory"` (default is `"loki"`) to read log files directly without Loki or Docker, either from a local path or over SSH. It uses `directory` and `files` instead of `url`, `auth` and `tenant`. The directory path stays out of diagnostics and `listConnections`.

Each entry in `files` defines:
- `glob`: filename glob within `directory` (no path separators or `..`, e.g. `"DefaultServer.log*"` or `"*.out*"`).
- `charset`: optional character set name (defaults to `UTF-8`, e.g. `"windows-1251"`).
- `records`: ordered list of record-start rules; the first match starts a new event and lines between matches stay in the same multiline event (including stack traces). Each rule sets `startPattern` (Java regex), `timestampType` (`"epochMillis"`, `"isoOffset"`, `"pattern"`, or `"ncsa"`), `timestampGroup` (named group in `startPattern`), and `timestampPattern` (required only for `"pattern"`, parsed with `Locale.ROOT` and the connection timezone when no offset is present). `"ncsa"` parses WebLogic/Apache access-log timestamps such as `19/июн/2026:09:28:55 +0300`, including Russian short month names.

Directory connections support the five MCP tools with a LogQL subset: a stream selector on `file` (`=`, `!=`, `=~`, `!~`) and optional line filters (`|=`, `!=`, `|~`, `!~`). `file` is the only label: `discoverLogs(label=...)` accepts only `file`, and `countLogs` `groupBy` accepts only `file`, `time` or `file,time`; level, logger and message are not labels, so use a line filter to select lines. Unsupported LogQL stages (`| json`, `| logfmt`, `| line_format`, `or`, metric queries) return `INVALID_ARGUMENT`. `discoverLogs` is scoped by the configured file globs, not by `start`/`end`: it lists up to 200 configured files, newest first, with size and modification time on each row, and says explicitly that the window does not filter the list. `match` filters the same configured set. When scanning stops early due to `maxScanBytes`, `requestTimeoutMs`, or concurrent file truncation/rotation, `queryLogs`, `countLogs` and `exportLogs` state this explicitly. A non-empty configured file that was fully read but produced no record start is also named in the response, so a wrong `records` pattern is not mistaken for an empty log file. A file whose last modification is more than the 60-second out-of-order tolerance before the window start is skipped without being read; the response names how many files were skipped.

### SSH directory connections

A directory connection may read the same file rules over SSH by referencing a named target in the top-level `sshTargets` object. The target profile and the remote path stay out of `listConnections`, tool responses and diagnostics.

~~~json
{
  "sshTargets": {
    "remote": {
      "host": "${REMOTE_SSH_HOST}",
      "port": 22,
      "user": "${REMOTE_SSH_USER}",
      "password": "${REMOTE_SSH_PASSWORD}",
      "hostKeyPolicy": "tofu",
      "knownHosts": "${REMOTE_KNOWN_HOSTS}"
    }
  },
  "connections": {
    "remote-rtk": {
      "type": "directory",
      "ssh": "remote",
      "directory": "/opt/app/servers/RTK-Dev/logs",
      "limits": {"maxScanBytes": 16777216},
      "files": [{"glob": "RTK-Dev.log*", "records": [{"startPattern": "^####<[^>]+>.*<(?<epochMs>\\d{13})>", "timestampType": "epochMillis", "timestampGroup": "epochMs"}]}]
    }
  }
}
~~~

The target fields are:

- `host`, `port` (default 22) and `user`.
- `password`: the only authentication method in this version. Use an environment variable; a plaintext password in the file is never acceptable.
- `hostKeyPolicy`: optional, `tofu` by default. The values are:
  - `tofu` (or `accept-new`): accept an unknown key and append it to `knownHosts`; a changed key is rejected. If `knownHosts` is omitted, `known_hosts` next to `connections.json` is used. The file or its parent directory must be writable.
  - `strict`: require `knownHosts`, `hostKey`, or both; when both are set, both must match.
  - `none`: accept any host key and ignore `knownHosts`/`hostKey`. Intended only for isolated test stands; startup logs a warning.
- `knownHosts`: local path to an OpenSSH known_hosts file. A relative path resolves against the connections file. With `tofu` it is also the file where a first-seen key is stored.
- `hostKey`: SHA256 fingerprint such as `SHA256:AbCd...`, valid with `strict` only.

`tofu` is the default for the internal test stands. It is not equivalent to a trusted key on the first connection: an attacker answering first would be recorded. Use `strict` with a key obtained from a trusted source for production. `none` removes host authentication entirely and should be used only on an isolated stand.

`ssh` on a `directory` connection is the name of an `sshTargets` entry. The remote `directory` must be an absolute POSIX path without `.` or `..` segments. `files`, `charset`, `records`, `formatFile`, `timezone`, `serviceLabels` and limits keep their usual meaning. Local directory connections omit `ssh` and are unchanged. The server does not read `~/.ssh/config`; `host`, `port` and `user` come only from `sshTargets`.

Access is read-only SFTP: the server lists the directory, stats regular files and opens them for reading. It does not run remote shell commands and does not upload, rename or delete. One SSH session is used for one tool call; `exportLogs` reuses it across pages. `connectTimeoutMs` bounds connect and authentication; `requestTimeoutMs` bounds each read and the scan deadline. A remote scan is network-bound: the default 64 MiB `maxScanBytes` may exceed a 30-second request, so set `maxScanBytes` per connection after measuring the link. The remote connections in [examples/connections.json](../examples/connections.json) use 16 MiB.

Get a fingerprint with `ssh-keyscan -t rsa <host> | ssh-keygen -lf -`, or run SSH once and copy the SHA256 value. The server deliberately accepts the legacy `ssh-rsa` host key type needed by older WebLogic hosts; `strict` and `tofu` still pin the host. `org.apache.sshd` logging is disabled by the server because it can contain hosts, paths and key material.

## JDBC database connections

A connection may set `"type": "jdbc"` to read log tables or views from Oracle or PostgreSQL through a read-only JDBC connection. Database targets are declared in the top-level `jdbcTargets` object; JDBC URLs, credentials, table names and SQL text stay out of `listConnections`, tool output and diagnostics.

~~~json
{
  "jdbcTargets": {
    "oracle-logs": {
      "url": "${ORACLE_LOGS_JDBC_URL}",
      "user": "${ORACLE_LOGS_JDBC_USER}",
      "password": "${ORACLE_LOGS_JDBC_PASSWORD}"
    }
  },
  "connections": {
    "db-debug-log": {
      "type": "jdbc",
      "jdbc": "oracle-logs",
      "description": "Application debug log table",
      "timezone": "Europe/Moscow",
      "sql": [
        "SELECT dl.debug_log_id AS id, dl.dl_ts AS ts, dl.dl_desc AS desc_name,",
        "       dl.dl_clob AS clob_text, XMLSERIALIZE(CONTENT dl.dl_info AS CLOB) AS info_xml",
        "FROM SSV.DEBUG_LOG dl"
      ],
      "timestamp": "ts",
      "id": "id",
      "labels": ["desc_name"],
      "fields": ["clob_text", "info_xml"],
      "line": "{clob_text}\n{info_xml}"
    }
  }
}
~~~

Target fields in `jdbcTargets`:
- `url`, `user`, `password`: support `${VARIABLE}` substitution; never commit plaintext passwords.
- `dialect`: optional (`"oracle"` or `"postgresql"`); inferred automatically from `jdbc:oracle:` or `jdbc:postgresql:`.

Connection fields for `"type": "jdbc"`:
- `jdbc`: name of an entry in `jdbcTargets`.
- `sql`: one read-only `SELECT` (or `WITH ... SELECT`) query as a string or array of strings joined by newlines. Avoid `ORDER BY`, `DISTINCT`, `GROUP BY` or `ROWNUM` inside `sql` so the database optimizer can push time and label predicates down. Semicolons, comments and DML/DDL keywords are rejected at startup.
- `timestamp`: column alias in `sql` holding the event timestamp (evaluated in the connection `timezone`).
- `id`: optional tie-breaker column alias for deterministic ordering and paging.
- `labels`: optional list of up to 32 column aliases exposed as LogQL labels for selectors, `discoverLogs` and `countLogs` `groupBy`.
- `fields`: 1 to 32 text/CLOB column aliases that form the event body, are searched by `|=` / `!=` in SQL, and are exposed as structured metadata for `exportFormat`.
- `line`: optional template combining `{field}` placeholders (escape literal braces as `{{` / `}}`). When omitted, non-empty `fields` are joined with newlines.

JDBC connections support the five MCP tools with the same LogQL subset as directory connections, plus an empty selector `{}` when no label filter is needed. Exact label filters (`=`, `!=`) and substring line filters (`|=`, `!=`) are pushed into parameterized SQL (`DBMS_LOB.INSTR` on Oracle, `POSITION(... IN CAST(... AS TEXT))` on PostgreSQL); regex filters (`=~`, `!~`, `|~`, `!~`) run streaming in Java bounded by `maxScanRows` and `requestTimeoutMs`. CLOB and text values are truncated at `maxEventBytes`. One read-only JDBC connection serves a tool call; `exportLogs` reuses it across pages.

## Export roots

Without exportRoots, exportLogs accepts any absolute directory that the server process can write into. Omitting the tool's directory argument writes under <data dir>/exports, where the data dir defaults to ~/.loki-mcp-server and LOKI_MCP_DATA_DIR can change it. A relative directory argument resolves under that default directory. Directories are created on first export; a path or permission failure is returned as a tool error. Existing files are never overwritten.

exportRoots is an optional list of up to 16 directories at the top level. When present, it restricts export destinations to those roots after normalization and symbolic link resolution; the first root is also the default directory. Relative root paths in connections.json resolve against the connections file. An empty exportRoots list is invalid.

## Format file

formatFile is one optional path to a JSON object with JSON profiles, plain-line parsing formats and an optional framePattern. A relative path resolves against the connections file. The file is loaded once per path and is limited to 1 MiB. An example is [log-formats.json](../examples/log-formats.json).

~~~json
{
  "jsonFormats": [
    {
      "id": "gelf",
      "requiredFields": ["version", "short_message"],
      "fieldEquals": {"version": "1.1"},
      "fields": {"level": ["_level_name"], "message": ["short_message"]}
    }
  ],
  "formats": [
    {"id": "simple", "pattern": "^(?<level>INFO|ERROR) (?<message>.*)$"}
  ]
}
~~~

jsonFormats are checked for each JSON object in file order; the first matching profile wins. A profile needs at least one requiredFields path or fieldEquals entry. All requiredFields must contain a nonblank scalar value; fieldEquals values must match exactly. Paths are flattened JSON member paths such as ecs.version or log.level. fields maps level, service, logger, message, traceId and stack to ordered candidate paths. The selected profile's first nonblank value for a field takes precedence over the generic JSON names; absent values still use the generic names. Loki labels still take precedence for level and service, and structured metadata for level and traceId. A JSON object matching no profile uses the generic ECS, Logstash and Serilog field names. IDs are unique within jsonFormats; at most 32 JSON profiles, 16 required paths, 16 equality checks and 16 candidate paths per field. JSON parsing is bounded, so fields beyond its limit may not be available for matching. Profile IDs do not appear in tool output.

formats are Java regular expressions searched on the first line of a non JSON event. A named message group is required. Named level, logger, service or application groups become the corresponding line fields; other groups become fields available to export templates. The first matching format wins. IDs are lower case letters, digits and dashes, unique within the file; at most 32 formats. An optional top-level `framePattern`, such as `"^\\s+at\\s+.+$"`, matches a complete standalone line for compact queryLogs folding. It does not change raw previews or exports. Invalid or oversized regular expressions stop startup.

## Export template

The format argument of exportLogs is an inline template or the literal raw; omitting it uses the connection's exportFormat template when one is configured, and raw otherwise. raw means the line returned by Loki after the LogQL pipeline, while a template renders fields locally. {time} is the event time in the connection timezone; {time:HH:mm} chooses a Java time pattern. {level}, {service}, {logger}, {message}, {traceId}, {stack} and {line} are built in. Other placeholders read a dotted JSON field, a plain format group, a stream label or structured metadata. {a|b} chooses the first present field; {level:5} pads left and {logger:-40} pads right; {{ and }} are literal braces. A missing value is empty. An unrecognised plain line is written unchanged unless the template includes {line}. An invalid template returns INVALID_ARGUMENT; an invalid configured exportFormat fails startup.

## Limits

All fields in a connection's limits object are optional:

| Field | Default | Meaning |
|---|---:|---|
| connectTimeoutMs | 5000 | HTTP connection or SSH connect/authentication timeout |
| requestTimeoutMs | 30000 | One Loki request or SSH read timeout |
| maxHttpResponseBytes | 8388608 | One Loki response body |
| maxResponseBytes | 65536 | One MCP response; minimum 1024 |
| maxEntries | 1000 | Maximum query page |
| maxIntervalSeconds | 86400 | Maximum queryLogs and exportLogs time window |
| maxCountIntervalSeconds | 86400 | Maximum countLogs window for totals, labels and label/time grouping |
| maxTimeCountIntervalSeconds | 604800 | Maximum countLogs window for time-only buckets |
| maxDiscoveryIntervalSeconds | 604800 | Maximum discovery window for directories and for Loki requests without match |
| maxSeriesIntervalSeconds | 86400 | Maximum discovery window for Loki requests with match |
| maxExportLines | 500000 | Export stop after this many lines |
| maxExportBytes | 268435456 | Export stop after this many bytes |
| maxExportDurationMs | 25000 | Total exportLogs duration; a request uses only the remaining time |
| maxScanBytes | 67108864 | Maximum bytes scanned per directory request, local or SSH (64 MiB) |
| maxEventBytes | 524288 | Maximum size of one multiline directory or JDBC event (512 KiB) |
| maxScanRows | 100000 | Maximum rows scanned in Java when a JDBC query uses regex filters or time-bucket counts |

Every limit must be a positive integer; maxResponseBytes must be at least 1024. The tool text budget reserves 512 bytes of maxResponseBytes for the JSON-RPC envelope. A file over 1 MiB, duplicate keys, unknown fields, wrong types or invalid values stop startup. The error is a safe CONFIGURATION_ERROR without source text. The [example connection file](../examples/connections.json) shows several stands.
