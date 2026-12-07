package ru.it_spectrum.ai.loki.mcp.directory;

import ru.it_spectrum.ai.loki.mcp.model.LogEvent;

import java.util.List;

/**
 * Bounded page returned by {@link DirectoryLogReader}, including whether scanning stopped early due to a limit or
 * concurrent file truncation.
 */
public record DirectoryPage(List<LogEvent> events, boolean scanLimited, String scanNote) {
    public DirectoryPage {
        events = List.copyOf(events);
    }
}
