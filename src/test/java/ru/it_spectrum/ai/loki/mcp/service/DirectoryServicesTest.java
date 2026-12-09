package ru.it_spectrum.ai.loki.mcp.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.loki.mcp.client.LokiHttpClient;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionRegistry;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionsLoader;
import ru.it_spectrum.ai.loki.mcp.connection.ExportRoots;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.error.LokiOperationException;
import ru.it_spectrum.ai.loki.mcp.model.LogEvent;
import ru.it_spectrum.ai.loki.mcp.parser.EventNormalizer;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DirectoryServicesTest {
    private static final Charset CP1251 = Charset.forName("windows-1251");

    @Test
    void loadsDirectoryConfigAndRunsListQueryExportAndRejectsUnsupportedTools(@TempDir Path temp) throws Exception {
        Path logDir = temp.resolve("weblogic-logs");
        Files.createDirectories(logDir);
        String logContent = """
                ####<04.12.2026 16:23:18 GMT+03:00> <Error> <HTTP> <HOST> <DefaultServer> <T9> <<WLS Kernel>> <> <ecid> <1796390598743> <BEA-101165> <Could not load filter.
                java.lang.IllegalStateException: Ошибка контекста
                \tat javax.faces.FactoryFinder.getFactory(FactoryFinder.java:725)
                \tat weblogic.servlet.internal.FilterManager.loadFilter(FilterManager.java:96)
                >
                """;
        Files.writeString(logDir.resolve("DefaultServer.log"), logContent, CP1251);

        Path configFile = temp.resolve("connections.json");
        Files.writeString(configFile, """
                {
                  "connections": {
                    "sskv-local": {
                      "type": "directory",
                      "description": "Local WebLogic",
                      "hint": "Use {file=\\"DefaultServer.log\\"}",
                      "timezone": "Europe/Moscow",
                      "directory": "${LOG_DIR}",
                      "serviceLabels": ["file"],
                      "files": [
                        {
                          "glob": "DefaultServer.log*",
                          "charset": "windows-1251",
                          "records": [
                            {
                              "startPattern": "^####<[^>]+>.*<(?<epochMs>\\\\d{13})>\\\\s+<",
                              "timestampType": "epochMillis",
                              "timestampGroup": "epochMs"
                            }
                          ]
                        }
                      ]
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        var config = ConnectionsLoader.loadConfig(configFile, Map.of("LOG_DIR", logDir.toString())::get);
        var registry = new ConnectionRegistry(config.connections());
        try (var client = new LokiHttpClient(registry)) {
            Clock fixed = Clock.fixed(Instant.ofEpochMilli(1796390700000L), ZoneOffset.UTC);

            // listConnections exposes name/hint/limits, never the local directory path
            String listed = new ConnectionsService(registry).list();
            assertTrue(listed.contains("sskv-local"));
            assertTrue(listed.contains("Use {file=\"DefaultServer.log\"}"));
            assertFalse(listed.contains(logDir.toString()));
            assertFalse(listed.contains("weblogic-logs"));

            // queryLogs returns compact event with stack trace
            var queryService = new QueryService(registry, client, fixed);
            String page = queryService.logs("sskv-local", "{file=\"DefaultServer.log\"} |= \"IllegalStateException\"",
                    "now-10m", "now", 20, false, "newest");
            assertTrue(page.contains("all 1 lines:"));
            assertTrue(page.contains("16:23:18.743"));
            assertTrue(page.contains("DefaultServer.log"));
            assertTrue(page.contains("Ошибка контекста"));
            assertTrue(page.contains("javax.faces.FactoryFinder.getFactory"));

            // exportLogs writes the full event to a local file
            Path exportDir = temp.resolve("exports");
            Files.createDirectories(exportDir);
            var exportService = new ExportService(registry, client, new ExportRoots(exportDir, List.of(exportDir)), fixed);
            String report = exportService.export("sskv-local", "{file=\"DefaultServer.log\"} |= \"IllegalStateException\"",
                    "now-10m", "now", "raw", null);
            assertTrue(report.contains("1 line,"));
            assertTrue(report.contains("All matching lines are written."));
            Path exportedFile = Files.list(exportDir).findFirst().orElseThrow();
            String exportedText = Files.readString(exportedFile, StandardCharsets.UTF_8);
            assertTrue(exportedText.contains("Ошибка контекста"));
            assertTrue(exportedText.contains("FilterManager.loadFilter"));

            // discoverLogs lists labels, file values, and series matching a selector
            var discoveryService = new DiscoveryService(registry, client, fixed);
            String labelsText = discoveryService.discover("sskv-local", "now-10m", "now", null, null);
            assertTrue(labelsText.contains("Labels — sskv-local"));
            assertTrue(labelsText.contains("file"));

            String filesText = discoveryService.discover("sskv-local", "now-10m", "now", "file", null);
            assertTrue(filesText.contains("Values of file — sskv-local"));
            assertTrue(filesText.contains("1 configured file."));
            assertTrue(filesText.contains("DefaultServer.log"));
            assertTrue(filesText.contains("The list is set by the connection files globs"));
            assertTrue(filesText.contains("Files by last modification"));
            assertFalse(filesText.contains("–"));

            String seriesText = discoveryService.discover("sskv-local", "now-10m", "now", null, "{file=~\"DefaultServer.*\"}");
            assertTrue(seriesText.contains("1 label sets found in directory."));
            assertTrue(seriesText.contains("{file=\"DefaultServer.log\"}"));
            assertTrue(seriesText.contains("start and end do not filter it"));

            String weekSeries = discoveryService.discover("sskv-local", "now-7d", "now", null,
                    "{file=~\"DefaultServer.*\"}");
            assertTrue(weekSeries.contains("1 label sets found in directory."));

            // countLogs supports total, label, time, and label+time grouping
            var countService = new CountService(registry, client, fixed);
            String totalCount = countService.count("sskv-local", "{file=\"DefaultServer.log\"} |= \"IllegalStateException\"",
                    "now-10m", "now", null);
            assertTrue(totalCount.startsWith("1 lines match "));

            String byFile = countService.count("sskv-local", "{file=~\"DefaultServer.*\"}",
                    "now-10m", "now", "file");
            assertTrue(byFile.contains("By file:"));
            assertTrue(byFile.contains("DefaultServer.log  1"));

            String byTime = countService.count("sskv-local", "{file=\"DefaultServer.log\"}",
                    "now-10m", "now", "time", "5m");
            assertTrue(byTime.startsWith("1 lines match "));
            assertTrue(byTime.contains("By time (300s buckets"));

            String byFileAndTime = countService.count("sskv-local", "{file=\"DefaultServer.log\"}",
                    "now-10m", "now", "file,time", "5m");
            assertTrue(byFileAndTime.contains("By file and time"));
            assertTrue(byFileAndTime.contains("DefaultServer.log"));

            var badLabel = assertThrows(LokiOperationException.class,
                    () -> discoveryService.discover("sskv-local", "now-10m", "now", "level", null));
            assertEquals(ErrorCode.INVALID_ARGUMENT, badLabel.error().code());
            assertTrue(badLabel.error().text().contains("only the \"file\" label"));

            var badGroup = assertThrows(LokiOperationException.class,
                    () -> countService.count("sskv-local", "{file=\"DefaultServer.log\"}", "now-10m", "now", "level"));
            assertEquals(ErrorCode.INVALID_ARGUMENT, badGroup.error().code());
            assertTrue(badGroup.error().text().contains("can group only by \"file\""));

            var badGroupTime = assertThrows(LokiOperationException.class,
                    () -> countService.count("sskv-local", "{file=\"DefaultServer.log\"}", "now-10m", "now",
                            "level,time", "5m"));
            assertEquals(ErrorCode.INVALID_ARGUMENT, badGroupTime.error().code());
        }
    }

    @Test
    void truncatedDiscoveryKeepsNewestFileMetadataAndScope(@TempDir Path temp) throws Exception {
        Path configFile = temp.resolve("connections.json");
        Files.writeString(configFile, """
                {"connections":{"logs":{"type":"directory","directory":".","limits":{"maxResponseBytes":1024},
                  "files":[{"glob":"*.log","records":[{"startPattern":"^(?<ts>[0-9]+)",
                  "timestampGroup":"ts","timestampType":"epochMillis"}]}]}}}
                """);
        for (int i = 0; i < 201; i++) {
            Path log = Files.writeString(temp.resolve("file-" + i + ".log"), "x");
            Files.setLastModifiedTime(log, FileTime.fromMillis(1_700_000_000_000L + i * 1000L));
        }
        var registry = new ConnectionRegistry(ConnectionsLoader.loadConfig(configFile, System::getenv).connections());
        try (var client = new LokiHttpClient(registry)) {
            var discovery = new DiscoveryService(registry, client);
            String files = discovery.discover("logs", null, null, "file", null);
            assertTrue(files.contains("201 configured files"));
            assertTrue(files.contains("start and end do not filter it"));
            assertTrue(files.contains("1 B") && files.contains("file-200.log"));
            assertFalse(files.contains("file-0.log"));
            assertTrue(files.contains("Output limit reached"));
            assertTrue(ResponseText.bytes(files) <= 1024 - ResponseText.ENVELOPE_BYTES);

            String series = discovery.discover("logs", null, null, null, "{file=~\".+\"}");
            assertTrue(series.contains("Narrow match."));
            assertFalse(series.contains("Narrow match or the time window"));
        }
    }

    @Test
    void countLogsReportsIncompleteScanWhenMaxScanBytesReached(@TempDir Path temp) throws Exception {
        Path logDir = temp.resolve("dev-logs");
        Files.createDirectories(logDir);
        var sb = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            sb.append("2026-12-04 16:20:0").append(i % 10)
                    .append(" _ _ ERROR spectrum.app Failure ").append(i).append(' ').append("x".repeat(150)).append('\n');
        }
        Files.writeString(logDir.resolve("RTK-DEV.out"), sb.toString(), StandardCharsets.UTF_8);

        Path configFile = temp.resolve("connections.json");
        Files.writeString(configFile, """
                {
                  "connections": {
                    "sskv-dev": {
                      "type": "directory",
                      "timezone": "Europe/Moscow",
                      "directory": "${LOG_DIR}",
                      "limits": { "maxScanBytes": 1024 },
                      "files": [
                        {
                          "glob": "*.out*",
                          "charset": "UTF-8",
                          "records": [
                            {
                              "startPattern": "^(?<ts>\\\\d{4}-\\\\d{2}-\\\\d{2} \\\\d{2}:\\\\d{2}:\\\\d{2})\\\\s+",
                              "timestampType": "pattern",
                              "timestampGroup": "ts",
                              "timestampPattern": "yyyy-MM-dd HH:mm:ss"
                            }
                          ]
                        }
                      ]
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        var config = ConnectionsLoader.loadConfig(configFile, Map.of("LOG_DIR", logDir.toString())::get);
        var registry = new ConnectionRegistry(config.connections());
        try (var client = new LokiHttpClient(registry)) {
            Clock fixed = Clock.fixed(Instant.parse("2026-12-04T13:25:00Z"), ZoneOffset.UTC);
            String result = new CountService(registry, client, fixed)
                    .count("sskv-dev", "{file=\"RTK-DEV.out\"} |= \"ERROR\"", "now-10m", "now", null);
            assertTrue(result.startsWith("Incomplete count (Scan byte limit reached"));
            assertTrue(result.contains("At least "));
        }
    }

    @Test
    void queryAndCountMentionAFileWithoutAnyMatchingRecordStart(@TempDir Path temp) throws Exception {
        Path logDir = temp.resolve("dev-logs");
        Files.createDirectories(logDir);
        Files.writeString(logDir.resolve("RTK-DEV.out"), "plain text without a record start\n",
                StandardCharsets.UTF_8);

        Path configFile = temp.resolve("connections.json");
        Files.writeString(configFile, """
                {
                  "connections": {
                    "sskv-dev": {
                      "type": "directory",
                      "timezone": "Europe/Moscow",
                      "directory": "${LOG_DIR}",
                      "files": [
                        {
                          "glob": "*.out*",
                          "charset": "UTF-8",
                          "records": [
                            {
                              "startPattern": "^(?<ts>\\\\d{4}-\\\\d{2}-\\\\d{2} \\\\d{2}:\\\\d{2}:\\\\d{2})\\\\s+",
                              "timestampType": "pattern",
                              "timestampGroup": "ts",
                              "timestampPattern": "yyyy-MM-dd HH:mm:ss"
                            }
                          ]
                        }
                      ]
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        var config = ConnectionsLoader.loadConfig(configFile, Map.of("LOG_DIR", logDir.toString())::get);
        var registry = new ConnectionRegistry(config.connections());
        try (var client = new LokiHttpClient(registry)) {
            Clock fixed = Clock.fixed(Instant.parse("2026-12-04T13:25:00Z"), ZoneOffset.UTC);
            String query = new QueryService(registry, client, fixed)
                    .logs("sskv-dev", "{file=\"RTK-DEV.out\"}", "now-10m", "now", 10, false, "newest");
            assertTrue(query.contains("no line matched a configured record start"));
            assertTrue(query.contains("RTK-DEV.out"));

            String count = new CountService(registry, client, fixed)
                    .count("sskv-dev", "{file=\"RTK-DEV.out\"}", "now-10m", "now", null);
            assertTrue(count.contains("0 lines match"));
            assertTrue(count.contains("no line matched a configured record start"));

            Path exportDir = temp.resolve("exports");
            Files.createDirectories(exportDir);
            var exportService = new ExportService(registry, client, new ExportRoots(exportDir, List.of(exportDir)), fixed);
            String report = exportService.export("sskv-dev", "{file=\"RTK-DEV.out\"}", "now-10m", "now", "raw", null);
            assertTrue(report.contains("no matching lines, no file written"));
            assertTrue(report.contains("no line matched a configured record start"));
        }
    }

    @Test
    void rejectsInvalidDirectoryConfigurations(@TempDir Path temp) throws Exception {
        // Mixing url and directory
        assertConfigFails(temp.resolve("mixed.json"), """
                {"connections":{"bad":{"type":"directory","url":"http://localhost:3100","directory":"logs","files":[{"glob":"*.log","records":[{"startPattern":"^(?<t>\\\\d+)","timestampType":"epochMillis","timestampGroup":"t"}]}]}}}
                """);
        // Missing timestampGroup in startPattern
        assertConfigFails(temp.resolve("bad-group.json"), """
                {"connections":{"bad":{"type":"directory","directory":"logs","files":[{"glob":"*.log","records":[{"startPattern":"^####","timestampType":"epochMillis","timestampGroup":"epochMs"}]}]}}}
                """);
        // Path traversal in glob
        assertConfigFails(temp.resolve("bad-glob.json"), """
                {"connections":{"bad":{"type":"directory","directory":"logs","files":[{"glob":"../*.log","records":[{"startPattern":"^(?<t>\\\\d+)","timestampType":"epochMillis","timestampGroup":"t"}]}]}}}
                """);
        // Unknown type
        assertConfigFails(temp.resolve("bad-type.json"), """
                {"connections":{"bad":{"type":"s3","directory":"logs"}}}
                """);
    }

    @Test
    void weblogicFormatsNormalizeServerOdlConsoleAndJulLines() {
        var formats = ConnectionsLoader.loadFormats(Path.of("examples", "weblogic-formats.json"));
        var normalizer = new EventNormalizer(formats);

        var wls = normalizer.normalize(new LogEvent("1796390598743000000", Map.of("file", "DefaultServer.log"),
                "####<04.12.2026 16:23:18 GMT+03:00> <Error> <HTTP> <HOST> <DefaultServer> <T9> <<WLS Kernel>> <> <ecid> <1796390598743> <BEA-101165> <Could not load filter.\n"
                        + "java.lang.IllegalStateException: Boom\n\tat javax.faces.FactoryFinder.getFactory(FactoryFinder.java:725)\n>",
                Map.of()), List.of("file"));
        assertEquals("ERROR", wls.level());
        assertEquals("HTTP", wls.logger());
        assertEquals("Could not load filter.", wls.message());
        assertTrue(wls.stackTrace().contains("FactoryFinder.getFactory"));

        var odl = normalizer.normalize(new LogEvent("1796390721631000000", Map.of("file", "DefaultServer-diagnostic.log"),
                "[2026-12-04T16:25:21.631+03:00] [DefaultServer] [WARNING] [JPS-07602] [oracle.jps.deployment] [tid: [STANDBY].ExecuteThread: '5' for queue: 'default'] [APP: sskv-ssv] Policy removal failed.",
                Map.of()), List.of("file"));
        assertEquals("WARNING", odl.level());
        assertEquals("oracle.jps.deployment", odl.logger());
        assertEquals("Policy removal failed.", odl.message());

        var console = normalizer.normalize(new LogEvent("1746614382000000000", Map.of("file", "RTK-DEV.out"),
                "<07.05.2025 13:39:42 GMT+03:00> <Warning> <oracle.adf.SimpleSelectOneRenderer> <BEA-000000> <Could not find selected item> ",
                Map.of()), List.of("file"));
        assertEquals("WARNING", console.level());
        assertEquals("oracle.adf.SimpleSelectOneRenderer", console.logger());
        assertEquals("Could not find selected item", console.message());

        var jul = normalizer.normalize(new LogEvent("1768545481000000000", Map.of("file", "RTK-DEV.out"),
                "2026-01-16 09:38:01 _ _ INFO spectrum.ui.common.monitoring Загрузка CPU: 19.0",
                Map.of()), List.of("file"));
        assertEquals("INFO", jul.level());
        assertEquals("spectrum.ui.common.monitoring", jul.logger());
        assertEquals("Загрузка CPU: 19.0", jul.message());
    }

    private static void assertConfigFails(Path file, String json) throws Exception {
        Files.writeString(file, json, StandardCharsets.UTF_8);
        var failure = assertThrows(LokiOperationException.class, () -> ConnectionsLoader.loadConfig(file, System::getenv));
        assertEquals(ErrorCode.CONFIGURATION_ERROR, failure.error().code());
    }
}
