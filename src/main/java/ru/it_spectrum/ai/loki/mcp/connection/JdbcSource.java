package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Database log source backed by one operator-configured SELECT query and column mapping.
 * The SQL text and JDBC target stay out of diagnostics and MCP output.
 */
public record JdbcSource(JdbcTarget target, String sql, String timestampColumn, String idColumn,
                         List<String> labels, List<String> fields, String lineTemplate) implements ConnectionSource {
    public static final int MAX_SQL_CHARS = 16_384;
    public static final int MAX_LABELS = 32;
    public static final int MAX_FIELDS = 32;
    public static final int MAX_LINE_TEMPLATE_CHARS = 4096;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    private static final Pattern STARTS_WITH_SELECT = Pattern.compile("(?is)^\\s*(SELECT|WITH)\\b.*");
    private static final Pattern FORBIDDEN_SQL = Pattern.compile(
            "(?i)\\b(INSERT|UPDATE|DELETE|MERGE|DROP|ALTER|CREATE|TRUNCATE|GRANT|REVOKE|CALL|EXEC|EXECUTE)\\b");

    public JdbcSource {
        if (target == null || sql == null || sql.isBlank() || sql.length() > MAX_SQL_CHARS) {
            throw Errors.configuration();
        }
        String trimmedSql = sql.strip();
        if (!STARTS_WITH_SELECT.matcher(trimmedSql).matches()
                || trimmedSql.indexOf(';') >= 0
                || trimmedSql.contains("--")
                || trimmedSql.contains("/*")
                || trimmedSql.contains("*/")
                || FORBIDDEN_SQL.matcher(trimmedSql).find()) {
            throw Errors.configuration();
        }
        sql = trimmedSql;
        if (!validIdentifier(timestampColumn)) throw Errors.configuration();
        if (idColumn != null) {
            if (!validIdentifier(idColumn) || idColumn.equalsIgnoreCase(timestampColumn)) {
                throw Errors.configuration();
            }
        }
        labels = labels == null ? List.of() : List.copyOf(labels);
        if (labels.size() > MAX_LABELS) throw Errors.configuration();
        Set<String> seenLabels = new HashSet<>();
        for (String label : labels) {
            if (!validIdentifier(label)
                    || label.equalsIgnoreCase(timestampColumn)
                    || (idColumn != null && label.equalsIgnoreCase(idColumn))
                    || !seenLabels.add(label.toLowerCase(Locale.ROOT))) {
                throw Errors.configuration();
            }
        }
        if (fields == null || fields.isEmpty() || fields.size() > MAX_FIELDS) {
            throw Errors.configuration();
        }
        fields = List.copyOf(fields);
        Set<String> seenFields = new HashSet<>();
        for (String field : fields) {
            if (!validIdentifier(field) || !seenFields.add(field.toLowerCase(Locale.ROOT))) {
                throw Errors.configuration();
            }
        }
        if (lineTemplate != null) {
            if (lineTemplate.isBlank() || lineTemplate.length() > MAX_LINE_TEMPLATE_CHARS) {
                throw Errors.configuration();
            }
            validateTemplate(lineTemplate, new HashSet<>(fields));
        }
    }

    public static boolean validIdentifier(String value) {
        return value != null && IDENTIFIER.matcher(value).matches();
    }

    public boolean hasLabel(String name) {
        return name != null && labels.contains(name);
    }

    /**
     * Renders one event line from the configured template, or joins non-empty field values with newlines.
     */
    public String renderLine(Map<String, String> fieldValues) {
        if (lineTemplate == null) {
            var parts = new ArrayList<String>(fields.size());
            for (String field : fields) {
                String value = fieldValues.get(field);
                if (value != null && !value.isEmpty()) parts.add(value);
            }
            return String.join("\n", parts);
        }
        var out = new StringBuilder();
        int i = 0;
        while (i < lineTemplate.length()) {
            char c = lineTemplate.charAt(i);
            if (c == '{') {
                if (i + 1 < lineTemplate.length() && lineTemplate.charAt(i + 1) == '{') {
                    out.append('{');
                    i += 2;
                    continue;
                }
                int close = lineTemplate.indexOf('}', i + 1);
                String name = lineTemplate.substring(i + 1, close);
                String value = fieldValues.get(name);
                if (value != null) out.append(value);
                i = close + 1;
            } else if (c == '}' && i + 1 < lineTemplate.length() && lineTemplate.charAt(i + 1) == '}') {
                out.append('}');
                i += 2;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static void validateTemplate(String template, Set<String> allowedFields) {
        int i = 0;
        while (i < template.length()) {
            char c = template.charAt(i);
            if (c == '{') {
                if (i + 1 < template.length() && template.charAt(i + 1) == '{') {
                    i += 2;
                    continue;
                }
                int close = template.indexOf('}', i + 1);
                if (close < 0) throw Errors.configuration();
                String name = template.substring(i + 1, close);
                if (!allowedFields.contains(name)) throw Errors.configuration();
                i = close + 1;
            } else if (c == '}') {
                if (i + 1 < template.length() && template.charAt(i + 1) == '}') {
                    i += 2;
                    continue;
                }
                throw Errors.configuration();
            } else {
                i++;
            }
        }
    }

    @Override
    public String toString() {
        return "JdbcSource[redacted]";
    }
}
