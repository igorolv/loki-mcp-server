package ru.it_spectrum.ai.loki.mcp.directory;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.loki.mcp.client.LokiHttpClient.Direction;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionDefinition;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionLimits;
import ru.it_spectrum.ai.loki.mcp.connection.DirectoryFileRule;
import ru.it_spectrum.ai.loki.mcp.connection.DirectorySource;
import ru.it_spectrum.ai.loki.mcp.connection.HostKeyPolicy;
import ru.it_spectrum.ai.loki.mcp.connection.RecordRule;
import ru.it_spectrum.ai.loki.mcp.connection.SshDirectory;
import ru.it_spectrum.ai.loki.mcp.connection.SshTarget;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.error.LokiOperationException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SshDirectoryLogReaderTest {
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final RecordRule WEBLOGIC_RULE = new RecordRule(
            Pattern.compile("^####<[^>]+>.*<(?<epochMs>\\d{13})>\\s+<"),
            RecordRule.TimestampType.EPOCH_MILLIS, "epochMs", null);

    @TempDir
    Path root;

    private SshServer server;
    private String fingerprint;
    private java.security.PublicKey serverKey;

    @BeforeEach
    void startServer() throws Exception {
        Files.createDirectories(root.resolve("data"));
        server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        var keys = new SimpleGeneratorHostKeyProvider(root.resolve("hostkey.ser"));
        server.setKeyPairProvider(keys);
        server.setPasswordAuthenticator((user, password, session) ->
                "oracle".equals(user) && "oracle".equals(password));
        server.setFileSystemFactory(new VirtualFileSystemFactory(root.resolve("data")));
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        server.start();
        var keyPair = keys.loadKeys(null).iterator().next();
        serverKey = keyPair.getPublic();
        fingerprint = KeyUtils.getFingerPrint(serverKey);
    }

    @AfterEach
    void stopServer() throws Exception {
        if (server != null) server.stop(true);
    }

    @Test
    void readsRemoteWebLogicFileOverSftp() throws Exception {
        Files.writeString(root.resolve("data").resolve("DefaultServer.log"), """
                ####<04.12.2026 16:23:08 GMT+03:00> <Info> <Deployer> <HOST> <DefaultServer> <T9> <> <> <ecid> <1796390588438> <BEA-149059> <Модуль запущен>
                """, StandardCharsets.UTF_8);

        var definition = connection(fingerprint, "oracle");
        var page = new DirectoryLogReader().readPage(definition, "{file=\"DefaultServer.log\"} |= \"Модуль\"",
                Instant.ofEpochMilli(1796390000000L), Instant.ofEpochMilli(1796390800000L),
                10, Direction.BACKWARD, 10_000);

        assertFalse(page.scanLimited());
        assertEquals(1, page.events().size());
        assertTrue(page.events().getFirst().line().contains("Модуль запущен"));
    }

    @Test
    void checksKnownHostsAndFingerprintWhenBothAreConfigured() throws Exception {
        Files.writeString(root.resolve("data").resolve("DefaultServer.log"), """
                ####<04.12.2026 16:23:08 GMT+03:00> <Info> <Deployer> <HOST> <DefaultServer> <T9> <> <> <ecid> <1796390588438> <BEA-149059> <Модуль запущен>
                """, StandardCharsets.UTF_8);
        Path knownHosts = root.resolve("known_hosts");
        Files.writeString(knownHosts, "[127.0.0.1]:" + server.getPort() + " " + PublicKeyEntry.toString(serverKey)
                + "\n", StandardCharsets.UTF_8);

        var target = new SshTarget("127.0.0.1", server.getPort(), "oracle", "oracle", HostKeyPolicy.STRICT,
                knownHosts, fingerprint);
        var rules = List.of(new DirectoryFileRule("DefaultServer.log*", StandardCharsets.UTF_8,
                List.of(WEBLOGIC_RULE)));
        var definition = new ConnectionDefinition("remote", "Remote WebLogic", "Hint",
                new DirectorySource(new SshDirectory(target, "/"), rules), MOSCOW, ConnectionLimits.DEFAULTS,
                List.of("file"), List.of(), List.of(), null, null);

        var page = new DirectoryLogReader().readPage(definition, "{file=\"DefaultServer.log\"}",
                Instant.ofEpochMilli(1796390000000L), Instant.ofEpochMilli(1796390800000L),
                10, Direction.BACKWARD, 10_000);
        assertEquals(1, page.events().size());
    }

    @Test
    void tofuAcceptsAndStoresTheFirstHostKey() throws Exception {
        Files.writeString(root.resolve("data").resolve("DefaultServer.log"), """
                ####<04.12.2026 16:23:08 GMT+03:00> <Info> <Deployer> <HOST> <DefaultServer> <T9> <> <> <ecid> <1796390588438> <BEA-149059> <Модуль запущен>
                """, StandardCharsets.UTF_8);
        Path knownHosts = root.resolve("tofu_known_hosts");
        var target = new SshTarget("127.0.0.1", server.getPort(), "oracle", "oracle", HostKeyPolicy.TOFU,
                knownHosts, null);
        var definition = definition(target);

        var page = new DirectoryLogReader().readPage(definition, "{file=\"DefaultServer.log\"}",
                Instant.ofEpochMilli(1796390000000L), Instant.ofEpochMilli(1796390800000L),
                10, Direction.BACKWARD, 10_000);
        assertEquals(1, page.events().size());
        assertTrue(Files.exists(knownHosts));
        assertTrue(Files.readString(knownHosts).contains("127.0.0.1"));

        // The second connection must verify against the stored key.
        assertEquals(List.of("file"), new DirectoryLogReader().discoverLabels(definition));
    }

    @Test
    void noneAcceptsAnyHostKey() throws Exception {
        Files.writeString(root.resolve("data").resolve("DefaultServer.log"), """
                ####<04.12.2026 16:23:08 GMT+03:00> <Info> <Deployer> <HOST> <DefaultServer> <T9> <> <> <ecid> <1796390588438> <BEA-149059> <Модуль запущен>
                """, StandardCharsets.UTF_8);
        var target = new SshTarget("127.0.0.1", server.getPort(), "oracle", "oracle", HostKeyPolicy.NONE,
                null, null);
        var page = new DirectoryLogReader().readPage(definition(target), "{file=\"DefaultServer.log\"}",
                Instant.ofEpochMilli(1796390000000L), Instant.ofEpochMilli(1796390800000L),
                10, Direction.BACKWARD, 10_000);
        assertEquals(1, page.events().size());
    }

    @Test
    void reportsSshFailuresWithoutHostOrPath() {
        var definition = connection("SHA256:" + "B".repeat(43), "oracle");
        var error = assertThrows(LokiOperationException.class, () -> new DirectoryLogReader().readPage(
                definition, "{file=\"DefaultServer.log\"}", Instant.EPOCH, Instant.now(), 10, Direction.BACKWARD,
                10_000));
        assertEquals(ErrorCode.UPSTREAM_UNAVAILABLE, error.error().code());
        assertTrue(error.error().text().contains("SSH connection"));
        assertFalse(error.error().text().contains("127.0.0.1"));
        assertFalse(error.error().text().contains("/"));
    }

    @Test
    void reportsBadPasswordWithoutLeakingIt() {
        var definition = connection(fingerprint, "wrong");
        var error = assertThrows(LokiOperationException.class, () -> new DirectoryLogReader().discoverLabels(definition));
        assertEquals(ErrorCode.UPSTREAM_UNAVAILABLE, error.error().code());
        assertFalse(error.error().text().contains("wrong"));
    }

    private ConnectionDefinition connection(String hostKey, String password) {
        return definition(new SshTarget("127.0.0.1", server.getPort(), "oracle", password, HostKeyPolicy.STRICT,
                null, hostKey));
    }

    private ConnectionDefinition definition(SshTarget target) {
        var rules = List.of(new DirectoryFileRule("DefaultServer.log*", StandardCharsets.UTF_8,
                List.of(WEBLOGIC_RULE)));
        return new ConnectionDefinition("remote", "Remote WebLogic", "Hint",
                new DirectorySource(new SshDirectory(target, "/"), rules), MOSCOW, ConnectionLimits.DEFAULTS,
                List.of("file"), List.of(), List.of(), null, null);
    }
}
