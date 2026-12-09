package ru.it_spectrum.ai.loki.mcp.directory;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.auth.password.UserAuthPasswordFactory;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier;
import org.apache.sshd.client.keyverifier.RejectAllServerKeyVerifier;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedFactory;
import org.apache.sshd.common.PropertyResolverUtils;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.signature.BuiltinSignatures;
import org.apache.sshd.common.signature.Signature;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.it_spectrum.ai.loki.mcp.connection.HostKeyPolicy;
import ru.it_spectrum.ai.loki.mcp.connection.SshDirectory;
import ru.it_spectrum.ai.loki.mcp.connection.SshTarget;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * Read-only SFTP access. No remote command, upload, rename or delete operation is used.
 */
final class SshDirectoryAccess implements DirectoryAccess {
    private static final Logger log = LoggerFactory.getLogger(SshDirectoryAccess.class);
    private final SshClient client;
    private final ClientSession session;
    private final SftpClient sftp;
    private final String directory;

    private SshDirectoryAccess(SshClient client, ClientSession session, SftpClient sftp, String directory) {
        this.client = client;
        this.session = session;
        this.sftp = sftp;
        this.directory = directory;
    }

    static SshDirectoryAccess open(String connection, SshDirectory remote, int connectTimeoutMs, int readTimeoutMs)
            throws IOException {
        SshTarget target = remote.target();
        if (target.hostKeyPolicy() == HostKeyPolicy.TOFU) {
            try {
                ensureWritableKnownHosts(target.knownHosts());
            } catch (IOException failure) {
                log.warn("SSH known_hosts is not writable for connection {}", connection);
                throw failure;
            }
        }
        SshClient client = SshClient.setUpDefaultClient();
        ClientSession session = null;
        SftpClient sftp = null;
        try {
            // Legacy WebLogic hosts may offer only ssh-rsa. Modern servers still negotiate a stronger algorithm first.
            List<NamedFactory<Signature>> signatures = new ArrayList<>(client.getSignatureFactories());
            if (!signatures.contains(BuiltinSignatures.rsa)) signatures.add(BuiltinSignatures.rsa);
            client.setSignatureFactories(signatures);
            // The connections file is authoritative; do not let ~/.ssh/config silently change host, user or proxy.
            client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
            client.setUserAuthFactories(List.of(UserAuthPasswordFactory.INSTANCE));
            client.setServerKeyVerifier(verifier(target));
            PropertyResolverUtils.updateProperty(client, CoreModuleProperties.IO_CONNECT_TIMEOUT.getName(),
                    (long) connectTimeoutMs);
            PropertyResolverUtils.updateProperty(client, CoreModuleProperties.NIO2_READ_TIMEOUT.getName(),
                    (long) readTimeoutMs);
            client.start();
            session = client.connect(target.user(), target.host(), target.port())
                    .verify(connectTimeoutMs).getSession();
            session.addPasswordIdentity(target.password());
            session.auth().verify(connectTimeoutMs);
            sftp = SftpClientFactory.instance().createSftpClient(session);
            return new SshDirectoryAccess(client, session, sftp, remote.path());
        } catch (IOException | RuntimeException failure) {
            log.warn("SSH access failed for connection {} ({})", connection, failure.getClass().getSimpleName());
            closeQuietly(sftp, session, client);
            throw failure instanceof IOException io ? io : new IOException("SSH access failed");
        }
    }

    private static ServerKeyVerifier verifier(SshTarget target) {
        if (target.hostKeyPolicy() == HostKeyPolicy.NONE) return AcceptAllServerKeyVerifier.INSTANCE;
        if (target.hostKeyPolicy() == HostKeyPolicy.TOFU) {
            return new KnownHostsServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE, target.knownHosts());
        }
        ServerKeyVerifier knownHosts = target.knownHosts() == null ? null
                : new KnownHostsServerKeyVerifier(RejectAllServerKeyVerifier.INSTANCE, target.knownHosts());
        ServerKeyVerifier fingerprint = target.hostKey() == null ? null
                : (session, address, key) -> KeyUtils.checkFingerPrint(target.hostKey(), key).getKey();
        if (knownHosts == null) return fingerprint;
        if (fingerprint == null) return knownHosts;
        return (session, address, key) -> knownHosts.verifyServerKey(session, address, key)
                && fingerprint.verifyServerKey(session, address, key);
    }

    /**
     * TOFU is only a trust mechanism if the accepted key can be stored; otherwise every connection would accept anew.
     */
    private static void ensureWritableKnownHosts(Path path) throws IOException {
        if (Files.exists(path)) {
            if (!Files.isRegularFile(path) || !Files.isWritable(path)) {
                throw new IOException("SSH known_hosts file is not writable");
            }
            return;
        }
        Path parent = path.getParent();
        if (parent == null || !Files.isDirectory(parent) || !Files.isWritable(parent)) {
            throw new IOException("SSH known_hosts directory is not writable");
        }
    }

    @Override
    public boolean isDirectory() {
        try {
            return sftp.stat(directory).isDirectory();
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    @Override
    public List<Entry> list() throws IOException {
        try {
            var entries = new ArrayList<Entry>();
            for (SftpClient.DirEntry entry : sftp.readDir(directory)) {
                String name = entry.getFilename();
                if (".".equals(name) || "..".equals(name)) continue;
                SftpClient.Attributes attributes = entry.getAttributes();
                if (attributes == null) attributes = sftp.lstat(join(name));
                if (!attributes.isRegularFile()) continue;
                long modified = attributes.getModifyTime() == null ? 0L : attributes.getModifyTime().toMillis();
                long size = attributes.getFlags().contains(SftpClient.Attribute.Size) ? attributes.getSize() : -1L;
                entries.add(new Entry(name, modified, size));
            }
            return entries;
        } catch (RuntimeException failure) {
            throw new IOException("SSH listing failed");
        }
    }

    @Override
    public FileChannel openRead(String fileName) throws IOException {
        try {
            return sftp.openRemoteFileChannel(join(fileName), EnumSet.of(SftpClient.OpenMode.Read));
        } catch (SftpException failure) {
            if (failure.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) {
                throw new NoSuchFileException(fileName);
            }
            throw failure;
        } catch (RuntimeException failure) {
            throw new IOException("SSH read failed");
        }
    }

    private String join(String fileName) {
        return directory.endsWith("/") ? directory + fileName : directory + "/" + fileName;
    }

    @Override
    public void close() {
        closeQuietly(sftp, session, client);
    }

    private static void closeQuietly(SftpClient sftp, ClientSession session, SshClient client) {
        if (sftp != null) {
            try {
                sftp.close();
            } catch (IOException | RuntimeException ignored) {
                // The tool call is finishing; a close failure is not worth replacing its result.
            }
        }
        if (session != null) {
            try {
                session.close();
            } catch (IOException | RuntimeException ignored) {
                // Same as above.
            }
        }
        if (client != null) {
            try {
                client.stop();
            } catch (RuntimeException ignored) {
                // Same as above.
            }
        }
    }
}
