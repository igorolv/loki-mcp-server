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
import ru.it_spectrum.ai.loki.mcp.directory.DirectoryFileInfo;
import ru.it_spectrum.ai.loki.mcp.directory.DirectoryLogReader;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;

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
    private static final int MAX_FILE_DETAILS = 8;
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String DIRECTORY_LIST_NOTE =
            "The list is set by the connection files globs; start and end do not filter it.";
    private final ConnectionRegistry registry;
    private final LokiHttpClient client;
    private final DirectoryLogReader directoryReader;
    private final Clock clock;

    @Autowired
    public DiscoveryService(ConnectionRegistry registry, LokiHttpClient client) {
        this(registry, client, Clock.systemUTC());
    }

    public DiscoveryService(ConnectionRegistry registry, LokiHttpClient client, Clock clock) {
        this.registry = registry;
        this.client = client;
        this.directoryReader = new DirectoryLogReader();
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
        if (selector != null) return discoverSeries(definition, range, requested, selector);
        if (directory) return discoverDirectory(definition, requested);
        var values = new TreeSet<>(requested == null
                ? client.labels(connection, range.start(), range.end()).values()
                : client.labelValues(connection, requested, range.start(), range.end()).values());
        String header = (requested == null ? "Labels" : "Values of " + requested)
                + " — " + connection + ", " + window(range, definition.timezone()) + ": " + values.size() + ".";
        String footer = requested == null
                ? "Use label=\"<name>\" to list its values; use queryLogs with a LogQL selector to read lines." : "";
        return boundedValues(definition, header, values, requested == null ? MAX_NAMES : MAX_VALUES, footer);
    }

    private String discoverDirectory(ConnectionDefinition definition, String requested) {
        if (requested == null) {
            var values = new TreeSet<>(directoryReader.discoverLabels(definition));
            String header = "Labels — " + definition.name() + ": " + values.size() + ".";
            return boundedValues(definition, header, values, MAX_NAMES,
                    "Use label=\"file\" to list configured files; use queryLogs with a line filter to read lines.");
        }
        var files = directoryReader.discoverFiles(definition);
        var values = new TreeSet<String>();
        for (DirectoryFileInfo file : files) values.add(file.name());
        String header = "Values of file — " + definition.name() + ": " + values.size()
                + (values.size() == 1 ? " configured file." : " configured files.");
        return boundedValues(definition, header, values, MAX_VALUES,
                directoryFilesFooter(files, definition.timezone()));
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

    /**
     * Directory discovery is scoped by the configured file globs, not by start/end. The list still shows the newest
     * files first with their size and modification time, so the model can choose the active file without a scan.
     */
    private String directoryFilesFooter(List<DirectoryFileInfo> files, ZoneId zone) {
        var text = new StringBuilder(DIRECTORY_LIST_NOTE);
        var newest = files.stream()
                .sorted(Comparator.comparingLong(DirectoryFileInfo::lastModifiedMillis).reversed()
                        .thenComparing(DirectoryFileInfo::name))
                .limit(MAX_FILE_DETAILS)
                .toList();
        if (!newest.isEmpty()) {
            text.append("\nFiles by last modification, newest first (size, modified, name):");
            for (DirectoryFileInfo file : newest) {
                text.append("\n  ").append(fileSize(file.sizeBytes())).append("  ")
                        .append(fileModified(file.lastModifiedMillis(), zone)).append("  ").append(file.name());
            }
            if (files.size() > newest.size()) {
                text.append("\n  (+").append(files.size() - newest.size()).append(" older files)");
            }
        }
        return text.toString();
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
        return boundedSeriesText(definition, header, rows, MAX_SERIES, "label sets " + origin,
                directory ? footer + " " + DIRECTORY_LIST_NOTE : footer);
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
        return boundedSeriesText(definition, header, values, MAX_VALUES, "values found among the returned label sets",
                directory ? footer + " " + DIRECTORY_LIST_NOTE : footer);
    }

    private static String where(QueryTime.Range range, ConnectionDefinition definition, boolean directory) {
        return directory ? "" : ", " + window(range, definition.timezone());
    }

    private String boundedSeriesText(ConnectionDefinition definition, String header, TreeSet<String> rows,
                                     int maximum, String unit, String completeFooter) {
        var lines = new ArrayList<>(rows.stream().limit(maximum).toList());
        int budget = definition.limits().maxResponseBytes() - ENVELOPE_BYTES;
        while (true) {
            int hidden = rows.size() - lines.size();
            String footer = hidden > 0 ? "Output limit reached: showing " + lines.size() + " of " + rows.size()
                    + " " + unit + ". Narrow match or the time window." : completeFooter;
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
