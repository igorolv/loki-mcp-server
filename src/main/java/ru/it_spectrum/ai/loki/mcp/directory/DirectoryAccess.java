package ru.it_spectrum.ai.loki.mcp.directory;

import ru.it_spectrum.ai.loki.mcp.connection.ConnectionDefinition;
import ru.it_spectrum.ai.loki.mcp.connection.DirectorySource;
import ru.it_spectrum.ai.loki.mcp.connection.LocalDirectory;
import ru.it_spectrum.ai.loki.mcp.connection.SshDirectory;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.List;

/**
 * The file operations {@link DirectoryLogReader} needs, implemented for a local directory or read-only SFTP.
 */
interface DirectoryAccess extends AutoCloseable {
    boolean isDirectory();

    List<Entry> list() throws IOException;

    FileChannel openRead(String fileName) throws IOException;

    @Override
    void close();

    record Entry(String name, long lastModifiedMillis, long sizeBytes) {
    }

    static DirectoryAccess open(ConnectionDefinition definition, int timeoutMs) {
        if (!(definition.source() instanceof DirectorySource source)) throw Errors.configuration();
        if (source.location() instanceof LocalDirectory local) return new LocalDirectoryAccess(local.path());
        if (source.location() instanceof SshDirectory remote) {
            try {
                return SshDirectoryAccess.open(definition.name(), remote, definition.limits().connectTimeoutMs(),
                        timeoutMs);
            } catch (IOException failure) {
                throw Errors.failure(ErrorCode.UPSTREAM_UNAVAILABLE, "SSH connection \"" + definition.name()
                        + "\" is unavailable; check the SSH target, host key, credentials and known_hosts permissions.");
            }
        }
        throw Errors.configuration();
    }
}
