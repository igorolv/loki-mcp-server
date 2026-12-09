# Query, count and export contract

Every tool returns one readable text content, without an output schema or structuredContent. All data tools require an explicit connection from listConnections. queryLogs, countLogs and exportLogs require a LogQL **log query** starting with a stream selector. All three tools accept the same log query. Directory queries select the `file` label and support substring and regex line filters. The supported operators are documented in [Directory connections](connections.md#directory-connections). The server never builds a query from log contents.

start defaults to now-1h and end to now. Accepted times: now, now-15m (units ns/ms/s/m/h/d), RFC3339 with an offset, local time in the connection timezone, or epoch nanoseconds. maxIntervalSeconds bounds queryLogs and exportLogs. maxCountIntervalSeconds bounds countLogs totals, label grouping and combined label/time grouping; maxTimeCountIntervalSeconds bounds time-only buckets. `maxDiscoveryIntervalSeconds` bounds all directory discovery and Loki discovery without match. Only Loki discovery with match uses `maxSeriesIntervalSeconds`. listConnections displays the configured windows, the queryLogs maxEntries cap and requestTimeoutMs for each connection before a query. Time is kept in nanoseconds internally and printed in the connection timezone with milliseconds.

## queryLogs(connection, query, start, end, limit = 50, raw = false, order = newest)

The server reads a page with one Loki query_range request or a bounded directory scan. It requests one extra record when limit + 1 fits within maxEntries. The extra line is used only to determine whether more lines exist beyond the page. At most limit lines are displayed. order="newest" reads backward; order="oldest" reads forward. Both pages are rendered oldest to newest. The default view displays a local time, level, service, message and compact stack trace. The date is in the header and day changes inside a page have markers. When the connection format file has a framePattern, consecutive matching standalone lines with the same query-result labels are shown as `… N stack frame lines`; those labels do not prove original stream identity.

~~~text
{app="backend"} |= "ERROR" — dev, 2026-09-13 10:00:00–11:00:00 (+03:00), all 2 lines:
10:12:03.123 ERROR backend  Connection refused
10:15:08.456 ERROR backend  Request failed
Shown all 2 matching lines.
~~~

A message is cut at 400 code points; stack traces keep a few frames and show the number skipped. `raw=true` shows up to 4000 code points of each result with its labels. For directory logs the result is one parsed record, which may span several physical lines. It bypasses frame folding, is a preview and can cut JSON. exportLogs writes complete returned lines.

With lookahead, fewer than or exactly limit returned lines are "all N lines"; an extra returned line makes the header "newest N lines (more exist)" or "oldest N lines (more exist)". At limit = maxEntries, no extra line can be requested, so exactly limit returned lines say "more may exist". The extra line is not displayed, counted among fetched lines or used as a continuation boundary. The footer gives an end for older lines or a start for newer lines, rounded to a millisecond that rereads the boundary. Duplicates are possible. If more than a page of lines share one timestamp, repeating the boundary may return the same page even when lookahead confirms more lines; narrow the selector or filter. A response budget cut drops oldest displayed lines in newest order, or newest displayed lines in oldest order, and says “Output limit reached”. An empty page suggests widening the window, using discoverLogs or simplifying the filter.

## countLogs(connection, query, start, end, groupBy, step)

For Loki connections, the server evaluates `sum(count_over_time(...))` at the window end for a total. Grouping by label uses `sum by (...)` and returns the 50 largest values. A Loki pipeline can supply a grouping label with a named capture such as `| regexp "task=(?P<task>\\d+)"`.

For local and SFTP directories, the server counts matching records during a bounded scan. Omit `groupBy` for a total or use `file`, `time` or `file,time`. To count errors per file, for example, use the query `{file=~".+"} |= "ERROR"` with `groupBy="file"`. An incomplete scan reports a lower bound.

Time groups use clock-aligned steps. Grouping by label and time gives one row per label value and time bucket. Totals, label counts and combined label/time buckets allow one day by default; time-only buckets allow seven days. The optional step is an integer duration from 1s through 1d, such as step="1d"; without it, the step is chosen from 1 second through 1 day at least window/12. A 1d step is a fixed 24-hour bucket aligned to UTC, not a calendar day in the connection timezone. At most 200 time buckets are allowed. A combined result shows the 50 largest label values and at most 200 rows, with an explicit cut marker; the header total includes hidden values and rows. Each row is a bucket start; when rows cross midnight in the connection timezone, a `--- YYYY-MM-DD ---` marker precedes the first row of the new day. Edge buckets can extend beyond the requested window; the header names the aligned interval. The tool does not mark spikes or infer a cause. A count may still time out; retry a one-day subwindow or narrower LogQL query, and split further if needed.

## exportLogs(connection, query, start, end, format, directory)

The only tool write operation. It reads the window forward in pages and writes matching lines in full, oldest first, to one new local file in the requested directory. Omitting format uses the connection's configured exportFormat template when one exists, and raw otherwise. For a directory source, raw export writes the assembled record including any truncation marker from `maxEventBytes`. For Loki, `format="raw"` preserves the result of the LogQL pipeline, including transformations from `| line_format`. A template passed as format renders fields locally; an unrecognised plain line is written unchanged unless the template includes {line}. The answer names the effective format. Existing files are never overwritten.

Without directory, the default is <data dir>/exports. A relative directory resolves under that default, while an absolute directory is used directly. By default, the only restriction is the process's filesystem permissions; configured exportRoots, if present, restrict destinations after normalization and symbolic link checks. An empty result creates no file. maxExportLines, maxExportBytes and maxExportDurationMs stop a call and the response gives a start to continue in another file; lines of the last millisecond will repeat. The total duration includes all page requests; each request is capped by the smaller of requestTimeoutMs and the remaining export duration. A Loki or disk error after at least one line keeps the partial file and says where it stopped. If the duration expires before any line is written, the tool returns OPERATION_TIMEOUT without a file.

Paging cannot pass through a nanosecond that contains more lines than Loki returns in one page. The report explicitly says that lines of that nanosecond may be missing; in this case it does not claim a complete export. The answer is the path, counts and status, never the file's contents.

The format template syntax and directory settings are in [connections.md](connections.md).

## Budget and errors

The rendered text budget is maxResponseBytes minus 512 bytes reserved for the JSON-RPC envelope. queryLogs drops lines from the opposite end of the requested order; time bucket output drops trailing rows; discoverLogs drops values or complete label sets from the end of a sorted list. If even a minimal response cannot fit, the service returns Error RESPONSE_BUDGET_EXCEEDED.

Failures return Error <CODE>: <message> with isError=true. Spring AI builds the error result from the exception and currently repeats the text on a second line. Missing or mistyped arguments are rejected by the MCP SDK input validation as Tool (<name>) input validation failed: …; other invalid local arguments are INVALID_ARGUMENT. Loki HTTP 400 query text and a status:error query message are passed to the model, bounded to 400 characters, so it can correct its LogQL. Other upstream bodies and connection secrets are hidden. Transport codes and timeouts are in [http-client.md](http-client.md); an export-wide deadline before the first line returns OPERATION_TIMEOUT.

## Verification

The regular tests use local files, an in-process SFTP server and mock or loopback Loki. StdioSmokeTest starts the packaged jar as a separate process and checks the five tool schemas, text results, budgets, errors, export and clean stdout. integrationTest uses pinned Loki 2.6.1 and 3.6.0 containers. The read only live check is scripts/live_smoke/run_smoke.py.
