package ru.it_spectrum.ai.loki.mcp.service;

import ru.it_spectrum.ai.loki.mcp.error.Errors;
import ru.it_spectrum.ai.loki.mcp.error.LokiOperationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import ru.it_spectrum.ai.loki.mcp.client.LokiHttpClient;
import ru.it_spectrum.ai.loki.mcp.client.LokiResponses.SeriesResponse;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionDefinition;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionRegistry;
import ru.it_spectrum.ai.loki.mcp.connection.DirectorySource;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcSource;
import ru.it_spectrum.ai.loki.mcp.directory.DirectoryFileInfo;
import ru.it_spectrum.ai.loki.mcp.directory.DirectoryLogReader;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.jdbc.JdbcLogReader;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static ru.it_spectrum.ai.loki.mcp.service.ResponseText.ENVELOPE_BYTES;
import static ru.it_spectrum.ai.loki.mcp.service.ResponseText.assemble;
import static ru.it_spectrum.ai.loki.mcp.service.ResponseText.bytes;
import static ru.it_spectrum.ai.loki.mcp.service.ResponseText.truncate;
import static ru.it_spectrum.ai.loki.mcp.service.ResponseText.window;

/**
 * Lists label names, values or stream label sets for a time window, without sampling log lines.
 */
@Service
public class DiscoveryService {
    private static final int MAX_NAMES = 100;
    private static final int MAX_VALUES = 200;
    private static final int MAX_SERIES = 50;
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String DIRECTORY_LIST_NOTE =
            "The list is set by the connection files globs; start and end do not filter it.";
    private final ConnectionRegistry registry;
    private final LokiHttpClient client;
    private final DirectoryLogReader directoryReader;
    private final JdbcLogReader jdbcReader;
    private final Clock clock;

    @Autowired
    public DiscoveryService(ConnectionRegistry registry, LokiHttpClient client) {
        this(registry, client, Clock.systemUTC());
    }

    public DiscoveryService(ConnectionRegistry registry, LokiHttpClient client, Clock clock) {
        this.registry = registry;
        this.client = client;
        this.directoryReader = new DirectoryLogReader();
        this.jdbcReader = new JdbcLogReader();
        this.clock = clock;
    }

    public String discover(String connection, String start, String end, String label, String match) {
        var definition = registry.require(connection);
        String selector = match == null ? null : match.strip();
        if (selector != null && (selector.length() < 3 || !selector.startsWith("{") || !selector.endsWith("}")
                || selector.substring(1, selector.length() - 1).isBlank())) {
            throw Errors.invalid("match must be a non-empty LogQL stream selector, e.g. {app=\"api\"}; no line filters.");
        }
        boolean directory = definition.source() instanceof DirectorySource;
        var range = QueryTime.range(start, end, clock.instant(), definition.timezone(),
                selector == null || directory ? definition.limits().maxDiscoveryIntervalSeconds()
                        : definition.limits().maxSeriesIntervalSeconds());
        String requested = label == null || label.isBlank() ? null : label.strip();
        if (requested != null && !requested.matches("[a-zA-Z_][a-zA-Z0-9_]*")) {
            throw Errors.invalid("label must be a label name, e.g. \"app\".");
        }
        if (directory && requested != null && !"file".equals(requested)) {
            throw Errors.invalid("Directory connections expose only the \"file\" label. Use queryLogs with a line "
                    + "filter such as |= \"ERROR\" to search levels, logger names and messages.");
        }
        if (definition.source() instanceof JdbcSource jdbc && requested != null && !jdbc.hasLabel(requested)) {
            String available = jdbc.labels().isEmpty()
                    ? "This JDBC connection defines no labels; use queryLogs with {} and line filters."
                    : "Available labels: " + String.join(", ", jdbc.labels()) + ".";
            throw Errors.invalid("Unknown label \"" + requested + "\". " + available);
        }
        if (selector != null) return discoverSeries(definition, range, requested, selector);
        if (directory) return discoverDirectory(definition, requested);
        if (definition.source() instanceof JdbcSource jdbc) return discoverJdbc(definition, jdbc, range, requested);
        var values = new TreeSet<>(requested == null
                ? client.labels(connection, range.start(), range.end()).values()
                : client.labelValues(connection, requested, range.start(), range.end()).values());
        String header = (requested == null ? "Labels" : "Values of " + requested)
                + " — " + connection + ", " + window(range, definition.timezone()) + ": " + values.size() + ".";
        String footer = requested == null
                ? "Use label=\"<name>\" to list its values; use queryLogs with a LogQL selector to read lines." : "";
        return boundedValues(definition, header, values, requested == null ? MAX_NAMES : MAX_VALUES, footer);
    }

