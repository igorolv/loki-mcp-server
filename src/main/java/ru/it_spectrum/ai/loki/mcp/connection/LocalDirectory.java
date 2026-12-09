package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.nio.file.Path;

/**
 * A directory on the machine running the MCP server. The path stays out of diagnostics and tool output.
 */
public record LocalDirectory(Path path) implements DirectoryLocation {
    public LocalDirectory {
        if (path == null) throw Errors.configuration();
        path = path.toAbsolutePath().normalize();
    }

    @Override
    public String toString() {
        return "LocalDirectory[redacted]";
    }
}
