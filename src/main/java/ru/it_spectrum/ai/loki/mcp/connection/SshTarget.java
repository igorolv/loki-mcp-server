package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * One SSH destination used by remote directory connections. The password, policy details and local paths stay out of
 * tool output; diagnostics name only the connection.
 */
public record SshTarget(String host, int port, String user, String password, HostKeyPolicy hostKeyPolicy,
                        Path knownHosts, String hostKey) {
    public static final int DEFAULT_PORT = 22;
    public static final int MAX_PASSWORD_CHARS = 4096;
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._:-]{1,255}");
    private static final Pattern USER = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern SHA256_FINGERPRINT = Pattern.compile("SHA256:[A-Za-z0-9+/]{43}=?");

    public SshTarget {
        if (host == null || !HOST.matcher(host).matches()
                || port < 1 || port > 65_535
                || user == null || !USER.matcher(user).matches()
                || password == null || password.isEmpty() || password.length() > MAX_PASSWORD_CHARS
                || hostKeyPolicy == null) {
            throw Errors.configuration();
        }
        if (hostKeyPolicy == HostKeyPolicy.NONE) {
            knownHosts = null;
            hostKey = null;
        } else if (hostKeyPolicy == HostKeyPolicy.TOFU) {
            if (knownHosts == null || hostKey != null) throw Errors.configuration();
        } else if (knownHosts == null && hostKey == null) {
            throw Errors.configuration();
        }
        if (hostKey != null && !SHA256_FINGERPRINT.matcher(hostKey).matches()) {
            throw Errors.configuration();
        }
        if (knownHosts != null) knownHosts = knownHosts.toAbsolutePath().normalize();
    }

    @Override
    public String toString() {
        return "SshTarget[redacted]";
    }
}
