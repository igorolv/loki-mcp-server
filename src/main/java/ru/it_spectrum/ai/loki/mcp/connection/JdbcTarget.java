package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.util.Locale;

/**
 * One JDBC target referenced by database log connections. The URL and credentials stay out of diagnostics and output.
 */
public record JdbcTarget(String url, String user, String password, JdbcDialect dialect) {
    public static final int MAX_URL_CHARS = 2048;
    public static final int MAX_USER_CHARS = 256;
    public static final int MAX_PASSWORD_CHARS = 4096;

    public JdbcTarget {
        if (url == null || url.isBlank() || url.length() > MAX_URL_CHARS
                || !url.toLowerCase(Locale.ROOT).startsWith("jdbc:")
                || containsControl(url)
                || user == null || user.isBlank() || user.length() > MAX_USER_CHARS || containsControl(user)
                || password == null || password.length() > MAX_PASSWORD_CHARS
                || dialect == null) {
            throw Errors.configuration();
        }
    }

    private static boolean containsControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < 0x20) return true;
        }
        return false;
    }

    @Override
    public String toString() {
        return "JdbcTarget[redacted]";
    }
}
