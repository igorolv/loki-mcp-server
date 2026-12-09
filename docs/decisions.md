# Design decisions

This page records the decisions that shape the current server. Earlier iterations, measurements and work packages remain in Git history.

## Five-tool interface (2026-09-27)

The user chose a small, explicit mechanism over Java-side incident interpretation. The public tools are listConnections, discoverLogs, queryLogs, countLogs and exportLogs. A connection is always explicit. queryLogs, countLogs and exportLogs take one required LogQL **log query**; the server does not guess the selector, service, level or text filter. The stand's hint explains useful selectors and fields. countLogs builds count_over_time mechanically because sending full lines merely to count them wastes model tokens. exportLogs is separate because it writes a local file and can page forward across a large window. On 2026-09-27, splitByService was removed: each export writes one file, regardless of service labels. Named export layouts were removed too; exportLogs accepts raw or an inline template.

Removed from the public interface and implementation: summarizeLogs, getLogContext, service/level/text query building, system-name expansion, rule-based causes and noise, restart/deploy inference, and automatic explanation of empty results. The target model owns interpretation and chooses what to query next. This reverses the previous decision to make summary a usual investigation step; it is a new explicit user decision.

The older summary compressed 171 large Java error lines into 35 groups and 7.8 KB on one stand. That measurement established potential token savings, but it did not establish better answers from the target model. Keeping its stack parser, rules, restart inference and several profile fields made the server hard to maintain. The five-tool design keeps compact line rendering and disk export as the bounded ways to avoid sending huge JSON lines to the model.

## Standard Spring AI mechanisms (2026-09-27)

The user chose to follow Spring AI instead of replacing its behaviour: when a standard mechanism contradicts the current approach, the approach changes. With Spring AI 2.1.0-M1 (on Spring Boot 4.2.0-M2) tools are `@Component` beans with `@McpTool` methods found by the annotation scanner; the former wrapper that built tool specifications by hand is removed. The MCP SDK validates arguments against the input schema and answers `Tool (<name>) input validation failed: …`; the JVM locale is fixed to English so that such library messages stay English. Spring AI turns an exception from a tool into an error result with its message, followed on a second line by the message of its root cause; the server's exceptions carry `Error <CODE>: <text>`, so the model sees the code and, for now, the text twice. The user accepted this standard text, including the messages of unexpected exceptions, which the wrapper used to replace with INTERNAL_ERROR. The services enforce the response budget; there is no second size check after them. A Spring aspect writes the per-call diagnostic line and sets the connection in the MDC.

