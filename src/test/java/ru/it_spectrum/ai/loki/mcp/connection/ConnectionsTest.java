package ru.it_spectrum.ai.loki.mcp.connection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.service.ConnectionsService;
import ru.it_spectrum.ai.loki.mcp.error.LokiOperationException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionsTest {
    @TempDir
    Path directory;

    private ConnectionsLoader.Config load(String json) throws Exception {
        Path file = directory.resolve("connections.json");
        Files.writeString(file, json);
        return ConnectionsLoader.loadConfig(file, name -> name.equals("TOKEN") ? "SECRET-token" : null);
    }

    @Test
    void loadsIsolatedConnectionsAndFormatsWithoutProbing() throws Exception {
        Files.writeString(directory.resolve("formats.json"), """
                {"formats":[{"id":"plain","pattern":"(?<level>INFO|ERROR) (?<message>.*)"}]}
                """);
        var config = load("""
                {"exportRoots":["exports"],"connections":{
                  "dev":{"description":"Development","hint":"Use {app=backend}.","url":"http://localhost:3100",
                         "timezone":"Europe/Moscow","serviceLabels":["app","job"],"formatFile":"formats.json",
                         "exportFormat":"{level} {message}",
                         "limits":{"maxExportLines":10,"maxExportBytes":20}},
                  "secured":{"url":"https://localhost:3101","auth":{"type":"BEARER","token":"${TOKEN}"}}}}
                """);
        assertEquals(2, config.connections().size());
        var dev = config.connections().getFirst();
        assertEquals(List.of("app", "job"), dev.serviceLabels());
        assertEquals("plain", dev.formats().getFirst().id());
        assertEquals("{level} {message}", dev.exportFormat());
        assertEquals(10, dev.limits().maxExportLines());
        assertEquals(20, dev.limits().maxExportBytes());
        assertEquals(86_400, dev.limits().maxCountIntervalSeconds());
        assertEquals(604_800, dev.limits().maxTimeCountIntervalSeconds());
        assertEquals(604_800, dev.limits().maxDiscoveryIntervalSeconds());
        assertEquals(86_400, dev.limits().maxSeriesIntervalSeconds());
        assertEquals(25_000, dev.limits().maxExportDurationMs());
        assertEquals(List.of(directory.resolve("exports").toAbsolutePath().normalize()), config.exportRoots());
        var secured = config.connections().get(1);
        assertEquals(ConnectionAuth.Type.BEARER, secured.auth().type());
        assertEquals("SECRET-token", secured.auth().token());
        String listing = new ConnectionsService(new ConnectionRegistry(config.connections())).list();
        assertEquals("""
                dev — Development. Use {app=backend}.
                  Limits: discoverLogs 7d (labels/values), 1d (match); queryLogs 1d, max 1000 lines; countLogs 1d (total/label/label+time), 7d (time-only); exportLogs 1d; request timeout 30s.
                secured.
                  Limits: discoverLogs 7d (labels/values), 1d (match); queryLogs 1d, max 1000 lines; countLogs 1d (total/label/label+time), 7d (time-only); exportLogs 1d; request timeout 30s.
                """.stripTrailing(), listing);
        assertFalse(listing.contains("SECRET"));
        assertFalse(listing.contains("localhost"));
    }

    @Test
    void bundledExampleConfigurationLoadsWithPlaceholderValues() {
        var config = ConnectionsLoader.loadConfig(Path.of("examples", "connections.json"), name -> switch (name) {
            case "LOKI_DEV_URL", "LOKI_TST_URL", "LOKI_URL" -> "http://localhost:3100";
            case "LOKI_TOKEN" -> "sample-token";
            case "LOKI_TENANT" -> "sample-tenant";
            case "SSKV_LOCAL_LOGS_DIR", "SSKV_DEV_LOGS_DIR" -> directory.toString();
            case "REMOTE_SSH_HOST" -> "remote.example";
            case "REMOTE_SSH_USER" -> "reader";
            case "REMOTE_SSH_PASSWORD" -> "sample-password";
            case "REMOTE_KNOWN_HOSTS" -> directory.resolve("known_hosts").toString();
            case "REMOTE_SERVERS_DIR" -> "/opt/app/servers";
            case "ORACLE_LOGS_JDBC_URL" -> "jdbc:oracle:thin:@//db.example:1521/orcl";
            case "ORACLE_LOGS_JDBC_USER", "PG_LOGS_JDBC_USER" -> "reader";
            case "ORACLE_LOGS_JDBC_PASSWORD", "PG_LOGS_JDBC_PASSWORD" -> "sample-password";
            case "PG_LOGS_JDBC_URL" -> "jdbc:postgresql://db.example:5432/logs";
            default -> null;
        });
        assertEquals(10, config.connections().size());
        var dev = config.connections().stream().filter(connection -> connection.name().equals("dev")).findFirst().orElseThrow();
        assertEquals(2, dev.formats().size());
        assertEquals(3, dev.jsonFormats().size());
        assertNotNull(dev.framePattern());
        var sskvLocal = config.connections().stream().filter(c -> c.name().equals("sskv-local")).findFirst().orElseThrow();
        var sskvDev = config.connections().stream().filter(c -> c.name().equals("sskv-dev")).findFirst().orElseThrow();
        assertInstanceOf(DirectorySource.class, sskvLocal.source());
        assertInstanceOf(DirectorySource.class, sskvDev.source());
        var dbDebug = config.connections().stream().filter(c -> c.name().equals("db-debug-log")).findFirst().orElseThrow();
        var dbWs = config.connections().stream().filter(c -> c.name().equals("db-ws-log")).findFirst().orElseThrow();
        assertInstanceOf(JdbcSource.class, dbDebug.source());
        assertInstanceOf(JdbcSource.class, dbWs.source());
        assertEquals(JdbcDialect.ORACLE, ((JdbcSource) dbDebug.source()).target().dialect());
        assertEquals(JdbcDialect.POSTGRESQL, ((JdbcSource) dbWs.source()).target().dialect());
        assertEquals(4, sskvLocal.formats().size());
        assertEquals(4, sskvDev.formats().size());
        var remote = config.connections().stream().filter(c -> c.name().equals("remote-rtk")).findFirst().orElseThrow();
        var remoteSource = assertInstanceOf(DirectorySource.class, remote.source());
        var location = assertInstanceOf(SshDirectory.class, remoteSource.location());
        assertEquals("/opt/app/servers/RTK-Dev/logs", location.path());
        assertEquals("remote.example", location.target().host());
        assertEquals(HostKeyPolicy.TOFU, location.target().hostKeyPolicy());
    }

    @Test
    void loadsSshTargetsAndRemoteDirectoryWithoutLeakingThem() throws Exception {
        String fingerprint = "SHA256:" + "A".repeat(43);
        var config = load("""
                {"sshTargets":{"remote":{"host":"remote.example","port":2222,"user":"oracle",
                   "password":"${TOKEN}","hostKeyPolicy":"strict","knownHosts":"known_hosts","hostKey":"%s"}},
                 "connections":{"rtk-dev":{"type":"directory","ssh":"remote",
                   "description":"Remote RTK","directory":"/opt/logs","timezone":"Europe/Moscow",
                   "files":[{"glob":"*.out*","records":[{"startPattern":"^(?<ts>\\\\d{4})",
                   "timestampType":"pattern","timestampGroup":"ts","timestampPattern":"yyyy"}]}]}}}
                """.formatted(fingerprint));
        var connection = config.connections().getFirst();
        var source = assertInstanceOf(DirectorySource.class, connection.source());
        var remote = assertInstanceOf(SshDirectory.class, source.location());
        assertEquals("/opt/logs", remote.path());
        assertEquals("remote.example", remote.target().host());
        assertEquals(2222, remote.target().port());
        assertEquals("oracle", remote.target().user());
        assertEquals("SECRET-token", remote.target().password());
        assertEquals(directory.resolve("known_hosts").toAbsolutePath().normalize(), remote.target().knownHosts());
        assertEquals(fingerprint, remote.target().hostKey());
        assertEquals(HostKeyPolicy.STRICT, remote.target().hostKeyPolicy());
        String listing = new ConnectionsService(new ConnectionRegistry(config.connections())).list();
        assertFalse(listing.contains("remote.example"));
        assertFalse(listing.contains("/opt/logs"));
        assertFalse(listing.contains("SECRET"));
    }

    @Test
    void defaultsToTofuAndAllowsNoHostKeyVerification() throws Exception {
        var config = load("""
                {"sshTargets":{
                   "tofu":{"host":"tofu.example","user":"oracle","password":"${TOKEN}"},
                   "none":{"host":"none.example","user":"oracle","password":"${TOKEN}","hostKeyPolicy":"none"}},
                 "connections":{
                   "tofu":{"type":"directory","ssh":"tofu","directory":"/logs",
                     "files":[{"glob":"*","records":[{"startPattern":"(?<ts>x)","timestampType":"epochMillis",
                       "timestampGroup":"ts"}]}]},
                   "none":{"type":"directory","ssh":"none","directory":"/logs",
                     "files":[{"glob":"*","records":[{"startPattern":"(?<ts>x)","timestampType":"epochMillis",
                       "timestampGroup":"ts"}]}]}}}
                """);
        var tofu = (SshDirectory) ((DirectorySource) config.connections().getFirst().source()).location();
        assertEquals(HostKeyPolicy.TOFU, tofu.target().hostKeyPolicy());
        assertEquals(directory.resolve("known_hosts").toAbsolutePath().normalize(), tofu.target().knownHosts());
        assertNull(tofu.target().hostKey());

        var none = (SshDirectory) ((DirectorySource) config.connections().get(1).source()).location();
        assertEquals(HostKeyPolicy.NONE, none.target().hostKeyPolicy());
        assertNull(none.target().knownHosts());
        assertNull(none.target().hostKey());
    }

    @Test
    void rejectsInvalidSshTargetsAndMixedSourceFields() {
        for (String json : List.of(
                "{\"connections\":{\"a\":{\"type\":\"directory\",\"ssh\":\"missing\",\"directory\":\"/x\",\"files\":[]}}}",
                "{\"sshTargets\":{\"a\":{\"host\":\"h\",\"user\":\"u\",\"password\":\"p\","
                        + "\"hostKeyPolicy\":\"strict\"}},"
                        + "\"connections\":{\"a\":{\"type\":\"directory\",\"ssh\":\"a\",\"directory\":\"/x\","
                        + "\"files\":[{\"glob\":\"*\",\"records\":[{\"startPattern\":\"(?<ts>x)\","
                        + "\"timestampType\":\"epochMillis\",\"timestampGroup\":\"ts\"}]}]}}}",
                "{\"sshTargets\":{\"a\":{\"host\":\"h\",\"user\":\"u\",\"password\":\"p\","
                        + "\"hostKeyPolicy\":\"strict\",\"hostKey\":\"bad\"}},"
                        + "\"connections\":{\"a\":{\"type\":\"directory\",\"ssh\":\"a\",\"directory\":\"/x\","
                        + "\"files\":[{\"glob\":\"*\",\"records\":[{\"startPattern\":\"(?<ts>x)\","
                        + "\"timestampType\":\"epochMillis\",\"timestampGroup\":\"ts\"}]}]}}}",
                "{\"sshTargets\":{\"a\":{\"host\":\"h\",\"user\":\"u\",\"password\":\"p\","
                        + "\"hostKeyPolicy\":\"strict\",\"hostKey\":\"SHA256:"
                        + "A".repeat(43) + "\"}},"
                        + "\"connections\":{\"a\":{\"type\":\"directory\",\"ssh\":\"a\",\"directory\":\"relative\","
                        + "\"files\":[{\"glob\":\"*\",\"records\":[{\"startPattern\":\"(?<ts>x)\","
                        + "\"timestampType\":\"epochMillis\",\"timestampGroup\":\"ts\"}]}]}}}",
                "{\"sshTargets\":{\"a\":{\"host\":\"h\",\"user\":\"u\",\"password\":\"p\","
                        + "\"hostKeyPolicy\":\"strict\",\"hostKey\":\"SHA256:"
                        + "A".repeat(43) + "\"}},"
                        + "\"connections\":{\"a\":{\"url\":\"http://localhost\",\"ssh\":\"a\"}}}",
                "{\"sshTargets\":{\"a\":{\"host\":\"h\",\"user\":\"u\",\"password\":\"p\","
                        + "\"hostKeyPolicy\":\"bogus\"}},"
                        + "\"connections\":{\"a\":{\"type\":\"directory\",\"ssh\":\"a\",\"directory\":\"/x\","
                        + "\"files\":[{\"glob\":\"*\",\"records\":[{\"startPattern\":\"(?<ts>x)\","
                        + "\"timestampType\":\"epochMillis\",\"timestampGroup\":\"ts\"}]}]}}}")) {
            var error = assertThrows(LokiOperationException.class, () -> load(json));
            assertEquals(ErrorCode.CONFIGURATION_ERROR, error.error().code());
            assertFalse(error.toString().contains("SECRET"));
        }
    }

    @Test
    void loadsSeparateSurveyLimits() throws Exception {
        var config = load("""
                {"connections":{"a":{"url":"http://localhost","limits":{
                  "maxIntervalSeconds":60,"maxCountIntervalSeconds":172800,
                  "maxTimeCountIntervalSeconds":345600,"maxDiscoveryIntervalSeconds":259200,
                  "maxSeriesIntervalSeconds":43200,
                  "maxEntries":37,"requestTimeoutMs":1250,"maxExportDurationMs":12000}}}}
                """);
        var limits = config.connections().getFirst().limits();
        assertEquals(60, limits.maxIntervalSeconds());
        assertEquals(172800, limits.maxCountIntervalSeconds());
        assertEquals(345600, limits.maxTimeCountIntervalSeconds());
        assertEquals(259200, limits.maxDiscoveryIntervalSeconds());
        assertEquals(43200, limits.maxSeriesIntervalSeconds());
        assertEquals(12000, limits.maxExportDurationMs());
        assertEquals("""
                a.
                  Limits: discoverLogs 3d (labels/values), 12h (match); queryLogs 1m, max 37 lines; countLogs 2d (total/label/label+time), 4d (time-only); exportLogs 1m; request timeout 1250ms.
                """.stripTrailing(), new ConnectionsService(new ConnectionRegistry(config.connections())).list());
    }

    @Test
    void requiresExplicitExactConnectionName() throws Exception {
        var registry = new ConnectionRegistry(load("{\"connections\":{\"only\":{\"url\":\"http://localhost\"}}}").connections());
        assertEquals(ErrorCode.CONNECTION_REQUIRED, assertThrows(LokiOperationException.class,
                () -> registry.require(null)).error().code());
        assertEquals(ErrorCode.INVALID_CONNECTION, assertThrows(LokiOperationException.class,
                () -> registry.require(" only")).error().code());
        assertEquals(ErrorCode.UNKNOWN_CONNECTION, assertThrows(LokiOperationException.class,
                () -> registry.require("ONLY")).error().code());
        assertNotNull(registry.require("only"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "null", "{}", "{\"connections\":{}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"unknown\":\"SECRET\"}}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"scope\":\"SECRET\"}}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"rulesFile\":\"SECRET\"}}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"limits\":{\"maxEntries\":0}}}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"limits\":{\"maxCountIntervalSeconds\":0}}}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"limits\":{\"maxTimeCountIntervalSeconds\":0}}}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"limits\":{\"maxSeriesIntervalSeconds\":0}}}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"limits\":{\"maxExportDurationMs\":0}}}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"limits\":{\"maxEntries\":1.5}}}}",
            "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"auth\":{\"type\":\"BEARER\",\"token\":\"${MISSING}\"}}}}",
            "{\"exportRoots\":[],\"connections\":{\"a\":{\"url\":\"http://localhost\"}}}",
            "SECRET malformed json"
    })
    void rejectsInvalidConfigurationWithoutLeakingSource(String json) {
        var error = assertThrows(LokiOperationException.class, () -> load(json));
        assertEquals(ErrorCode.CONFIGURATION_ERROR, error.error().code());
        assertFalse(error.toString().contains("SECRET"));
    }

    @Test
    void rejectsBadFormatFilesAndUnsafeUrls() throws Exception {
        Files.writeString(directory.resolve("bad.json"), "{\"formats\":[{\"id\":\"bad\",\"pattern\":\"(\"}]}");
        assertThrows(LokiOperationException.class, () -> load(
                "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"formatFile\":\"bad.json\"}}}"));
        Files.writeString(directory.resolve("bad.json"), "{\"layouts\":[{\"id\":\"short\",\"template\":\"{message}\"}]}");
        assertThrows(LokiOperationException.class, () -> load(
                "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"formatFile\":\"bad.json\"}}}"));
        assertThrows(LokiOperationException.class, () -> load(
                "{\"connections\":{\"a\":{\"url\":\"http://user:SECRET@localhost\"}}}"));
        assertThrows(LokiOperationException.class, () -> load(
                "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"formatFile\":\"SECRET-missing.json\"}}}"));
    }

    @Test
    void loadsJsonProfilesAndRejectsAmbiguousOrInvalidDefinitions() throws Exception {
        String connection = "{\"connections\":{\"a\":{\"url\":\"http://localhost\",\"formatFile\":\"formats.json\"}}}";
        Files.writeString(directory.resolve("formats.json"), """
                {"jsonFormats":[{"id":"custom","requiredFields":["format"],
                  "fieldEquals":{"format":"x"},"fields":{"message":["payload.text"]}}]}
                """);
        var format = load(connection).connections().getFirst().jsonFormats().getFirst();
        assertEquals("custom", format.id());
        assertTrue(format.matches(Map.of("format", "x")));
        assertFalse(format.matches(Map.of("format", "y")));

        for (String invalid : List.of(
                "{\"jsonFormats\":[{\"id\":\"no-match\",\"fields\":{\"message\":[\"message\"]}}]}",
                "{\"jsonFormats\":[{\"id\":\"bad-role\",\"requiredFields\":[\"format\"],\"fields\":{\"cause\":[\"x\"]}}]}",
                "{\"jsonFormats\":[{\"id\":\"same\",\"requiredFields\":[\"x\"]},{\"id\":\"same\",\"requiredFields\":[\"y\"]}]}",
                "{\"jsonFormats\":[{\"id\":\"bad-type\",\"requiredFields\":\"format\"}]}")) {
            Files.writeString(directory.resolve("formats.json"), invalid);
            var error = assertThrows(LokiOperationException.class, () -> load(connection));
            assertEquals(ErrorCode.CONFIGURATION_ERROR, error.error().code());
        }
    }
}
