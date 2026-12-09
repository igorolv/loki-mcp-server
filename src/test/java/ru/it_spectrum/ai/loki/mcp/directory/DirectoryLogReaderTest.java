package ru.it_spectrum.ai.loki.mcp.directory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.loki.mcp.client.LokiHttpClient.Direction;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionDefinition;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionLimits;
import ru.it_spectrum.ai.loki.mcp.connection.DirectoryFileRule;
import ru.it_spectrum.ai.loki.mcp.connection.DirectorySource;
import ru.it_spectrum.ai.loki.mcp.connection.RecordRule;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DirectoryLogReaderTest {
    private static final Charset CP1251 = Charset.forName("windows-1251");
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");

    private static final RecordRule WEBLOGIC_RULE = new RecordRule(
            Pattern.compile("^####<[^>]+>.*<(?<epochMs>\\d{13})>\\s+<"),
            RecordRule.TimestampType.EPOCH_MILLIS, "epochMs", null);

    private static final RecordRule ODL_RULE = new RecordRule(
            Pattern.compile("^\\[(?<ts>\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}[+-]\\d{2}:\\d{2})\\]\\s+\\["),
            RecordRule.TimestampType.ISO_OFFSET, "ts", null);

    private static final List<RecordRule> OUT_RULES = List.of(
            new RecordRule(
                    Pattern.compile("^(?<ts>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})\\s+"),
                    RecordRule.TimestampType.PATTERN, "ts",
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)),
            new RecordRule(
                    Pattern.compile("^<(?<ts>\\d{2}\\.\\d{2}\\.\\d{4} \\d{2}:\\d{2}:\\d{2} GMT[+-]\\d{2}:\\d{2})>\\s+<"),
                    RecordRule.TimestampType.PATTERN, "ts",
                    DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss O", Locale.ROOT)),
            new RecordRule(
                    Pattern.compile("^(?<ts>\\d{2}\\.\\d{2}\\.\\d{4} \\d{2}:\\d{2}:\\d{2}):\\s+"),
                    RecordRule.TimestampType.PATTERN, "ts",
                    DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss", Locale.ROOT))
    );

    @Test
    void readsWebLogicCp1251MultilineStackTraceAndRotatedFiles(@TempDir Path dir) throws Exception {
        String rotated = """
                ####<04.12.2026 16:10:00 GMT+03:00> <Info> <WebLogicServer> <HOST> <DefaultServer> <T1> <> <> <ecid> <1796389800000> <BEA-000000> <Старый запуск сервера>
                """;
        String active = """
                ####<04.12.2026 16:23:08 GMT+03:00> <Info> <Deployer> <HOST> <DefaultServer> <T9> <> <> <ecid> <1796390588438> <BEA-149059> <Модуль sskv-ssv запущен, порт 127.0.0.1:52\u00A0786>
                ####<04.12.2026 16:23:18 GMT+03:00> <Error> <HTTP> <HOST> <DefaultServer> <T9> <<WLS Kernel>> <> <ecid> <1796390598743> <BEA-101165> <Could not load filter: TrinidadFilter.
                java.lang.IllegalStateException: Ошибка инициализации контекста
                \tat javax.faces.FactoryFinder.getFactory(FactoryFinder.java:725)
                \tat weblogic.servlet.internal.FilterManager.loadFilter(FilterManager.java:96)
                >
                ####<04.12.2026 16:25:31 GMT+03:00> <Info> <WebLogicServer> <HOST> <DefaultServer> <T18> <> <> <ecid> <1796390731712> <BEA-000236> <Stopping execute threads.>
                """;
        Files.writeString(dir.resolve("DefaultServer.log00044"), rotated, CP1251);
        Files.writeString(dir.resolve("DefaultServer.log"), active, CP1251);

        var def = directoryConnection(dir, List.of(new DirectoryFileRule("DefaultServer.log*", CP1251, List.of(WEBLOGIC_RULE))),
                ConnectionLimits.DEFAULTS);
        var reader = new DirectoryLogReader();

        var page = reader.readPage(def, "{file=\"DefaultServer.log\"} |= \"IllegalStateException\"",
                Instant.ofEpochMilli(1796390000000L), Instant.ofEpochMilli(1796390800000L),
                10, Direction.BACKWARD, 5_000);

        assertFalse(page.scanLimited());
        assertEquals(1, page.events().size());
        var event = page.events().getFirst();
        assertEquals("1796390598743000000", event.timestampNanos());
        assertEquals("DefaultServer.log", event.labels().get("file"));
        assertTrue(event.line().contains("Ошибка инициализации контекста"));
        assertTrue(event.line().contains("\tat javax.faces.FactoryFinder.getFactory"));
    }

    @Test
    void readsOdlDiagnosticLogInUtf8(@TempDir Path dir) throws Exception {
        String odl = """
                [2026-12-04T16:24:34.021+03:00] [DefaultServer] [WARNING] [WSM-02055] [oracle.wsm] [tid: T6] [APP: sskv-ssv] Error parsing descriptor.[[
                oracle.as.jmx.framework.util.MissingConfigurationFileException: File missing
                \tat oracle.as.jmx.framework.util.ExternalConfigHelper.get(ExternalConfigHelper.java:80)
                ]]
                [2026-12-04T16:25:21.631+03:00] [DefaultServer] [WARNING] [JPS-07602] [oracle.jps] [tid: T5] [APP: sskv-ssv] Policy removal failed.
                """;
        Files.writeString(dir.resolve("DefaultServer-diagnostic.log"), odl, StandardCharsets.UTF_8);

        var def = directoryConnection(dir,
                List.of(new DirectoryFileRule("DefaultServer-diagnostic.log*", StandardCharsets.UTF_8, List.of(ODL_RULE))),
                ConnectionLimits.DEFAULTS);
        var page = new DirectoryLogReader().readPage(def,
                "{file=\"DefaultServer-diagnostic.log\"} |= \"MissingConfigurationFileException\"",
                Instant.parse("2026-12-04T13:20:00Z"), Instant.parse("2026-12-04T13:30:00Z"),
                10, Direction.BACKWARD, 5_000);

        assertFalse(page.scanLimited());
        assertEquals(1, page.events().size());
        assertTrue(page.events().getFirst().line().contains("ExternalConfigHelper.java:80"));
    }

    @Test
    void parsesNcsaAccessTimestampWithRussianMonths() {
        var rule = new RecordRule(Pattern.compile("^\\[(?<ts>[^\\]]+)\\]"),
                RecordRule.TimestampType.NCSA, "ts", null);
        assertEquals(Instant.parse("2026-06-19T06:28:55Z"),
                rule.matchTimestamp("[19/июн/2026:09:28:55 +0300] request", MOSCOW));
        assertEquals(Instant.parse("2026-02-19T06:28:55Z"),
                rule.matchTimestamp("[19/февр./2026:09:28:55 +0300] request", MOSCOW));
        assertEquals(Instant.parse("2026-10-19T08:28:55Z"),
                rule.matchTimestamp("[19/окт/2026:11:28:55 +0300] request", MOSCOW));
        assertEquals(Instant.parse("2026-06-19T06:28:55Z"),
                rule.matchTimestamp("[19/Jun/2026:09:28:55 +0300] request", MOSCOW));
    }

    @Test
    void readsMixedOutFileWithBareStackTrace(@TempDir Path dir) throws Exception {
        String out = """
                16.01.2026 09:37:39: Поиск банкрота по ИНН = 1504029723
                <16.01.2026 09:37:50 GMT+03:00> <Warning> <oracle.adf> <BEA-000000> <Selected item not found>
                2026-01-16 09:38:01 _ _ INFO spectrum.ui.common.monitoring Загрузка CPU: 19.0
                [com.ctc.wstx.exc.WstxLazyException] com.ctc.wstx.exc.WstxIOException: SSL peer shut down incorrectly
                 at com.ctc.wstx.exc.WstxLazyException.throwLazily(WstxLazyException.java:43)
                 at spectrum.ui.common.backing.bankruptcy.load.BankruptcyLoadUtils.reloadByIdAllMess(BankruptcyLoadUtils.java:167)
                """;
        Files.writeString(dir.resolve("TST-RTK-01.out"), out, StandardCharsets.UTF_8);

        var def = directoryConnection(dir,
                List.of(new DirectoryFileRule("*.out*", StandardCharsets.UTF_8, OUT_RULES)),
                ConnectionLimits.DEFAULTS);
        var page = new DirectoryLogReader().readPage(def,
                "{file=\"TST-RTK-01.out\"} |= \"WstxIOException\"",
                Instant.parse("2026-01-16T06:30:00Z"), Instant.parse("2026-01-16T06:45:00Z"),
                10, Direction.BACKWARD, 5_000);

        assertFalse(page.scanLimited());
        assertEquals(1, page.events().size());
        assertTrue(page.events().getFirst().line().contains("BankruptcyLoadUtils.java:167"));
    }

    @Test
    void skipsFilesLastModifiedBeforeTheWindow(@TempDir Path dir) throws Exception {
        long base = Instant.parse("2026-12-04T13:20:00Z").toEpochMilli();
        String oldLine = "####<04.12.2026 13:20:00 GMT+03:00> <Info> <App> <H> <S> <T> <> <> <e> <"
                + (base - 3_600_000L) + "> <BEA-000000> <old>\n";
        String newLine = "####<04.12.2026 16:25:00 GMT+03:00> <Info> <App> <H> <S> <T> <> <> <e> <"
                + (base + 300_000L) + "> <BEA-000000> <new>\n";
        Path oldFile = dir.resolve("RTK-DEV.out00001");
        Path newFile = dir.resolve("RTK-DEV.out");
        Files.writeString(oldFile, oldLine, StandardCharsets.UTF_8);
        Files.writeString(newFile, newLine, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(oldFile, FileTime.fromMillis(base - 3_600_000L));
        Files.setLastModifiedTime(newFile, FileTime.fromMillis(base + 600_000L));

        var def = directoryConnection(dir,
                List.of(new DirectoryFileRule("*.out*", StandardCharsets.UTF_8, List.of(WEBLOGIC_RULE))),
                ConnectionLimits.DEFAULTS);
        var reader = new DirectoryLogReader();
        Instant start = Instant.ofEpochMilli(base);
        Instant end = Instant.ofEpochMilli(base + 3_600_000L);

        var page = reader.readPage(def, "{file=~\".*out.*\"}", start, end, 10, Direction.BACKWARD, 5_000);
        assertFalse(page.scanLimited());
        assertEquals(1, page.events().size());
        assertTrue(page.events().getFirst().line().contains("<new>"));
        assertNotNull(page.scanNote());
        assertTrue(page.scanNote().contains("1 file was skipped"));

        var count = reader.count(def, "{file=~\".*out.*\"}", start, end, null, null, null, null, 5_000);
        assertEquals(1, count.total());
        assertNotNull(count.scanNote());
        assertTrue(count.scanNote().contains("1 file was skipped"));
    }

    @Test
    void reportsFileContentWithoutAnyMatchingRecordStart(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("DefaultServer.log"), "plain text\nno timestamp here\n", StandardCharsets.UTF_8);

        var def = directoryConnection(dir,
                List.of(new DirectoryFileRule("DefaultServer.log", StandardCharsets.UTF_8, List.of(WEBLOGIC_RULE))),
                ConnectionLimits.DEFAULTS);
        var reader = new DirectoryLogReader();
        Instant start = Instant.parse("2026-12-04T13:20:00Z");
        Instant end = Instant.parse("2026-12-04T13:30:00Z");

        var page = reader.readPage(def, "{file=\"DefaultServer.log\"}", start, end, 10, Direction.BACKWARD, 5_000);
        assertTrue(page.events().isEmpty());
        assertFalse(page.scanLimited());
        assertNotNull(page.scanNote());
        assertTrue(page.scanNote().contains("no line matched a configured record start"));
        assertTrue(page.scanNote().contains("DefaultServer.log"));

        var count = reader.count(def, "{file=\"DefaultServer.log\"}", start, end, null, null, null, null, 5_000);
        assertEquals(0, count.total());
        assertNotNull(count.scanNote());
        assertTrue(count.scanNote().contains("no line matched a configured record start"));
    }

    @Test
    void backwardScanHandlesMultiChunkFilesAndPreservesOrderForSameTimestamp(@TempDir Path dir) throws Exception {
        var sb = new StringBuilder();
        long base = 1796390000000L;
        for (int i = 0; i < 600; i++) {
            long ts = base + (i < 598 ? i * 1000L : 598_000L);
            sb.append("####<04.12.2026 16:20:00 GMT+03:00> <Info> <App> <H> <S> <T> <> <> <e> <")
                    .append(ts).append("> <BEA-000000> <Message ").append(i).append(" ").append("x".repeat(120)).append(">\n");
        }
        Files.writeString(dir.resolve("DefaultServer.log"), sb.toString(), CP1251);

        var def = directoryConnection(dir,
                List.of(new DirectoryFileRule("DefaultServer.log", CP1251, List.of(WEBLOGIC_RULE))),
                ConnectionLimits.DEFAULTS);
        var page = new DirectoryLogReader().readPage(def, "{file=\"DefaultServer.log\"}",
                Instant.ofEpochMilli(base), Instant.ofEpochMilli(base + 700_000L),
                3, Direction.BACKWARD, 5_000);

        assertFalse(page.scanLimited());
        assertEquals(3, page.events().size());
        assertTrue(page.events().get(0).line().contains("Message 597 "));
        assertTrue(page.events().get(1).line().contains("Message 598 "));
        assertTrue(page.events().get(2).line().contains("Message 599 "));
    }

    @Test
    void enforcesMaxScanBytesMaxEventBytesAndTimeout(@TempDir Path dir) throws Exception {
        var sb = new StringBuilder();
        long base = 1796390000000L;
        sb.append("####<04.12.2026 16:20:00 GMT+03:00> <Error> <App> <H> <S> <T> <> <> <e> <")
                .append(base).append("> <BEA-000000> <HugeError\n");
        for (int i = 0; i < 40; i++) {
            sb.append("\tat com.example.Frame").append(i).append("(Frame.java:").append(i).append(")\n");
        }
        sb.append(">\n");
        for (int i = 1; i <= 50; i++) {
            sb.append("####<04.12.2026 16:21:00 GMT+03:00> <Info> <App> <H> <S> <T> <> <> <e> <")
                    .append(base + i * 1000L).append("> <BEA-000000> <Padding ").append("p".repeat(200)).append(">\n");
        }
        Files.writeString(dir.resolve("DefaultServer.log"), sb.toString(), CP1251);

        // 1. maxEventBytes truncation in forward mode
        var smallEventLimits = new ConnectionLimits(5_000, 30_000, 8 * 1024 * 1024, 64 * 1024, 1_000, 86_400,
                500_000, 256L * 1024 * 1024, 86_400, 604_800, 604_800, 86_400, 25_000, 64L * 1024 * 1024, 300);
        var smallEventDef = directoryConnection(dir,
                List.of(new DirectoryFileRule("DefaultServer.log", CP1251, List.of(WEBLOGIC_RULE))), smallEventLimits);
        var eventPage = new DirectoryLogReader().readPage(smallEventDef, "{file=\"DefaultServer.log\"} |= \"HugeError\"",
                Instant.ofEpochMilli(base), Instant.ofEpochMilli(base + 100_000L), 5, Direction.FORWARD, 5_000);
        assertEquals(1, eventPage.events().size());
        assertTrue(eventPage.events().getFirst().line().contains("[event truncated at 300 bytes]"));

        // 2. maxScanBytes stops early
        var smallScanLimits = new ConnectionLimits(5_000, 30_000, 8 * 1024 * 1024, 64 * 1024, 1_000, 86_400,
                500_000, 256L * 1024 * 1024, 86_400, 604_800, 604_800, 86_400, 25_000, 1024, 512 * 1024);
        var smallScanDef = directoryConnection(dir,
                List.of(new DirectoryFileRule("DefaultServer.log", CP1251, List.of(WEBLOGIC_RULE))), smallScanLimits);
        var scanPage = new DirectoryLogReader().readPage(smallScanDef, "{file=\"DefaultServer.log\"} |= \"HugeError\"",
                Instant.ofEpochMilli(base), Instant.ofEpochMilli(base + 100_000L), 5, Direction.BACKWARD, 5_000);
        assertTrue(scanPage.scanLimited());
        assertNotNull(scanPage.scanNote());
        assertTrue(scanPage.scanNote().contains("Scan byte limit reached"));

        // Reading only the tail of a long record cannot diagnose a missing record-start rule.
        Files.writeString(dir.resolve("DefaultServer.log"), sb + "x".repeat(2048), CP1251);
        var partial = new DirectoryLogReader().readPage(smallScanDef, "{file=\"DefaultServer.log\"}",
                Instant.ofEpochMilli(base), Instant.ofEpochMilli(base + 100_000L), 5, Direction.BACKWARD, 5_000);
        assertTrue(partial.scanLimited());
        assertFalse(partial.scanNote().contains("no line matched"));

        // 3. timeout stops early
        var clock = new AtomicLong(0);
        var timeoutReader = new DirectoryLogReader(() -> clock.addAndGet(10_000_000_000L));
        var timeoutPage = timeoutReader.readPage(smallEventDef, "{file=\"DefaultServer.log\"} |= \"HugeError\"",
                Instant.ofEpochMilli(base), Instant.ofEpochMilli(base + 100_000L), 5, Direction.BACKWARD, 1_000);
        assertTrue(timeoutPage.scanLimited());
        assertNotNull(timeoutPage.scanNote());
        assertTrue(timeoutPage.scanNote().contains("Scan time limit reached"));
    }

    private static ConnectionDefinition directoryConnection(Path dir, List<DirectoryFileRule> rules,
                                                            ConnectionLimits limits) {
        return new ConnectionDefinition("sskv-local", "Local WebLogic", "Hint",
                new DirectorySource(dir, rules), MOSCOW, limits, List.of("file"),
                List.of(), List.of(), null, null);
    }
}