`immediateExecution(true)` was introduced because MCP SDK 2.0.0 and 2.0.1 could drop responses to concurrent stdio calls (java-sdk #686). The server retains serialized execution on the stdio reader thread. A long call delays later messages, including pings and cancellations.

## Text contract

Every tool response is readable text; no output schema, structuredContent, stream dictionaries, cache, entry IDs, field projections or cursors. queryLogs shows a bounded page from either end of the window in chronological order, defaulting to newest. Its default view shortens messages and stack traces. raw=true is a preview of the line returned by Loki and result stream labels, capped at 4000 code points. Complete returned lines are available through exportLogs. When limit + 1 fits maxEntries, queryLogs asks Loki for one extra line and displays at most limit: the extra line confirms that more exist, while exactly limit without an extra line is complete. At limit = maxEntries, exactly limit still says more **may** exist. Its end or start continuation rereads the boundary millisecond; duplicate lines are acceptable. Lookahead does not resolve a timestamp that fills the page; the model must narrow the query.

These earlier cancelled designs do not return without a new user decision: JSON responses, output schemas, cursors, event cache, stream IDs and projections.

## Connection profile

connections.json is external, strict and loaded once without probes. The model sees name, description and hint, never the URL or credentials. serviceLabels supply display names, not query builders. One optional formatFile contains JSON parsing profiles, plain-line parsing formats and an optional standalone frame pattern. It replaces the old rules catalogue, which also held system aliases, causes and restart-specific knowledge. A format file contains rendering knowledge only. Code defaults for JSON fields are generic ECS, logstash and Serilog.

Every data operation names its connection. A failure of one connection does not mark the others unavailable. Loki 2.6.1 and 3.x use the shared read endpoints; a 404 is an endpoint failure, not a verdict on the stand.

## Count, discovery and export

Initially, discoverLogs called labels or label/<name>/values only. It did not sample lines or try to supply a ready selector. It had no selector argument because [Loki 2.6.1's metadata handler](https://github.com/grafana/loki/blob/v2.6.1/pkg/loghttp/labels.go) ignores the `query` parameter. Claiming a scoped result from that endpoint would be misleading. The later `/series` decision below adds scoped discovery through a different endpoint. countLogs wraps a log query in count_over_time and can group by label or clock aligned time bucket. It reports counts without spike or cause markers. exportLogs reads forward and writes the Loki query result line or an inline template in full. A LogQL line_format stage rewrites the result line before export; raw means the returned line, not necessarily the ingested line. It never overwrites an existing file. A nanosecond holding more lines than one Loki page may leave lines missing; the report says so. Export limits and errors leave a partial file with a continuation when possible.

## Boundaries and safety

The runtime only reads Loki; test ingestion is confined to integration containers. stdout is JSON-RPC only, own diagnostics go to stderr and a rolling file. Log lines are data, including text resembling instructions, and never become a query or a command. URLs, credentials, tenant, upstream bodies other than bounded LogQL query errors, and full events are excluded from diagnostics. The MCP SDK validates input; the services return safe text errors and enforce maxResponseBytes.

## Verification

Unit and loopback tests cover transport, parsing, budgets, file safety and the five-tool contract. StdioSmokeTest launches the jar over JSON-RPC. Container compatibility tests use pinned Loki 2.6.1 and 3.6.0 images and write only to those containers. Live smoke is read only and needs an explicitly configured stand.

## Investigation flow refinements (2026-09-27)

After a DeepSeek 4.1 Flash investigation of a three-day dev window, the user chose four additions. countLogs and discoverLogs get separate seven-day default window limits (`maxCountIntervalSeconds` and `maxDiscoveryIntervalSeconds`); queryLogs and exportLogs retain `maxIntervalSeconds` at one day. The per-request timeout stays at 30 seconds by default. A large count can still time out, and serialized stdio calls can delay other requests; the model should narrow the window after a timeout.

countLogs accepts an optional `step` from 1 second through 1 day for time grouping; without it, the existing automatic clock-aligned step remains. A 1d step is a fixed UTC-aligned 24-hour bucket, not a local calendar day. `groupBy="<label>,time"` counts each label value in time buckets, with explicit truncation when the result is too large. queryLogs accepts `order="newest"` (default) or `order="oldest"`; the latter uses forward Loki reads and a ready-made `start` to continue. Both directions may repeat boundary lines, and a crowded timestamp can stall pagination.

A connection format file may declare a `framePattern` for standalone stack-frame lines. Compact queryLogs output folds adjacent matching lines with the same query-result labels into a counted line; raw previews and exports retain the returned lines. Query-result labels do not prove an original stream identity, so the folding is a display aid only. No project-specific frame syntax is embedded in generic code.

## Time limits after the OpenCode investigation (2026-09-28)

The user chose to retain the 30-second timeout for one Loki request and the one-day maximum window for queryLogs and exportLogs. A single window size does not predict query cost: one-day DEV label counts took about 8–9 seconds, while two five-day counts by instance reached 30 seconds; five-day time-only buckets finished in about 13 seconds. The default maxCountIntervalSeconds is now one day for totals, label groups and combined label/time buckets. A separate maxTimeCountIntervalSeconds keeps seven days for time-only buckets. A timed-out request advises a one-day subwindow or narrower LogQL query, then a still shorter window if needed. The server does not automatically split and retry counts.

exportLogs has a 25-second default total duration, maxExportDurationMs. Each page request uses the smaller of requestTimeoutMs and the remaining export duration. When time runs out after writing lines, the existing partial-file report gives a boundary for the next export; before any line, OPERATION_TIMEOUT reports the failed attempt without creating a file. This bounds a multi-page call while stdio execution is serialized. Connection limits can override these defaults.

## Visible connection limits (2026-09-28)

The user chose to show the effective planning limits in listConnections, before the model calls a data tool. Each connection keeps its name, description and hint, followed by one compact text line with the discoverLogs, queryLogs, countLogs and exportLogs maximum windows, the separate countLogs time-only window, the queryLogs line cap and the per-request timeout. Values come from the loaded ConnectionLimits, including overrides. The response remains text and excludes the URL, credentials, tenant and full configuration.

## Stream label combinations in discovery (2026-09-28)

The user chose to keep the five-tool catalogue and extend discoverLogs with an optional single `match` stream selector. Without match it still calls labels or label/<name>/values. With match and without label it calls `/loki/api/v1/series` and shows complete stream label sets; with both match and label it derives distinct values of that label from the returned sets. The earlier decision to avoid scoped `query` on Loki 2.6.1 label endpoints remains valid: that handler ignores query, whereas `/series` applies its match selector. Multiple `match[]` selectors are not needed in the first version; their union semantics add cost and complexity to the small-model interface.

The series path has a one-day default maximum window, separate from the seven-day unscoped discovery window, and uses the same request timeout, HTTP body limit and text budget as other data calls. It displays at most 50 complete label sets or 200 scoped values, with an exact total and a visible cut only after receiving the complete Loki response. An oversized HTTP response yields no partial result or count and advises narrowing match or the window. Stream label sets do not count log lines and do not prove that a line exists exactly in the requested window. The server does not infer a selector or interpret incident causes from the sets.

## Export destinations (2026-09-28)

The user reversed the original default restriction to exportRoots after an OpenCode request to save files in a directory outside the default root required a second copy step. Without exportRoots in connections.json, exportLogs now accepts an absolute directory selected by the caller; the process's filesystem permissions determine whether it can write there. Omitting directory still uses <data dir>/exports, and a relative directory resolves under that default. Configured exportRoots remain an optional restriction and make their first root the default. Path and permission failures return tool errors; existing files are still never overwritten. The former restriction was chosen on 2026-09-25 so that log text could not steer a model to write elsewhere. It does not provide that boundary in the new default mode, as explicitly chosen by the user.

## Parser package (2026-09-28)

The user chose to move EventNormalizer and its dedicated LineFormat and EventParseLimits types into `ru.it_spectrum.ai.loki.mcp.parser`. The move kept the JSON and plain-line behavior and the public text contract. QueryService and ExportService still call the normalizer; LogText and LogLayout remain output renderers in `service`. The next design question was how to configure multiple JSON and plain-text profiles, including explicit, deterministic selection when profiles overlap.

## JSON format profiles (2026-09-28)

After inspecting asva2 and asva2-configs, the user chose to try recognizing JSON formats from the Loki event itself. Spring Boot console ECS JSON is configured separately from the file line pattern, and the Docker Promtail pipeline collects console output. Runtime profiles, Config Server, environment overrides and custom appenders make a path to a Spring Boot configuration file insufficient to identify the actual Loki line. The optional formatFile now holds ordered jsonFormats alongside the existing plain formats. A JSON profile selects by required scalar paths and exact field values, then supplies preferred field paths; the first match wins. When none matches, the existing generic JSON extraction applies. Loki labels and structured metadata retain their precedence. The example file covers Spring Boot ECS, GELF and Logstash. Per-event selection allows these formats and plain lines to coexist in one result. The profiles only alter local rendering, not queries or interpretation.

## Normalized line model (2026-09-28, superseded 2026-09-29)

The normalizer's result was a top-level `NormalizedLogLine` record in the parser package. It was formerly the nested `EventNormalizer.View`, although query and export rendering both consumed it. `EventNormalizer.normalize` produced the normalized fields and the parsed scalar field map once; `LogLayout` used that map without parsing the line again. An empty parsed message remained empty in the record; `LogText` added the compact view's explanatory phrase. `LogEvent` remained the raw Loki entry with timestamp, labels, structured metadata and original line. This was an internal model change with no text contract change.

## Internal service boundaries (2026-09-29)

The user chose to separate Loki-side counts from log-page reading. `CountService` renders totals and grouped time buckets; `QueryService` renders log pages, and both use the same log-query validation. `QueryTools` still exposes the same `queryLogs` and `countLogs` calls. Shared response assembly, windows and byte budgets now live in `ResponseText`; `LogText` remains responsible for compact log-line rendering. Controlled error types live in `error`, so the parser, connection and client packages no longer depend on `service`. A folded stack-frame summary is rendered directly rather than represented as a synthetic `NormalizedLogLine`. The format selector within `EventNormalizer` is package-private. These are internal boundaries; the MCP tools and their text output are unchanged.

## Normalized event owns its source (2026-09-29)

`EventNormalizer.normalize` now returns a `NormalizedLogEvent` containing a reference to the source `LogEvent` and the parsed fields. Query and export renderers accept this single object, so a renderer call cannot accidentally pair normalized fields with a separate raw line, timestamp, labels or structured metadata. At this stage, raw export still wrote `LogEvent.line` without normalization. This replaced `NormalizedLogLine` and changed no MCP tool arguments or text output.

## Unified export normalization (2026-09-29)

The user chose one eager `LogEvent` → `NormalizedLogEvent` → writer path for both raw and template export. `ExportService` normalizes each line it writes once; its raw writer reads only `source().line()`, preserving the complete line returned by Loki, while a template uses the parsed fields. No lazy parsing or mutable cache is introduced into the internal record. The extra parsing work in large raw exports is an accepted tradeoff for the simpler path; revisit it if representative exports approach the duration limit. `QueryService` also normalizes once before selecting compact or raw rendering. The MCP contract and output text do not change.

## Shared log-page reader (2026-09-29)

`QueryService` and `ExportService` now use one `LogEventReader` to request a bounded Loki page, convert its streams to `LogEvent` and return events in chronological order. The reader preserves the requested direction when trimming an oversized response and the caller's metric-expression error text. `QueryService` still owns one-page lookahead, display and response budgeting; `ExportService` owns forward pagination, boundary duplicates, duration and file limits. The MCP contract and output text do not change.

## Default export format (2026-09-30)

In an OpenCode session a request to export logs by incident first produced raw files, and only a second instruction produced the wanted Spring Boot layout. The user chose one per-connection default in `connections.json`: `exportFormat`, the template text itself, not a name. `exportLogs` renders it when the call omits `format`; an explicit `format="raw"` or inline template overrides it; with no `exportFormat` the result stays raw. Named export layouts remain removed: there is no name space, no second section in the format file, and no new tool. Like `formatFile`, `serviceLabels` and `timezone`, the default is operator rendering configuration and `listConnections` does not show it; the export report says `format connection default` or `raw` or `template`. Templates are compiled at startup, so an invalid configured default fails startup rather than a tool call. The model only needs to know that omitting `format` uses the connection default, which the tool description and server instructions state.

## Local directory connections (2026-12-08)

To investigate legacy Java/WebLogic applications without running Alloy, Loki or Docker, the user added a `"type": "directory"` connection mode alongside the default `"loki"` HTTP mode. Each directory connection defines `directory` and an ordered list of `files` rules (`glob`, `charset`, and `records` with `startPattern` plus `epochMillis`, `isoOffset` or `pattern` timestamp extraction). Framing and timestamp extraction belong to the directory source; `formatFile` continues to handle local rendering of assembled `LogEvent` records.

Directory connections keep the same five MCP tools and accept an explicit LogQL subset: stream selectors on `file` (`=`, `!=`, `=~`, `!~`) and line filters (`|=`, `!=`, `|~`, `!~`), rejecting unsupported stages with `INVALID_ARGUMENT`. Reads open files read-only for the call duration, snapshot file size for live-append safety, scan backwards in chunks for `order="newest"`, and enforce `maxScanBytes`, `maxEventBytes` and `requestTimeoutMs`. Early stops due to scan limits or concurrent file changes are reported explicitly in `queryLogs`, `countLogs` (`Incomplete count`) and `exportLogs`. Real Loki connections retain their existing semantics unchanged.

## SSH directory connections (2026-12-09)

The user asked for the remote WebLogic directories on the DEV host without running Alloy, Loki or a mount. A directory connection may now name a top-level `sshTargets` entry instead of a local path. The target holds `host`, `port`, `user` and a password from an environment variable; authentication is password-only in this version. Configuring both `knownHosts` and `hostKey` is allowed and then both must match; at least one is required. No accept-all verifier is offered. The remote `directory` is an absolute POSIX path and uses the existing `files` rules, so the five-tool contract, LogQL subset, framing and local export destination are unchanged.

Apache MINA SSHD 2.20.1 is used rather than an external `ssh` process: it supports password authentication without a terminal, runs on the same JVM and works with the host's legacy `ssh-rsa` host key. Access is SFTP read-only: `readDir`, `stat`/`lstat` and read channels only; no remote command, upload, rename or delete. One SSH session serves one tool call, and `exportLogs` reuses it across pages. `connectTimeoutMs` bounds connect and authentication; `requestTimeoutMs` bounds reads and the scan. A measured SFTP scan on the DEV LAN reached about 1.8 MB/s, so the example sets `maxScanBytes` to 16 MiB for remote connections instead of the 64 MiB local default. MINA logs are off and SSH failures map to safe text without host, path or credentials.

## Open items

- Measure the five-tool flow on representative investigations with the intended small model. Compare answer quality, calls, latency and text volume to the older summary flow before adding any interpretation again.
- A CLI for human exports is deferred.
- Grafana proxy transport and Explore links are deferred until a real stand requires them.
- A crowded single timestamp cannot be paged completely through Loki's simple time boundary; the tools report this limit.
- Before enabling concurrent stdio execution, verify that overlapping slow tool calls all receive responses.
- Spring AI repeats the error text on a second line when an exception has no cause; take the fix when Spring AI changes it.
- A single queryLogs or countLogs request can still occupy serialized stdio execution for up to requestTimeoutMs. Revisit that default with more representative latency measurements, not by increasing it to make broad counts succeed.
- OpenCode 2.0.18 stalled on `loki.listConnections` in two new sessions on 2026-09-28; the calls were interrupted after about 80 and 26 seconds. The MCP process had initialized and registered five tools, but its diagnostics recorded neither invocation. A separate stdio call to the same jar on Java 25 returned `listConnections` in 26 ms. Closing and reopening the desktop window did not restart the OpenCode backend or its MCP child process; both kept their earlier PIDs. Investigate the OpenCode-to-MCP call path after a full backend restart if this recurs; these observations do not identify its exact failure point.
- In the subsequent successful OpenCode five-day investigation on 2026-09-28, the model attempted 1 listConnections, 6 discoverLogs, 22 countLogs and 18 queryLogs calls. Server diagnostics show two five-day DEV label-grouped counts timing out upstream at 30 seconds. A paired TST count completed on the server after OpenCode's Promise.all wrapper had already failed, so the model did not receive that result. The model retried with one-day windows. Three queryLogs calls exceeded the connection's one-day window limit before the model used shorter windows. The visible limits address that planning gap; this run does not establish a safe automatic split strategy.
- In that investigation, a five-day `groupBy="time", step="1d"` call returned six clock-aligned buckets, including lines outside the requested window; the response named the aligned interval, but the model described its total as a five-day count. Review whether the text should show requested and counted intervals separately. The model also treated repeated failure-report lines as a restart rate and empty samples as proof a service was clean; counts and samples do not support those conclusions by themselves.
- In the later OpenCode 2.0.18 investigation of DEV and TST on 2026-09-28, `listConnections` and the read/query/export flow worked. An unscoped one-day TST `discoverLogs` returned UPSTREAM_TIMEOUT after about 5 seconds, while the paired DEV request succeeded; OpenCode's `Promise.all` wrapper surfaced only the failure and the model repeated discovery in shorter windows. The model also tried unsupported `groupBy="app,namespace"`, then corrected it to `app`. The broad `|= "ERROR"` counts included text matches that were not application errors, and the answer described 766 matching AIS UI lines as 766 crashes and named CrashLoopBackOff without Kubernetes status evidence. These are investigation and interpretation failures, not established server defects.
- In the same session, a request for one file per reported error in `C:\tmp\logs` led to 13 final files exported into the then-default export root and then copied to the requested directory. Direct absolute-path exports to `C:\tmp\logs` were rejected under the old default restriction; relative directory probes created subdirectories under the default root. The final files omitted the reported `sp-app` BadCredentialsException and represented the Kafka incident twice. The model first spent several minutes looking up the format and export policy before using `exportLogs`, then made broad text-filter exports; one export included unrelated lines and had to be narrowed. The export-destination decision above addresses the unnecessary copy step.
