package ru.it_spectrum.ai.loki.mcp.service;

import ru.it_spectrum.ai.loki.mcp.client.LokiHttpClient;
import ru.it_spectrum.ai.loki.mcp.client.LokiResponses;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionDefinition;
import ru.it_spectrum.ai.loki.mcp.connection.DirectorySource;
import ru.it_spectrum.ai.loki.mcp.directory.DirectoryLogReader;
import ru.it_spectrum.ai.loki.mcp.directory.DirectoryPage;
import ru.it_spectrum.ai.loki.mcp.error.Errors;
import ru.it_spectrum.ai.loki.mcp.model.LogEvent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Reads one bounded log page as chronologically ordered events from either Loki HTTP or a local directory source.
 */
final class LogEventReader {
    private final LokiHttpClient client;
    private final DirectoryLogReader directoryReader;

    LogEventReader(LokiHttpClient client) {
        this(client, System::nanoTime);
    }

    LogEventReader(LokiHttpClient client, LongSupplier nanoTime) {
        this.client = client;
        this.directoryReader = new DirectoryLogReader(nanoTime);
    }

    DirectoryLogReader.Session openDirectorySession(ConnectionDefinition definition, Integer timeoutMs) {
        if (!(definition.source() instanceof DirectorySource)) return null;
        int effectiveTimeout = timeoutMs == null
                ? definition.limits().requestTimeoutMs()
                : Math.min(timeoutMs, definition.limits().requestTimeoutMs());
        return directoryReader.open(definition, effectiveTimeout);
    }

    Page readPage(ConnectionDefinition definition, String query, Instant start, Instant end, int limit,
                  LokiHttpClient.Direction direction, Integer timeoutMs, String metricError) {
        return readPage(definition, null, query, start, end, limit, direction, timeoutMs, metricError);
    }

    Page readPage(ConnectionDefinition definition, DirectoryLogReader.Session directorySession, String query,
                  Instant start, Instant end, int limit, LokiHttpClient.Direction direction, Integer timeoutMs,
                  String metricError) {
        if (definition.source() instanceof DirectorySource) {
            int effectiveTimeout = timeoutMs == null
                    ? definition.limits().requestTimeoutMs()
                    : Math.min(timeoutMs, definition.limits().requestTimeoutMs());
            DirectoryPage page;
            if (directorySession != null) {
                page = directorySession.readPage(query, start, end, limit, direction, effectiveTimeout);
            } else {
                page = directoryReader.readPage(definition, query, start, end, limit, direction, effectiveTimeout);
            }
            return new Page(page.events(), page.scanLimited(), page.scanNote());
        }
        String connection = definition.name();
        var response = timeoutMs == null
                ? client.queryRange(connection, query, start, end, limit, direction, null)
                : client.queryRange(connection, query, start, end, limit, direction, null, timeoutMs);
        if (!(response.data() instanceof LokiResponses.Streams streams)) {
            throw Errors.invalid(metricError);
        }
        var events = new ArrayList<LogEvent>();
        for (var stream : streams.streams()) {
            for (var entry : stream.entries()) {
                events.add(new LogEvent(entry.timestampNanos(), stream.labels(), entry.line(),
                        entry.structuredMetadata()));
            }
        }
        events.sort(Comparator.comparingLong(LogEvent::nanos)); // Keep upstream order for identical timestamps.
        if (events.size() <= limit) return new Page(events, false, null);
        return new Page(new ArrayList<>(direction == LokiHttpClient.Direction.BACKWARD
                ? events.subList(events.size() - limit, events.size()) : events.subList(0, limit)), false, null);
    }

    record Page(List<LogEvent> events, boolean scanLimited, String scanNote) {
    }
}
