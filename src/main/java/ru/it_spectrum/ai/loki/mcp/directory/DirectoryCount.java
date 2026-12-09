package ru.it_spectrum.ai.loki.mcp.directory;

import java.util.Map;
import java.util.TreeMap;

/**
 * Streaming count result from a {@link ru.it_spectrum.ai.loki.mcp.connection.DirectorySource}, including whether
 * scanning stopped early due to a limit or concurrent file change, and a non-fatal note for a file whose content
 * matched no record start.
 */
public record DirectoryCount(long total, Map<String, Long> byLabel, TreeMap<Long, Long> byTime,
                             TreeMap<String, TreeMap<Long, Long>> byLabelAndTime,
                             boolean scanLimited, String scanNote) {
}