    private String discoverJdbc(ConnectionDefinition definition, JdbcSource jdbc, QueryTime.Range range,
                                String requested) {
        if (requested == null) {
            var values = new TreeSet<>(jdbc.labels());
            String header = "Labels — " + definition.name() + ": " + values.size() + ".";
            String footer = values.isEmpty()
                    ? "This connection defines no labels; use queryLogs with {} and a line filter."
                    : "Use label=\"<name>\" to list its values; use queryLogs with a LogQL selector to read lines.";
            return boundedValues(definition, header, values, MAX_NAMES, footer);
        }
        int timeoutMs = definition.limits().requestTimeoutMs();
        var result = jdbcReader.discoverValues(definition, requested, null, range.start(), range.end(),
                MAX_VALUES, timeoutMs);
        String header = "Values of " + requested + " — " + definition.name() + ", "
                + window(range, definition.timezone()) + ": "
                + (result.truncated() ? "at least " + result.values().size() : result.values().size()) + ".";
        String footer = result.truncated()
                ? "Output limit reached: showing first " + result.values().size()
                        + " distinct values. Narrow the time window or use match."
                : "";
        return boundedValues(definition, header, result.values(), MAX_VALUES, footer);
    }

    private String discoverDirectory(ConnectionDefinition definition, String requested) {
        if (requested == null) {
            var values = new TreeSet<>(directoryReader.discoverLabels(definition));
            String header = "Labels — " + definition.name() + ": " + values.size() + ".";
            return boundedValues(definition, header, values, MAX_NAMES,
                    "Use label=\"file\" to list configured files; use queryLogs with a line filter to read lines.");
        }
        var files = directoryReader.discoverFiles(definition);
        String header = "Values of file — " + definition.name() + ": " + files.size()
                + (files.size() == 1 ? " configured file." : " configured files.") + "\n" + DIRECTORY_LIST_NOTE;
        if (!files.isEmpty()) header += "\nFiles by last modification, newest first (size, modified, name):";
        var rows = files.stream()
                .sorted(Comparator.comparingLong(DirectoryFileInfo::lastModifiedMillis).reversed()
                        .thenComparing(DirectoryFileInfo::name))
                .limit(MAX_VALUES)
                .map(file -> "  " + fileSize(file.sizeBytes()) + "  "
                        + fileModified(file.lastModifiedMillis(), definition.timezone()) + "  " + escape(file.name()))
                .toList();
        return boundedRows(definition, header, rows, files.size(), "configured files", "", "Narrow match.");
    }

    private String boundedValues(ConnectionDefinition definition, String header, TreeSet<String> values,
                                 int maximum, String completeFooter) {
        var lines = new ArrayList<>(values.stream().limit(maximum).map(value -> truncate(value, 200)).toList());
        int budget = definition.limits().maxResponseBytes() - ENVELOPE_BYTES;
        while (true) {
            int hidden = values.size() - lines.size();
            String footer = hidden > 0 ? "(+" + hidden + " more; only the first values are shown)" : completeFooter;
            String text = assemble(header, lines, footer);
            if (bytes(text) <= budget) return text;
            if (lines.isEmpty()) throw Errors.failure(ErrorCode.RESPONSE_BUDGET_EXCEEDED,
                    "Label output does not fit maxResponseBytes of this connection. Raise the limit.");
            lines.removeLast();
        }
    }

    private static String fileSize(long bytes) {
        if (bytes < 0) return "?";
        if (bytes >= 1024L * 1024) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        if (bytes >= 1024L) return (bytes / 1024L) + " KB";
        return bytes + " B";
    }

    private static String fileModified(long millis, ZoneId zone) {
        if (millis <= 0) return "unknown";
        return FILE_TIME.format(Instant.ofEpochMilli(millis).atZone(zone));
    }

    private String discoverSeries(ConnectionDefinition definition, QueryTime.Range range, String label, String match) {
        if (definition.source() instanceof DirectorySource) {
            var response = new SeriesResponse(directoryReader.discoverSeries(definition, match));
            if (label == null) return seriesText(definition, range, response, "found in directory", true);
            return scopedValuesText(definition, range, label, response, "found in directory", true);
        }
        if (definition.source() instanceof JdbcSource) {
            int timeoutMs = definition.limits().requestTimeoutMs();
            if (label != null) {
                var result = jdbcReader.discoverValues(definition, label, match, range.start(), range.end(),
                        MAX_VALUES, timeoutMs);
                String header = "Values of " + label + " among matching rows — " + definition.name() + ", "
                        + window(range, definition.timezone()) + ": "
                        + (result.truncated() ? "at least " + result.values().size() : result.values().size()) + ".";
                var footer = new StringBuilder();
                if (result.scanNote() != null) footer.append(result.scanNote()).append(' ');
                if (result.truncated()) {
                    footer.append("Output limit reached: showing first ").append(result.values().size())
                            .append(" distinct values. Narrow match or the time window.");
                } else {
                    footer.append("These values describe configured labels, not log-line counts; "
                            + "use countLogs or queryLogs to check lines.");
                }
                return boundedValues(definition, header, result.values(), MAX_VALUES, footer.toString());
            }
            var result = jdbcReader.discoverSeries(definition, match, range.start(), range.end(),
                    MAX_SERIES, timeoutMs);
            var response = new SeriesResponse(result.series());
            var rows = new TreeSet<String>();
            for (Map<String, String> labels : response.labelSets()) rows.add(labelSet(labels));
            String header = "Series — " + definition.name() + ", " + window(range, definition.timezone())
                    + ": " + (result.truncated() ? "at least " + rows.size() : rows.size())
                    + " label sets found in database.";
            var footer = new StringBuilder();
            if (result.scanNote() != null) footer.append(result.scanNote()).append(' ');
            if (result.truncated()) {
                footer.append("Output limit reached: showing first ").append(rows.size())
                        .append(" label sets. Narrow match or the time window.");
            } else {
                footer.append("Label sets do not count log lines; use countLogs or queryLogs to check lines in the window.");
            }
            return boundedRows(definition, header, rows.stream().limit(MAX_SERIES).toList(), rows.size(),
                    "label sets found in database", footer.toString(), "Narrow match or the time window.");
        }
        SeriesResponse response;
        try {
            response = client.series(definition.name(), match, range.start(), range.end());
        } catch (LokiOperationException failure) {
            if (failure.error().code() == ErrorCode.UPSTREAM_RESPONSE_TOO_LARGE) {
                throw Errors.failure(ErrorCode.UPSTREAM_RESPONSE_TOO_LARGE,
                        "Loki series response exceeds maxHttpResponseBytes; no complete result is available. "
                                + "Narrow match or the time window.");
            }
            if (failure.error().code() == ErrorCode.UPSTREAM_TIMEOUT) {
                throw Errors.failure(ErrorCode.UPSTREAM_TIMEOUT,
                        "Loki series request timed out. Narrow match or the time window.");
            }
            throw failure;
        }
        if (label == null) return seriesText(definition, range, response, "returned by Loki", false);
        return scopedValuesText(definition, range, label, response, "returned by Loki", false);
    }

