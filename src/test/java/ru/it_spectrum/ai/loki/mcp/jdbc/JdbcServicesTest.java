package ru.it_spectrum.ai.loki.mcp.jdbc;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionDefinition;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionLimits;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionRegistry;
import ru.it_spectrum.ai.loki.mcp.connection.ExportRoots;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcDialect;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcSource;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcTarget;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.error.LokiOperationException;
import ru.it_spectrum.ai.loki.mcp.service.ConnectionsService;
import ru.it_spectrum.ai.loki.mcp.service.CountService;
import ru.it_spectrum.ai.loki.mcp.service.DiscoveryService;
import ru.it_spectrum.ai.loki.mcp.service.ExportService;
import ru.it_spectrum.ai.loki.mcp.service.QueryService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcServicesTest {
    private static final String H2_URL =
            "jdbc:h2:mem:wslogtest;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    private static final String H2_USER = "sa";
    private static final String H2_PASS = "";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);

    @BeforeAll
    static void initDatabase() throws Exception {
        try (Connection conn = DriverManager.getConnection(H2_URL, H2_USER, H2_PASS);
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE web_service (
                        web_service_id INT PRIMARY KEY,
                        ws_name VARCHAR(64) NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE web_service_log (
                        web_service_log_id INT PRIMARY KEY,
                        web_service_id INT NOT NULL,
                        wsl_request_time TIMESTAMP NOT NULL,
                        wls_operation_name VARCHAR(64),
                        wsl_request_data CLOB,
                        wsl_response_data CLOB
                    )
                    """);
            st.execute("INSERT INTO web_service VALUES (1, 'SBP'), (2, 'FNS')");
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO web_service_log VALUES (?, ?, ?, ?, ?, ?)")) {
                insertRow(ps, 1, 1, "2026-12-09T10:10:00Z", "SendPayment", "<req>pay-101</req>", "<resp>OK</resp>");
                insertRow(ps, 2, 1, "2026-12-09T10:20:00Z", "CheckStatus", "<req>chk-101</req>", "<resp>ERROR Timeout</resp>");
                insertRow(ps, 3, 2, "2026-12-09T11:05:00Z", "GetInn", "<req>inn-999</req>", "<resp>OK</resp>");
                insertRow(ps, 4, 1, "2026-12-09T11:30:00Z", "SendPayment",
                        "<req>" + "A".repeat(400) + "</req>", "<resp>ERROR Failed</resp>");
            }
        }
    }

    private static void insertRow(PreparedStatement ps, int id, int wsId, String isoUtc, String op,
                                  String req, String resp) throws Exception {
        ps.setInt(1, id);
        ps.setInt(2, wsId);
        ps.setTimestamp(3, Timestamp.from(Instant.parse(isoUtc)),
                Calendar.getInstance(TimeZone.getTimeZone(ZoneOffset.UTC)));
        ps.setString(4, op);
        ps.setString(5, req);
        ps.setString(6, resp);
        ps.executeUpdate();
    }

    private ConnectionRegistry registry(ConnectionLimits limits, String exportFormat) {
        var target = new JdbcTarget(H2_URL, H2_USER, H2_PASS, JdbcDialect.POSTGRESQL);
        var source = new JdbcSource(target,
                "SELECT wsl.web_service_log_id AS id, wsl.wsl_request_time AS ts, ws.ws_name AS service, "
                        + "wsl.wls_operation_name AS operation, wsl.wsl_request_data AS request, "
                        + "wsl.wsl_response_data AS response "
                        + "FROM web_service_log wsl JOIN web_service ws ON ws.web_service_id = wsl.web_service_id",
                "ts", "id", List.of("service", "operation"), List.of("request", "response"),
                "REQ: {request} | RESP: {response}");
        var def = new ConnectionDefinition("ws-db", "Web service log DB", "Filter by service or operation.",
                source, ZoneOffset.UTC, limits, List.of("service"), List.of(), List.of(), null, exportFormat);
        return new ConnectionRegistry(List.of(def));
    }

    @Test
    void listConnectionsHidesJdbcSecretsAndSql() {
        var service = new ConnectionsService(registry(ConnectionLimits.DEFAULTS, null));
        String out = service.list();
        assertThat(out).contains("ws-db").contains("Web service log DB");
        assertThat(out).doesNotContain("jdbc:h2").doesNotContain("web_service_log").doesNotContain("SELECT");
    }

    @Test
    void discoverLogsListsLabelsValuesAndSeries() {
        var discovery = new DiscoveryService(registry(ConnectionLimits.DEFAULTS, null), null, FIXED_CLOCK);

        String labels = discovery.discover("ws-db", "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", null, null);
        assertThat(labels).contains("Labels — ws-db: 2.").contains("operation").contains("service");

        String services = discovery.discover("ws-db", "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", "service", null);
        assertThat(services).contains("Values of service — ws-db").contains("FNS").contains("SBP");

        String series = discovery.discover("ws-db", "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z",
                null, "{service=\"SBP\"}");
        assertThat(series).contains("label sets found in database")
                .contains("{operation=\"CheckStatus\", service=\"SBP\"}")
                .contains("{operation=\"SendPayment\", service=\"SBP\"}");

        String scoped = discovery.discover("ws-db", "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z",
                "operation", "{service=\"FNS\"}");
        assertThat(scoped).contains("GetInn").doesNotContain("SendPayment");

        assertThatThrownBy(() -> discovery.discover("ws-db", "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z",
                "missing", null))
                .isInstanceOf(LokiOperationException.class)
                .hasMessageContaining("Unknown label \"missing\"");
    }

    @Test
    void countLogsSupportsTotalLabelTimeAndScanLimit() {
        var count = new CountService(registry(ConnectionLimits.DEFAULTS, null), null, FIXED_CLOCK);

        String total = count.count("ws-db", "{} |= \"ERROR\"",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", null, null);
        assertThat(total).startsWith("2 lines match {} |= \"ERROR\"");

        String byService = count.count("ws-db", "{}",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", "service", null);
        assertThat(byService).contains("4 lines match").contains("SBP").contains("3").contains("FNS").contains("1");

        String byTime = count.count("ws-db", "{}",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", "time", "1h");
        assertThat(byTime).contains("4 lines match").contains("10:00").contains("11:00");

        String byServiceTime = count.count("ws-db", "{service=~\"S.*\"} |~ \"ERROR\"",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", "service,time", "1h");
        assertThat(byServiceTime).contains("2 lines match").contains("SBP");

        ConnectionLimits tinyScan = new ConnectionLimits(5000, 30000, 1024 * 1024, 65536, 100, 86400,
                1000, 1024 * 1024, 86400, 86400, 86400, 86400, 25000, 1024 * 1024, 512 * 1024, 2);
        var limitedCount = new CountService(registry(tinyScan, null), null, FIXED_CLOCK);
        String incomplete = limitedCount.count("ws-db", "{} |~ \"req\"",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", null, null);
        assertThat(incomplete).contains("Incomplete count").contains("maxScanRows (2 rows)");
    }

    @Test
    void queryLogsSupportsOrderingPaginationFiltersAndClobTruncation() {
        var query = new QueryService(registry(ConnectionLimits.DEFAULTS, null), null, FIXED_CLOCK);

        String newest = query.logs("ws-db", "{service=\"SBP\"}",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", 2, true, "newest");
        assertThat(newest).contains("newest 2 lines (more exist)")
                .contains("chk-101")
                .contains("ERROR Failed")
                .doesNotContain("pay-101");

        String oldest = query.logs("ws-db", "{service=\"SBP\"} |= \"ERROR\"",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", 10, true, "oldest");
        assertThat(oldest).contains("all 2 lines:").contains("ERROR Timeout").contains("ERROR Failed");

        ConnectionLimits smallEvent = new ConnectionLimits(5000, 30000, 1024 * 1024, 65536, 100, 86400,
                1000, 1024 * 1024, 86400, 86400, 86400, 86400, 25000, 1024 * 1024, 80, 1000);
        var truncatedQuery = new QueryService(registry(smallEvent, null), null, FIXED_CLOCK);
        String truncated = truncatedQuery.logs("ws-db", "{service=\"SBP\"} |= \"Failed\"",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", 5, true, "newest");
        assertThat(truncated).contains("[truncated]");
    }

    @Test
    void exportLogsPagesForwardAndRendersFieldsInExportFormat(@TempDir Path tempDir) throws Exception {
        ConnectionLimits smallPage = new ConnectionLimits(5000, 30000, 1024 * 1024, 65536, 2, 86400,
                1000, 1024 * 1024, 86400, 86400, 86400, 86400, 25000, 1024 * 1024, 512 * 1024, 1000);
        var export = new ExportService(
                registry(smallPage, "{time} [{service}/{operation}] {line}"),
                null, new ExportRoots(tempDir, List.of(tempDir)), FIXED_CLOCK);

        String report = export.export("ws-db", "{}",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", null, tempDir.toString());
        assertThat(report).contains("4 lines,").contains("format connection default").contains("All matching lines are written.");
        Matcher m = Pattern.compile("File: (.+)").matcher(report);
        assertThat(m.find()).isTrue();
        List<String> lines = Files.readAllLines(Path.of(m.group(1).trim()));
        assertThat(lines).hasSize(4);
        assertThat(lines.get(0)).contains("[SBP/SendPayment] REQ: <req>pay-101</req> | RESP: <resp>OK</resp>");
        assertThat(lines.get(2)).contains("[FNS/GetInn] REQ: <req>inn-999</req> | RESP: <resp>OK</resp>");
    }

    @Test
    void sqlErrorsNeverLeakSqlOrJdbcUrl() {
        var target = new JdbcTarget(H2_URL, H2_USER, H2_PASS, JdbcDialect.POSTGRESQL);
        var broken = new JdbcSource(target, "SELECT ts, msg FROM non_existent_secret_table",
                "ts", null, List.of(), List.of("msg"), null);
        var def = new ConnectionDefinition("broken-db", "Broken", null, broken, ZoneOffset.UTC,
                ConnectionLimits.DEFAULTS, ConnectionDefinition.DEFAULT_SERVICE_LABELS,
                List.of(), List.of(), null, null);
        var query = new QueryService(new ConnectionRegistry(List.of(def)), null, FIXED_CLOCK);

        assertThatThrownBy(() -> query.logs("broken-db", "{}",
                "2026-12-09T10:00:00Z", "2026-12-09T12:00:00Z", 10, false, "newest"))
                .isInstanceOf(LokiOperationException.class)
                .satisfies(ex -> {
                    var op = (LokiOperationException) ex;
                    assertThat(op.error().code()).isEqualTo(ErrorCode.UPSTREAM_QUERY_ERROR);
                    assertThat(op.getMessage())
                            .doesNotContain("non_existent_secret_table")
                            .doesNotContain("jdbc:h2")
                            .doesNotContain("SELECT");
                });
    }
}
