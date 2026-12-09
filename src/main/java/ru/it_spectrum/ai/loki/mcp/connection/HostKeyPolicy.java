package ru.it_spectrum.ai.loki.mcp.connection;

/**
 * How a remote directory connection verifies the SSH host key.
 */
public enum HostKeyPolicy {
    /**
     * Require the key in known_hosts, a pinned SHA256 fingerprint, or both.
     */
    STRICT,
    /**
     * Accept an unknown key once and append it to known_hosts; a changed key is still rejected.
     */
    TOFU,
    /**
     * Accept any host key. Intended only for isolated test stands.
     */
    NONE
}
