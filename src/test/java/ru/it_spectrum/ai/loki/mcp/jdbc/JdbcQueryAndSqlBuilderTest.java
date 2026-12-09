package ru.it_spectrum.ai.loki.mcp.jdbc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.loki.mcp.client.LokiHttpClient;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionsLoader;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcDialect;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcSource;
import ru.it_spectrum.ai.loki.mcp.connection.JdbcTarget;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.error.LokiOperationException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcQueryAndSqlBuilderTest {

    @Test
    void parsesEmptySelectorAndLineFilters() {
        JdbcQuery query = JdbcQuery.parse("{} |= \"NullPointer\" != \"ignore\" |~ \"err[0-9]+\"", List.of("service"));
        assertThat(query.matchers()).isEmpty();
        assertThat(query.filters()).hasSize(3);
        assertThat(query.hasJavaLabelFilters()).isFalse();
        assertThat(query.hasJavaLineFilters()).isTrue();
        assertThat(query.matchesJavaLine("err42 happened")).isTrue();
        assertThat(query.matchesJavaLine("ok")).isFalse();
    }

    @Test
    void rejectsUnknownLabelAndUnsupportedLogqlStage() {
        assertThatThrownBy(() -> JdbcQuery.parse("{unknown=\"x\"}", List.of("service", "operation")))
                .isInstanceOf(LokiOperationException.class)
                .hasMessageContaining("Unknown label \"unknown\"")
                .hasMessageContaining("service, operation");

        assertThatThrownBy(() -> JdbcQuery.parse("{service=\"sbp\"} | json", List.of("service")))
                .isInstanceOf(LokiOperationException.class)
                .hasMessageContaining("Unsupported LogQL stage");
    }

    @Test
    void buildsOracleSqlWithRownumAndDbmsLobInstr() {
        var target = new JdbcTarget("jdbc:oracle:thin:@//host:1521/orcl", "reader", "secret", JdbcDialect.ORACLE);
        var source = new JdbcSource(target,
                "SELECT dl.debug_log_id AS id, dl.dl_ts AS ts, dl.dl_desc AS desc_name, dl.dl_clob AS clob_text, "
                        + "XMLSERIALIZE(CONTENT dl.dl_info AS CLOB) AS info_xml FROM SSV.DEBUG_LOG dl",
                "ts", "id", List.of("desc_name"), List.of("clob_text", "info_xml"), "{clob_text}\n{info_xml}");
        JdbcQuery query = JdbcQuery.parse("{desc_name=\"app\"} |= \"ORA-\" != \"debug\"", source.labels());
        Instant start = Instant.parse("2026-12-09T10:00:00Z");
        Instant end = Instant.parse("2026-12-09T11:00:00Z");

        JdbcSqlBuilder.BuiltSql built = JdbcSqlBuilder.buildQuery(
                source, query, start, end, LokiHttpClient.Direction.BACKWARD, 51);

        assertThat(built.sql()).startsWith("SELECT * FROM (SELECT q.ts, q.id, q.desc_name, q.clob_text, q.info_xml");
        assertThat(built.sql()).contains("WHERE q.ts >= ? AND q.ts <= ?");
        assertThat(built.sql()).contains("AND q.desc_name = ?");
        assertThat(built.sql()).contains("AND (DBMS_LOB.INSTR(q.clob_text, ?) > 0 OR DBMS_LOB.INSTR(q.info_xml, ?) > 0)");
        assertThat(built.sql()).contains("AND (NVL(DBMS_LOB.INSTR(q.clob_text, ?), 0) = 0 AND NVL(DBMS_LOB.INSTR(q.info_xml, ?), 0) = 0)");
        assertThat(built.sql()).contains("ORDER BY q.ts DESC, q.id DESC) WHERE ROWNUM <= ?");
        assertThat(built.params()).containsExactly(start, end, "app", "ORA-", "ORA-", "debug", "debug", 51);
    }

    @Test
    void buildsPostgresSqlWithLimitAndPosition() {
        var target = new JdbcTarget("jdbc:postgresql://localhost:5432/app", "reader", "secret", JdbcDialect.POSTGRESQL);
        var source = new JdbcSource(target,
                "SELECT id, created_at AS ts, service_name AS service, request_body AS req FROM ws_log",
                "ts", "id", List.of("service"), List.of("req"), null);
        JdbcQuery query = JdbcQuery.parse("{service!=\"health\"} |= \"timeout\"", source.labels());
        Instant start = Instant.parse("2026-12-09T10:00:00Z");
        Instant end = Instant.parse("2026-12-09T11:00:00Z");

        JdbcSqlBuilder.BuiltSql built = JdbcSqlBuilder.buildQuery(
                source, query, start, end, LokiHttpClient.Direction.FORWARD, 20);

        assertThat(built.sql()).contains("AND (q.service IS NULL OR q.service <> ?)");
        assertThat(built.sql()).contains("AND (POSITION(? IN CAST(q.req AS TEXT)) > 0)");
        assertThat(built.sql()).endsWith("ORDER BY q.ts ASC, q.id ASC LIMIT ?");
        assertThat(built.params()).containsExactly(start, end, "health", "timeout", 20);
    }

    @Test
    void loadsJdbcConfigFromArraySqlAndValidatesStrictRules(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("connections.json");
        Files.writeString(file, """
                {
                  "jdbcTargets": {
                    "ora": {
                      "url": "${ORA_URL}",
                      "user": "${ORA_USER}",
                      "password": "${ORA_PASS}"
                    }
                  },
                  "connections": {
                    "debug-db": {
                      "type": "jdbc",
                      "jdbc": "ora",
                      "description": "Debug table",
                      "timezone": "Europe/Moscow",
                      "sql": [
                        "SELECT id, dl_ts AS ts, dl_desc AS desc_name, dl_clob AS msg",
                        "FROM SSV.DEBUG_LOG"
                      ],
                      "timestamp": "ts",
                      "id": "id",
                      "labels": ["desc_name"],
                      "fields": ["msg"],
                      "line": "{{id}} {msg}",
                      "limits": {
                        "maxScanRows": 5000
                      }
                    }
                  }
                }
                """);
        Map<String, String> env = Map.of(
                "ORA_URL", "jdbc:oracle:thin:@//db:1521/orcl",
                "ORA_USER", "reader",
                "ORA_PASS", "topsecret");
        var loaded = ConnectionsLoader.loadConfig(file, env::get);
        assertThat(loaded.connections()).hasSize(1);
        var def = loaded.connections().getFirst();
        assertThat(def.limits().maxScanRows()).isEqualTo(5000);
        assertThat(def.source()).isInstanceOf(JdbcSource.class);
        JdbcSource src = (JdbcSource) def.source();
        assertThat(src.target().dialect()).isEqualTo(JdbcDialect.ORACLE);
        assertThat(src.renderLine(Map.of("msg", "hello"))).isEqualTo("{id} hello");
        assertThat(src.toString()).doesNotContain("topsecret").doesNotContain("SSV.DEBUG_LOG");
        assertThat(src.target().toString()).doesNotContain("topsecret").doesNotContain("db:1521");
    }

    @Test
    void rejectsDangerousSqlOrInvalidTemplateField(@TempDir Path tempDir) throws Exception {
        Path badSql = tempDir.resolve("bad-sql.json");
        Files.writeString(badSql, """
                {
                  "jdbcTargets": {
                    "pg": {"url": "jdbc:postgresql://localhost/db", "user": "u", "password": "p"}
                  },
                  "connections": {
                    "c": {
                      "type": "jdbc",
                      "jdbc": "pg",
                      "sql": "SELECT ts, msg FROM logs; DROP TABLE logs",
                      "timestamp": "ts",
                      "fields": ["msg"]
                    }
                  }
                }
                """);
        assertThatThrownBy(() -> ConnectionsLoader.loadConfig(badSql, k -> null))
                .isInstanceOf(LokiOperationException.class)
                .extracting(e -> ((LokiOperationException) e).error().code())
                .isEqualTo(ErrorCode.CONFIGURATION_ERROR);

        Path badTemplate = tempDir.resolve("bad-template.json");
        Files.writeString(badTemplate, """
                {
                  "jdbcTargets": {
                    "pg": {"url": "jdbc:postgresql://localhost/db", "user": "u", "password": "p"}
                  },
                  "connections": {
                    "c": {
                      "type": "jdbc",
                      "jdbc": "pg",
                      "sql": "SELECT ts, msg FROM logs",
                      "timestamp": "ts",
                      "fields": ["msg"],
                      "line": "{missing_field}"
                    }
                  }
                }
                """);
        assertThatThrownBy(() -> ConnectionsLoader.loadConfig(badTemplate, k -> null))
                .isInstanceOf(LokiOperationException.class)
                .extracting(e -> ((LokiOperationException) e).error().code())
                .isEqualTo(ErrorCode.CONFIGURATION_ERROR);
    }
}
