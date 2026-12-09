package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

/**
 * A POSIX directory on an SSH host. The target and the remote path stay out of diagnostics and tool output.
 */
public record SshDirectory(SshTarget target, String path) implements DirectoryLocation {
    private static final int MAX_PATH_CHARS = 4096;

    public SshDirectory {
        if (target == null || path == null || path.length() > MAX_PATH_CHARS
                || !path.startsWith("/") || path.indexOf('\\') >= 0
                || path.chars().anyMatch(Character::isISOControl)) {
            throw Errors.configuration();
        }
        path = normalize(path);
    }

    private static String normalize(String path) {
        String normalized = path.replaceAll("/{2,}", "/");
        for (String part : normalized.split("/")) {
            if ("..".equals(part) || ".".equals(part)) throw Errors.configuration();
        }
        if (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    @Override
    public String toString() {
        return "SshDirectory[redacted]";
    }
}
