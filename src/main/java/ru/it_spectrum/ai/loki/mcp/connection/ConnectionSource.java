package ru.it_spectrum.ai.loki.mcp.connection;

/**
 * Backend-specific configuration for one isolated connection.
 */
public sealed interface ConnectionSource permits LokiSource, DirectorySource, JdbcSource {
}
