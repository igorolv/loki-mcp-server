package ru.it_spectrum.ai.loki.mcp.directory;

/**
 * A configured file's name and metadata. The directory path itself is not part of this value.
 */
public record DirectoryFileInfo(String name, long sizeBytes, long lastModifiedMillis) {
}
