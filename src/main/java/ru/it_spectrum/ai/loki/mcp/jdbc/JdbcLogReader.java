package ru.it_spectrum.ai.loki.mcp.jdbc;

import ru.it_spectrum.ai.loki.mcp.client.LokiHttpClient;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionDefinition;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcDialect;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcSource;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcTarget;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.error.Errors;
import ru.it_spectrum.ai.loki.mcp.error.LokiOperationException;
import ru.it_spectrum.ai.loki.mcp.model.LogEvent;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.LongSupplier;

/**
 * Read-only JDBC log reader supporting Oracle and PostgreSQL connections configured via {@link JdbcSource}.
 * One connection serves a single tool call; {@link Session} reuses it across multi-page exports.
 */
public final class JdbcLogReader {
    private static final int FETCH_SIZE = 256;
    private static final int CHAR_BUFFER = 4096;
    private static final String TRUNCATED_SUFFIX = " ... [truncated]";
    private final LongSupplier nanoTime;

    public JdbcLogReader() {
        this(System::nanoTime);
    }

    public JdbcLogReader(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    public Session open(ConnectionDefinition definition, int timeoutMs) {
        JdbcSource source = requireJdbc(definition);
        Connection conn = openConnection(source.target(), definition.limits().connectTimeoutMs(), timeoutMs);
        return new Session(definition, source, conn);
    }

    public JdbcPage readPage(ConnectionDefinition definition, String queryText, Instant start, Instant end,
                             int limit, LokiHttpClient.Direction direction, int timeoutMs) {
        try (Session session = open(definition, timeoutMs)) {
            return session.readPage(queryText, start, end, limit, direction, timeoutMs);
        }
    }

    public JdbcCount count(ConnectionDefinition definition, String queryText, Instant start, Instant end,
                           String groupLabel, Long stepSeconds, Long firstBucketSec, Long lastBucketSec,
                           int timeoutMs) {
        try (Session session = open(definition, timeoutMs)) {
            return session.count(queryText, start, end, groupLabel, stepSeconds, firstBucketSec, lastBucketSec,
                    timeoutMs);
        }
    }

    public DiscoverValuesResult discoverValues(ConnectionDefinition definition, String label, String matchSelector,
                                               Instant start, Instant end, int maxValues, int timeoutMs) {
        try (Session session = open(definition, timeoutMs)) {
            return session.discoverValues(label, matchSelector, start, end, maxValues, timeoutMs);
        }
    }

    public DiscoverSeriesResult discoverSeries(ConnectionDefinition definition, String matchSelector,
                                               Instant start, Instant end, int maxSeries, int timeoutMs) {
        try (Session session = open(definition, timeoutMs)) {
            return session.discoverSeries(matchSelector, start, end, maxSeries, timeoutMs);
        }
    }

    public final class Session implements AutoCloseable {
        private final ConnectionDefinition definition;
        private final JdbcSource source;
        private final Connection connection;

        private Session(ConnectionDefinition definition, JdbcSource source, Connection connection) {
            this.definition = definition;
            this.source = source;
            this.connection = connection;
        }

        public JdbcPage readPage(String queryText, Instant start, Instant end, int limit,
                                 LokiHttpClient.Direction direction, int timeoutMs) {
            JdbcQuery query = JdbcQuery.parse(queryText, source.labels());
            int maxScanRows = definition.limits().maxScanRows();
            int maxEventBytes = definition.limits().maxEventBytes();
            boolean needsJavaFilter = query.hasJavaFilters();
            int sqlLimit = needsJavaFilter ? maxScanRows + 1 : limit;
            JdbcSqlBuilder.BuiltSql built = JdbcSqlBuilder.buildQuery(source, query, start, end, direction, sqlLimit);

            long deadlineNanos = nanoTime.getAsLong() + Math.max(1L, timeoutMs) * 1_000_000L;
            var events = new ArrayList<LogEvent>(Math.min(limit, 256));
            int scanned = 0;
            boolean scanLimited = false;
            String scanNote = null;

            try (PreparedStatement stmt = prepare(connection, built, definition.timezone(), timeoutMs);
                 ResultSet rs = stmt.executeQuery()) {
                int labelOffset = source.idColumn() != null ? 3 : 2;
                int fieldOffset = labelOffset + source.labels().size();
                while (rs.next()) {
                    if (needsJavaFilter && nanoTime.getAsLong() >= deadlineNanos) {
                        scanLimited = true;
                        scanNote = "Database scan stopped at requestTimeoutMs after " + scanned + " rows.";
                        break;
                    }
                    if (needsJavaFilter && scanned >= maxScanRows) {
                        scanLimited = true;
                        scanNote = "Database scan stopped at maxScanRows (" + maxScanRows + " rows).";
                        break;
                    }
                    scanned++;
                    Instant ts = readTimestamp(rs, 1, definition.timezone());
                    if (ts == null) continue;
                    Map<String, String> labels = readLabels(rs, labelOffset, source.labels());
                    if (needsJavaFilter && !query.matchesJavaLabels(labels)) continue;
                    Map<String, String> fieldValues = readFields(rs, fieldOffset, source.fields(), maxEventBytes);
                    String line = source.renderLine(fieldValues);
                    if (needsJavaFilter && !query.matchesJavaLine(line)) continue;
                    long nanos = ts.getEpochSecond() * 1_000_000_000L + ts.getNano();
                    events.add(new LogEvent(Long.toString(nanos), labels, line, nonEmptyCopy(fieldValues)));
                    if (events.size() >= limit) break;
                }
            } catch (SQLException e) {
                throw mapSqlException(e);
            }
            if (direction == LokiHttpClient.Direction.BACKWARD) {
                Collections.reverse(events);
            }
            return new JdbcPage(events, scanLimited, scanNote);
        }

        public JdbcCount count(String queryText, Instant start, Instant end, String groupLabel,
                               Long stepSeconds, Long firstBucketSec, Long lastBucketSec, int timeoutMs) {
            JdbcQuery query = JdbcQuery.parse(queryText, source.labels());
            boolean needsJavaFilter = query.hasJavaFilters();
            if (stepSeconds == null && !needsJavaFilter) {
                return groupLabel == null
                        ? countSqlTotal(query, start, end, timeoutMs)
                        : countSqlByLabel(query, start, end, groupLabel, timeoutMs);
            }
            return countStreaming(query, start, end, groupLabel, stepSeconds, firstBucketSec, lastBucketSec, timeoutMs);
        }

        private JdbcCount countSqlTotal(JdbcQuery query, Instant start, Instant end, int timeoutMs) {
            JdbcSqlBuilder.BuiltSql built = JdbcSqlBuilder.buildCountTotal(source, query, start, end);
            try (PreparedStatement stmt = prepare(connection, built, definition.timezone(), timeoutMs);
                 ResultSet rs = stmt.executeQuery()) {
                long total = rs.next() ? rs.getLong(1) : 0L;
                return new JdbcCount(total, Map.of(), new TreeMap<>(), new TreeMap<>(), false, null);
            } catch (SQLException e) {
                throw mapSqlException(e);
            }
        }

        private JdbcCount countSqlByLabel(JdbcQuery query, Instant start, Instant end,
                                          String groupLabel, int timeoutMs) {
            JdbcSqlBuilder.BuiltSql built = JdbcSqlBuilder.buildCountByLabel(source, query, start, end, groupLabel);
            var byLabel = new LinkedHashMap<String, Long>();
            long total = 0L;
            try (PreparedStatement stmt = prepare(connection, built, definition.timezone(), timeoutMs);
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    String key = rs.getString(1);
                    String normalized = key == null ? "" : key;
                    long count = rs.getLong(2);
                    byLabel.merge(normalized, count, Long::sum);
                    total += count;
                }
                return new JdbcCount(total, byLabel, new TreeMap<>(), new TreeMap<>(), false, null);
            } catch (SQLException e) {
                throw mapSqlException(e);
            }
        }

        private JdbcCount countStreaming(JdbcQuery query, Instant start, Instant end, String groupLabel,
                                         Long stepSeconds, Long firstBucketSec, Long lastBucketSec, int timeoutMs) {
            int maxScanRows = definition.limits().maxScanRows();
            int maxEventBytes = definition.limits().maxEventBytes();
            boolean includeFields = query.hasJavaLineFilters();
            JdbcSqlBuilder.BuiltSql built = JdbcSqlBuilder.buildCountScan(
                    source, query, start, end, groupLabel, includeFields, maxScanRows + 1);

            long deadlineNanos = nanoTime.getAsLong() + Math.max(1L, timeoutMs) * 1_000_000L;
            long total = 0L;
            var byLabel = new LinkedHashMap<String, Long>();
            var byTime = new TreeMap<Long, Long>();
            if (stepSeconds != null && groupLabel == null && firstBucketSec != null && lastBucketSec != null) {
                for (long t = firstBucketSec; t <= lastBucketSec; t += stepSeconds) {
                    byTime.put(t, 0L);
                }
            }
            var byLabelAndTime = new TreeMap<String, TreeMap<Long, Long>>();
            int scanned = 0;
            boolean scanLimited = false;
            String scanNote = null;

            var selectedLabels = new ArrayList<String>();
            if (groupLabel != null) selectedLabels.add(groupLabel);
            if (query.hasJavaLabelFilters()) {
                for (String label : source.labels()) {
                    if (!selectedLabels.contains(label)) selectedLabels.add(label);
                }
            }
            int fieldOffset = 2 + selectedLabels.size();

            try (PreparedStatement stmt = prepare(connection, built, definition.timezone(), timeoutMs);
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    if (nanoTime.getAsLong() >= deadlineNanos) {
                        scanLimited = true;
                        scanNote = "Database scan stopped at requestTimeoutMs after " + scanned + " rows.";
                        break;
                    }
                    if (scanned >= maxScanRows) {
                        scanLimited = true;
                        scanNote = "Database scan stopped at maxScanRows (" + maxScanRows + " rows).";
                        break;
                    }
                    scanned++;
                    Instant ts = readTimestamp(rs, 1, definition.timezone());
                    if (ts == null) continue;
                    Map<String, String> labels = readLabels(rs, 2, selectedLabels);
                    if (query.hasJavaLabelFilters() && !query.matchesJavaLabels(labels)) continue;
                    if (includeFields) {
                        Map<String, String> fieldValues = readFields(rs, fieldOffset, source.fields(), maxEventBytes);
                        String line = source.renderLine(fieldValues);
                        if (!query.matchesJavaLine(line)) continue;
                    }
                    total++;
                    String groupValue = groupLabel == null ? "" : labels.getOrDefault(groupLabel, "");
                    if (groupLabel != null && stepSeconds == null) {
                        byLabel.merge(groupValue, 1L, Long::sum);
                    } else if (stepSeconds != null) {
                        long evalSec = Math.floorDiv(ts.getEpochSecond(), stepSeconds) * stepSeconds + stepSeconds;
                        if (firstBucketSec != null && evalSec < firstBucketSec) evalSec = firstBucketSec;
                        if (lastBucketSec != null && evalSec > lastBucketSec) evalSec = lastBucketSec;
                        if (groupLabel == null) {
                            byTime.merge(evalSec, 1L, Long::sum);
                        } else {
                            byLabelAndTime.computeIfAbsent(groupValue, ignored -> new TreeMap<>())
                                    .merge(evalSec, 1L, Long::sum);
                        }
                    }
                }
            } catch (SQLException e) {
                throw mapSqlException(e);
            }
            return new JdbcCount(total, byLabel, byTime, byLabelAndTime, scanLimited, scanNote);
        }

