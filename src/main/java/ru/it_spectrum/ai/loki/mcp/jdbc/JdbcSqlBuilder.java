package ru.it_spectrum.ai.loki.mcp.jdbc;

import ru.it_spectrum.ai.loki.mcp.client.LokiHttpClient;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcDialect;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds parameterized read-only SQL queries wrapping a configured {@link JdbcSource#sql()} subquery.
 * Every user-supplied value is bound as a positional {@code ?} parameter.
 */
public final class JdbcSqlBuilder {
    private JdbcSqlBuilder() {
    }

    public static BuiltSql buildQuery(JdbcSource source, JdbcQuery query, Instant start, Instant end,
                                      LokiHttpClient.Direction direction, int rowLimit) {
        var selectCols = new ArrayList<String>();
        selectCols.add("q." + source.timestampColumn());
        if (source.idColumn() != null) selectCols.add("q." + source.idColumn());
        for (String label : source.labels()) selectCols.add("q." + label);
        for (String field : source.fields()) selectCols.add("q." + field);

        var params = new ArrayList<Object>();
        StringBuilder inner = new StringBuilder();
        inner.append("SELECT ").append(String.join(", ", selectCols))
                .append(" FROM (").append(source.sql()).append(") q");
        appendWhere(inner, params, source, query, start, end);
        String dir = direction == LokiHttpClient.Direction.BACKWARD ? "DESC" : "ASC";
        inner.append(" ORDER BY q.").append(source.timestampColumn()).append(' ').append(dir);
        if (source.idColumn() != null) {
            inner.append(", q.").append(source.idColumn()).append(' ').append(dir);
        }
        return wrapLimit(source.target().dialect(), inner.toString(), params, rowLimit);
    }

    public static BuiltSql buildCountTotal(JdbcSource source, JdbcQuery query, Instant start, Instant end) {
        var params = new ArrayList<Object>();
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT COUNT(*) FROM (").append(source.sql()).append(") q");
        appendWhere(sql, params, source, query, start, end);
        return new BuiltSql(sql.toString(), List.copyOf(params));
    }

    public static BuiltSql buildCountByLabel(JdbcSource source, JdbcQuery query, Instant start, Instant end,
                                             String groupLabel) {
        var params = new ArrayList<Object>();
        StringBuilder sql = new StringBuilder();
        sql.append("SELECT q.").append(groupLabel).append(", COUNT(*) FROM (").append(source.sql()).append(") q");
        appendWhere(sql, params, source, query, start, end);
        sql.append(" GROUP BY q.").append(groupLabel);
        return new BuiltSql(sql.toString(), List.copyOf(params));
    }

    /**
     * Selects the minimal columns required for streaming count (time buckets or Java-side regex filtering).
     */
    public static BuiltSql buildCountScan(JdbcSource source, JdbcQuery query, Instant start, Instant end,
                                          String groupLabel, boolean includeFields, int rowLimit) {
        var selectCols = new ArrayList<String>();
        selectCols.add("q." + source.timestampColumn());
        var added = new ArrayList<String>();
        if (groupLabel != null) {
            selectCols.add("q." + groupLabel);
            added.add(groupLabel);
        }
        if (query.hasJavaLabelFilters()) {
            for (String label : source.labels()) {
                if (!added.contains(label)) {
                    selectCols.add("q." + label);
                    added.add(label);
                }
            }
        }
        if (includeFields) {
            for (String field : source.fields()) {
                selectCols.add("q." + field);
            }
        }
        var params = new ArrayList<Object>();
        StringBuilder inner = new StringBuilder();
        inner.append("SELECT ").append(String.join(", ", selectCols))
                .append(" FROM (").append(source.sql()).append(") q");
        appendWhere(inner, params, source, query, start, end);
        return wrapLimit(source.target().dialect(), inner.toString(), params, rowLimit);
    }

    public static BuiltSql buildDiscoverValues(JdbcSource source, String label, JdbcQuery match,
                                               Instant start, Instant end, int rowLimit) {
        var params = new ArrayList<Object>();
        StringBuilder inner = new StringBuilder();
        inner.append("SELECT DISTINCT q.").append(label)
                .append(" FROM (").append(source.sql()).append(") q");
        appendWhere(inner, params, source, match, start, end);
        inner.append(" AND q.").append(label).append(" IS NOT NULL");
        inner.append(" ORDER BY q.").append(label).append(" ASC");
        return wrapLimit(source.target().dialect(), inner.toString(), params, rowLimit);
    }

    public static BuiltSql buildDiscoverSeries(JdbcSource source, JdbcQuery match,
                                               Instant start, Instant end, int rowLimit) {
        var selectCols = new ArrayList<String>();
        for (String label : source.labels()) selectCols.add("q." + label);
        var params = new ArrayList<Object>();
        StringBuilder inner = new StringBuilder();
        inner.append("SELECT DISTINCT ").append(String.join(", ", selectCols))
                .append(" FROM (").append(source.sql()).append(") q");
        appendWhere(inner, params, source, match, start, end);
        return wrapLimit(source.target().dialect(), inner.toString(), params, rowLimit);
    }

    private static void appendWhere(StringBuilder sql, List<Object> params, JdbcSource source, JdbcQuery query,
                                    Instant start, Instant end) {
        JdbcDialect dialect = source.target().dialect();
        sql.append(" WHERE q.").append(source.timestampColumn()).append(" >= ? AND q.")
                .append(source.timestampColumn()).append(" <= ?");
        params.add(start);
        params.add(end);
        if (query == null) return;
        for (JdbcQuery.LabelMatcher matcher : query.matchers()) {
            String col = "q." + matcher.label();
            if (matcher.op() == JdbcQuery.Op.EQ) {
                if (matcher.value().isEmpty()) {
                    if (dialect == JdbcDialect.ORACLE) {
                        sql.append(" AND ").append(col).append(" IS NULL");
                    } else {
                        sql.append(" AND (").append(col).append(" IS NULL OR ").append(col).append(" = '')");
                    }
                } else {
                    sql.append(" AND ").append(col).append(" = ?");
                    params.add(matcher.value());
                }
            } else if (matcher.op() == JdbcQuery.Op.NEQ) {
                if (matcher.value().isEmpty()) {
                    if (dialect == JdbcDialect.ORACLE) {
                        sql.append(" AND ").append(col).append(" IS NOT NULL");
                    } else {
                        sql.append(" AND ").append(col).append(" IS NOT NULL AND ").append(col).append(" <> ''");
                    }
                } else {
                    sql.append(" AND (").append(col).append(" IS NULL OR ").append(col).append(" <> ?)");
                    params.add(matcher.value());
                }
            }
        }
        for (JdbcQuery.LineFilter filter : query.filters()) {
            if (filter.value().isEmpty()) continue;
            if (filter.op() == JdbcQuery.Op.EQ) {
                sql.append(" AND (");
                for (int i = 0; i < source.fields().size(); i++) {
                    if (i > 0) sql.append(" OR ");
                    appendContainsExpr(sql, dialect, "q." + source.fields().get(i));
                    params.add(filter.value());
                }
                sql.append(')');
            } else if (filter.op() == JdbcQuery.Op.NEQ) {
                sql.append(" AND (");
                for (int i = 0; i < source.fields().size(); i++) {
                    if (i > 0) sql.append(" AND ");
                    appendNotContainsExpr(sql, dialect, "q." + source.fields().get(i));
                    params.add(filter.value());
                }
                sql.append(')');
            }
        }
    }

    private static void appendContainsExpr(StringBuilder sql, JdbcDialect dialect, String col) {
        if (dialect == JdbcDialect.ORACLE) {
            sql.append("DBMS_LOB.INSTR(").append(col).append(", ?) > 0");
        } else {
            sql.append("POSITION(? IN CAST(").append(col).append(" AS TEXT)) > 0");
        }
    }

    private static void appendNotContainsExpr(StringBuilder sql, JdbcDialect dialect, String col) {
        if (dialect == JdbcDialect.ORACLE) {
            sql.append("NVL(DBMS_LOB.INSTR(").append(col).append(", ?), 0) = 0");
        } else {
            sql.append("COALESCE(POSITION(? IN CAST(").append(col).append(" AS TEXT)), 0) = 0");
        }
    }

    private static BuiltSql wrapLimit(JdbcDialect dialect, String innerSql, List<Object> params, int rowLimit) {
        if (dialect == JdbcDialect.ORACLE) {
            params.add(rowLimit);
            return new BuiltSql("SELECT * FROM (" + innerSql + ") WHERE ROWNUM <= ?", List.copyOf(params));
        }
        params.add(rowLimit);
        return new BuiltSql(innerSql + " LIMIT ?", List.copyOf(params));
    }

    public record BuiltSql(String sql, List<Object> params) {
    }
}
