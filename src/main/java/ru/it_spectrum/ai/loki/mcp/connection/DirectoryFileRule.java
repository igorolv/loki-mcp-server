package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.nio.charset.Charset;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.List;
import java.util.Objects;

/**
 * File matching, encoding and record-framing rules for one group of files inside a directory connection.
 */
public record DirectoryFileRule(String glob, Charset charset, List<RecordRule> records) {
    public static final int MAX_RECORD_RULES = 16;

    public DirectoryFileRule {
        if (glob == null || glob.isBlank() || glob.length() > 256
                || glob.indexOf('/') >= 0 || glob.indexOf('\\') >= 0 || glob.contains("..")
                || charset == null || records == null || records.isEmpty() || records.size() > MAX_RECORD_RULES
                || records.stream().anyMatch(Objects::isNull)) {
            throw Errors.configuration();
        }
        try {
            FileSystems.getDefault().getPathMatcher("glob:" + glob);
        } catch (IllegalArgumentException ignored) {
            throw Errors.configuration();
        }
        records = List.copyOf(records);
    }

    public boolean matchesFileName(String fileName) {
        PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + glob);
        return matcher.matches(Path.of(fileName));
    }
}
