package ru.it_spectrum.ai.loki.mcp.directory;

import org.junit.jupiter.api.Test;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.error.LokiOperationException;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DirectoryQueryTest {

    @Test
    void parsesSelectorAndChainedLineFilters() {
        var query = DirectoryQuery.parse(
                "{file=\"DefaultServer.log\"} |= \"Exception\" != \"Ignorable\" |~ `Illegal(State|Argument)` !~ \"skip\"");

        assertTrue(query.matchesLabels(Map.of("file", "DefaultServer.log")));
        assertFalse(query.matchesLabels(Map.of("file", "DefaultDomain.log")));

        assertTrue(query.matchesLine("java.lang.IllegalStateException: boom"));
        assertFalse(query.matchesLine("java.lang.IllegalStateException: Ignorable"));
        assertFalse(query.matchesLine("java.lang.IllegalStateException: skip me"));
        assertFalse(query.matchesLine("java.lang.NullPointerException: boom"));
    }

    @Test
    void supportsRegexAndNegatedLabelMatchers() {
        var query = DirectoryQuery.parse("{file=~\"DefaultServer\\\\.log.*\", file!=\"DefaultServer.log00001\"}");

        assertTrue(query.matchesLabels(Map.of("file", "DefaultServer.log")));
        assertTrue(query.matchesLabels(Map.of("file", "DefaultServer.log00044")));
        assertFalse(query.matchesLabels(Map.of("file", "DefaultServer.log00001")));
        assertFalse(query.matchesLabels(Map.of("file", "DefaultDomain.log")));
    }

    @Test
    void rejectsUnsupportedLogQlConstructsClearly() {
        assertInvalid("{file=\"DefaultServer.log\"} | json");
        assertInvalid("{file=\"DefaultServer.log\"} | logfmt");
        assertInvalid("{file=\"DefaultServer.log\"} | line_format \"{{.msg}}\"");
        assertInvalid("{file=\"DefaultServer.log\"} |= \"a\" or \"b\"");
        assertInvalid("count_over_time({file=\"DefaultServer.log\"}[5m])");
        assertInvalid("{}");
        assertInvalid("{level=\"ERROR\"}");
        assertInvalid("{file=~\".+\", level!=\"INFO\"}");
        assertInvalid("{file=~\"[unclosed\"}");
    }

    private static void assertInvalid(String query) {
        var failure = assertThrows(LokiOperationException.class, () -> DirectoryQuery.parse(query));
        assertEquals(ErrorCode.INVALID_ARGUMENT, failure.error().code());
    }
}
