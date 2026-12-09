package ru.it_spectrum.ai.loki.mcp.jdbc;

import ru.it_spectrum.ai.loki.mcp.model.LogEvent;

import java.util.List;

/**
 * Result of reading one bounded page from a {@link ru.it_spectrum.ai.loki.mcp.connection.JdbcSource}.
 */
public record JdbcPage(List<LogEvent> events, boolean scanLimited, String scanNote) {
}