    private String seriesText(ConnectionDefinition definition, QueryTime.Range range, SeriesResponse response,
                              String origin, boolean directory) {
        var rows = new TreeSet<String>();
        for (Map<String, String> labels : response.labelSets()) rows.add(labelSet(labels));
        String header = "Series — " + definition.name() + where(range, definition, directory)
                + ": " + rows.size() + " label sets " + origin + ".";
        String footer = "Label sets do not count log lines; use countLogs or queryLogs to check lines"
                + (directory ? "." : " in the window.");
        return boundedRows(definition, header, rows.stream().limit(MAX_SERIES).toList(), rows.size(),
                "label sets " + origin,
                directory ? footer + " " + DIRECTORY_LIST_NOTE : footer,
                directory ? "Narrow match." : "Narrow match or the time window.");
    }

    private String scopedValuesText(ConnectionDefinition definition, QueryTime.Range range, String label,
                                    SeriesResponse response, String origin, boolean directory) {
        var values = new TreeSet<String>();
        for (Map<String, String> labels : response.labelSets()) {
            if (labels.containsKey(label)) values.add(quote(labels.get(label)));
        }
        String header = "Values of " + label + " among series — " + definition.name()
                + where(range, definition, directory) + ": " + values.size() + " values from "
                + response.labelSets().size() + " label sets " + origin + ".";
        String footer = "These values describe stream labels, not log-line counts; "
                + "use countLogs or queryLogs to check lines.";
        return boundedRows(definition, header, values.stream().limit(MAX_VALUES).toList(), values.size(),
                "values found among the returned label sets",
                directory ? footer + " " + DIRECTORY_LIST_NOTE : footer,
                directory ? "Narrow match." : "Narrow match or the time window.");
    }

    private static String where(QueryTime.Range range, ConnectionDefinition definition, boolean directory) {
        return directory ? "" : ", " + window(range, definition.timezone());
    }

    private String boundedRows(ConnectionDefinition definition, String header, List<String> rows, int total,
                               String unit, String completeFooter, String narrowHint) {
        var lines = new ArrayList<>(rows);
        int budget = definition.limits().maxResponseBytes() - ENVELOPE_BYTES;
        while (true) {
            int hidden = total - lines.size();
            String footer = hidden > 0 ? "Output limit reached: showing " + lines.size() + " of " + total
                    + " " + unit + ". " + narrowHint : completeFooter;
            String text = assemble(header, lines, footer);
            if (bytes(text) <= budget) return text;
            if (lines.isEmpty()) throw Errors.failure(ErrorCode.RESPONSE_BUDGET_EXCEEDED,
                    "Series output does not fit maxResponseBytes of this connection. Raise the limit.");
            lines.removeLast();
        }
    }

    private String labelSet(Map<String, String> labels) {
        var parts = new ArrayList<String>();
        for (var entry : new TreeMap<>(labels).entrySet()) parts.add(escape(entry.getKey()) + "=" + quote(entry.getValue()));
        return "{" + String.join(", ", parts) + "}";
    }

    private String quote(String value) {
        return "\"" + escape(value) + "\"";
    }

    private String escape(String value) {
        var text = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == '"') text.append('\\').append(c);
            else if (c == '\n') text.append("\\n");
            else if (c == '\r') text.append("\\r");
            else if (c == '\t') text.append("\\t");
            else if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || Character.getType(c) == Character.LINE_SEPARATOR
                    || Character.getType(c) == Character.PARAGRAPH_SEPARATOR)
                text.append("\\u").append(String.format("%04x", (int) c));
            else text.append(c);
        }
        return text.toString();
    }
}
