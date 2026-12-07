package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.net.URI;

/**
 * Loki HTTP backend configuration.
 */
public record LokiSource(URI url, ConnectionAuth auth, String tenant) implements ConnectionSource {
    public LokiSource {
        if (url == null || url.getHost() == null
                || !("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
                || url.getRawUserInfo() != null || url.getRawQuery() != null || url.getRawFragment() != null
                || url.getPort() > 65535 || url.getPort() == 0
                || auth == null
                || (tenant != null && (tenant.isBlank() || tenant.chars().anyMatch(Character::isISOControl)))) {
            throw Errors.configuration();
        }
    }

    @Override
    public String toString() {
        return "LokiSource[redacted]";
    }
}