        public DiscoverValuesResult discoverValues(String label, String matchSelector, Instant start, Instant end,
                                                   int maxValues, int timeoutMs) {
            JdbcQuery match = matchSelector == null ? null : JdbcQuery.parseSelector(matchSelector, source.labels());
            if (match != null && match.hasJavaLabelFilters()) {
                DiscoverSeriesResult series = discoverSeries(matchSelector, start, end,
                        definition.limits().maxScanRows(), timeoutMs);
                var values = new TreeSet<String>();
                for (Map<String, String> set : series.series()) {
                    String value = set.get(label);
                    if (value != null && !value.isEmpty()) values.add(value);
                }
                return new DiscoverValuesResult(values, values.size() > maxValues || series.truncated(),
                        series.scanLimited(), series.scanNote());
            }
            JdbcSqlBuilder.BuiltSql built = JdbcSqlBuilder.buildDiscoverValues(
                    source, label, match, start, end, maxValues + 1);
            var values = new TreeSet<String>();
            boolean truncated = false;
            try (PreparedStatement stmt = prepare(connection, built, definition.timezone(), timeoutMs);
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    String value = rs.getString(1);
                    if (value == null || value.isEmpty()) continue;
                    if (values.size() >= maxValues) {
                        truncated = true;
                        break;
                    }
                    values.add(value);
                }
            } catch (SQLException e) {
                throw mapSqlException(e);
            }
            return new DiscoverValuesResult(values, truncated, false, null);
        }

        public DiscoverSeriesResult discoverSeries(String matchSelector, Instant start, Instant end,
                                                   int maxSeries, int timeoutMs) {
            if (source.labels().isEmpty()) {
                return new DiscoverSeriesResult(List.of(), false, false, null);
            }
            JdbcQuery match = matchSelector == null ? null : JdbcQuery.parseSelector(matchSelector, source.labels());
            boolean needsJavaFilter = match != null && match.hasJavaLabelFilters();
            int maxScanRows = definition.limits().maxScanRows();
            int sqlLimit = needsJavaFilter ? maxScanRows + 1 : maxSeries + 1;
            JdbcSqlBuilder.BuiltSql built = JdbcSqlBuilder.buildDiscoverSeries(source, match, start, end, sqlLimit);

            long deadlineNanos = nanoTime.getAsLong() + Math.max(1L, timeoutMs) * 1_000_000L;
            var series = new ArrayList<Map<String, String>>();
            int scanned = 0;
            boolean truncated = false;
            boolean scanLimited = false;
            String scanNote = null;

            try (PreparedStatement stmt = prepare(connection, built, definition.timezone(), timeoutMs);
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    if (needsJavaFilter && nanoTime.getAsLong() >= deadlineNanos) {
                        scanLimited = true;
                        scanNote = "Database scan stopped at requestTimeoutMs after " + scanned + " rows.";
                        break;
                    }
                    if (needsJavaFilter && scanned >= maxScanRows) {
                        scanLimited = true;
                        scanNote = "Database scan stopped at maxScanRows (" + maxScanRows + " rows).";
                        break;
                    }
                    scanned++;
                    Map<String, String> labels = readLabels(rs, 1, source.labels());
                    if (needsJavaFilter && !match.matchesJavaLabels(labels)) continue;
                    if (series.size() >= maxSeries) {
                        truncated = true;
                        break;
                    }
                    series.add(labels);
                }
            } catch (SQLException e) {
                throw mapSqlException(e);
            }
            return new DiscoverSeriesResult(series, truncated, scanLimited, scanNote);
        }

        @Override
        public void close() {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // Close best effort; never leak JDBC details.
            }
        }
    }

    public record DiscoverValuesResult(TreeSet<String> values, boolean truncated,
                                       boolean scanLimited, String scanNote) {
    }

    public record DiscoverSeriesResult(List<Map<String, String>> series, boolean truncated,
                                       boolean scanLimited, String scanNote) {
    }

    private static JdbcSource requireJdbc(ConnectionDefinition definition) {
        if (!(definition.source() instanceof JdbcSource source)) {
            throw new IllegalArgumentException("Expected JDBC connection: " + definition.name());
        }
        return source;
    }

    private static Connection openConnection(JdbcTarget target, int connectTimeoutMs, int requestTimeoutMs) {
        var props = new Properties();
        props.setProperty("user", target.user());
        props.setProperty("password", target.password());
        if (target.dialect() == JdbcDialect.ORACLE && target.url().toLowerCase().startsWith("jdbc:oracle:")) {
            props.setProperty("oracle.net.CONNECT_TIMEOUT", String.valueOf(connectTimeoutMs));
            props.setProperty("oracle.jdbc.ReadTimeout", String.valueOf(requestTimeoutMs));
        } else if (target.dialect() == JdbcDialect.POSTGRESQL
                && target.url().toLowerCase().startsWith("jdbc:postgresql:")) {
            props.setProperty("connectTimeout", String.valueOf(Math.max(1, (int) Math.ceil(connectTimeoutMs / 1000.0))));
            props.setProperty("socketTimeout", String.valueOf(Math.max(1, (int) Math.ceil(requestTimeoutMs / 1000.0))));
            props.setProperty("readOnly", "true");
        }
        try {
            Connection conn = DriverManager.getConnection(target.url(), props);
            try {
                conn.setReadOnly(true);
            } catch (SQLException ignored) {
                // Some drivers do not support setReadOnly after connect; SQL remains SELECT-only.
            }
            try {
                conn.setAutoCommit(false);
            } catch (SQLException ignored) {
                // Best effort for cursor-based streaming fetch.
            }
            return conn;
        } catch (SQLException e) {
            throw mapSqlException(e);
        }
    }

    private static PreparedStatement prepare(Connection connection, JdbcSqlBuilder.BuiltSql built,
                                             ZoneId zone, int timeoutMs) throws SQLException {
        PreparedStatement stmt = connection.prepareStatement(built.sql());
        stmt.setQueryTimeout(Math.max(1, (int) Math.ceil(timeoutMs / 1000.0)));
        stmt.setFetchSize(FETCH_SIZE);
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone(zone));
        List<Object> params = built.params();
        for (int i = 0; i < params.size(); i++) {
            Object param = params.get(i);
            int idx = i + 1;
            if (param instanceof Instant instant) {
                stmt.setTimestamp(idx, Timestamp.from(instant), cal);
            } else if (param instanceof String s) {
                stmt.setString(idx, s);
            } else if (param instanceof Integer n) {
                stmt.setInt(idx, n);
            } else if (param instanceof Long n) {
                stmt.setLong(idx, n);
            } else {
                stmt.setObject(idx, param);
            }
        }
        return stmt;
    }

    private static Instant readTimestamp(ResultSet rs, int index, ZoneId zone) throws SQLException {
        Timestamp ts = rs.getTimestamp(index, Calendar.getInstance(TimeZone.getTimeZone(zone)));
        return ts == null ? null : ts.toInstant();
    }

    private static Map<String, String> readLabels(ResultSet rs, int startIndex, List<String> labelNames)
            throws SQLException {
        var labels = new LinkedHashMap<String, String>();
        for (int i = 0; i < labelNames.size(); i++) {
            String value = rs.getString(startIndex + i);
            if (value != null && !value.isEmpty()) {
                labels.put(labelNames.get(i), value);
            }
        }
        return labels;
    }

    private static Map<String, String> readFields(ResultSet rs, int startIndex, List<String> fieldNames,
                                                  int maxEventBytes) throws SQLException {
        var values = new LinkedHashMap<String, String>();
        int remaining = maxEventBytes;
        for (int i = 0; i < fieldNames.size(); i++) {
            String text = readBoundedText(rs, startIndex + i, Math.max(0, remaining));
            values.put(fieldNames.get(i), text);
            remaining -= text.getBytes(StandardCharsets.UTF_8).length;
        }
        return values;
    }

    private static Map<String, String> nonEmptyCopy(Map<String, String> values) {
        var result = new LinkedHashMap<String, String>();
        for (var entry : values.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    private static String readBoundedText(ResultSet rs, int colIndex, int maxBytes) throws SQLException {
        Object raw = rs.getObject(colIndex);
        if (raw == null) return "";
        if (raw instanceof Clob clob) {
            try {
                return readClob(clob, maxBytes);
            } finally {
                try {
                    clob.free();
                } catch (SQLException | AbstractMethodError ignored) {
                    // Best effort cleanup.
                }
            }
        }
        return truncateUtf8(raw.toString(), maxBytes);
    }

    private static String readClob(Clob clob, int maxBytes) throws SQLException {
        if (maxBytes <= 0) return TRUNCATED_SUFFIX;
        try (Reader reader = clob.getCharacterStream()) {
            if (reader == null) return "";
            var sb = new StringBuilder();
            char[] buf = new char[CHAR_BUFFER];
            int usedBytes = 0;
            int read;
            while ((read = reader.read(buf)) >= 0) {
                for (int i = 0; i < read; i++) {
                    char c = buf[i];
                    int charBytes = utf8ByteLength(c);
                    if (usedBytes + charBytes > maxBytes) {
                        sb.append(TRUNCATED_SUFFIX);
                        return sb.toString();
                    }
                    sb.append(c);
                    usedBytes += charBytes;
                }
            }
            return sb.toString();
        } catch (IOException e) {
            throw Errors.failure(ErrorCode.UPSTREAM_QUERY_ERROR, "Failed to read database CLOB value.");
        }
    }

    private static String truncateUtf8(String text, int maxBytes) {
        if (text.isEmpty()) return "";
        if (maxBytes <= 0) return TRUNCATED_SUFFIX;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return text;
        var sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int charBytes = utf8ByteLength(c);
            if (used + charBytes > maxBytes) break;
            sb.append(c);
            used += charBytes;
        }
        sb.append(TRUNCATED_SUFFIX);
        return sb.toString();
    }

    private static int utf8ByteLength(char c) {
        if (c <= 0x7F) return 1;
        if (c <= 0x7FF) return 2;
        if (Character.isHighSurrogate(c) || Character.isLowSurrogate(c)) return 2;
        return 3;
    }

    private static LokiOperationException mapSqlException(SQLException e) {
        String state = e.getSQLState();
        int vendorCode = e.getErrorCode();
        if (e instanceof SQLTimeoutException || "57014".equals(state) || vendorCode == 1013) {
            return Errors.failure(ErrorCode.UPSTREAM_TIMEOUT,
                    "Database query timed out; narrow the time window or query.");
        }
        if (e instanceof SQLTransientConnectionException
                || e instanceof SQLNonTransientConnectionException
                || (state != null && state.startsWith("08"))) {
            return Errors.failure(ErrorCode.UPSTREAM_CONNECTION_ERROR,
                    "Cannot connect to the configured database.");
        }
        return Errors.failure(ErrorCode.UPSTREAM_QUERY_ERROR,
                "Database query failed; check the connection configuration or narrow the query.");
    }
}
