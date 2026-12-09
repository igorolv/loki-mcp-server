package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Directory backend configuration, local or remote. The path stays out of diagnostics and tool output.
 */
public record DirectorySource(DirectoryLocation location, List<DirectoryFileRule> files) implements ConnectionSource {
    public static final int MAX_FILE_RULES = 32;

    public DirectorySource(Path directory, List<DirectoryFileRule> files) {
        this(new LocalDirectory(directory), files);
    }

    public DirectorySource {
        if (location == null || files == null || files.isEmpty() || files.size() > MAX_FILE_RULES
                || files.stream().anyMatch(Objects::isNull)) {
            throw Errors.configuration();
        }
        files = List.copyOf(files);
    }

    /**
     * Returns the local directory, or {@code null} for a remote directory.
     */
    public Path directory() {
        return location instanceof LocalDirectory local ? local.path() : null;
    }

    /**
     * Returns the first configured rule whose glob matches {@code fileName}, or {@code null}.
     */
    public DirectoryFileRule ruleFor(String fileName) {
        for (DirectoryFileRule rule : files) {
            if (rule.matchesFileName(fileName)) return rule;
        }
        return null;
    }

    @Override
    public String toString() {
        return "DirectorySource[redacted]";
    }
}
