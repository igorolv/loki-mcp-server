package ru.it_spectrum.ai.loki.mcp.connection;

import java.util.Locale;

/**
 * Supported SQL dialects for JDBC log connections.
 */
public enum JdbcDialect {
    ORACLE,
    POSTGRESQL;

    /**
     * Infers the dialect from a JDBC URL prefix, or returns {@code null} when explicit configuration is required.
     */
    public static JdbcDialect fromUrl(String url) {
        if (url == null) return null;
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:oracle:")) return ORACLE;
        if (lower.startsWith("jdbc:postgresql:")) return POSTGRESQL;
        return null;
    }

    public String displayName() {
        return name().toLowerCase(Locale.ROOT);
    }
}
