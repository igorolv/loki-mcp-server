package ru.it_spectrum.ai.loki.mcp.jdbc;

import java.util.Map;
import java.util.TreeMap;

/**
 * Count result from a {@link ru.it_spectrum.ai.loki.mcp.connection.JdbcSource}.
 */
public record JdbcCount(long total, Map<String, Long> byLabel, TreeMap<Long, Long> byTime,
                        TreeMap<String, TreeMap<Long, Long>> byLabelAndTime,
                        boolean scanLimited, String scanNote) {
}
