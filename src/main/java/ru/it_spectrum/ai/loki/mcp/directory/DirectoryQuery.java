package ru.it_spectrum.ai.loki.mcp.directory;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Parses and evaluates the supported LogQL subset for directory connections:
 * a stream selector {@code {label="value", ...}} with {@code =}, {@code !=}, {@code =~}, {@code !~}
 * followed by optional line filters {@code |=}, {@code !=}, {@code |~}, {@code !~}.
 */
public final class DirectoryQuery {
    private static final String SUPPORTED = "Directory connections support a stream selector like "
            + "{file=\"DefaultServer.log\"} (with =, !=, =~, !~) and optional line filters "
            + "(|=, !=, |~, !~). Parsers (| json, | logfmt, | regexp), line_format, 'or' and metric queries "
            + "are not supported.";

    private final List<LabelMatcher> matchers;
    private final List<LineFilter> filters;

    private DirectoryQuery(List<LabelMatcher> matchers, List<LineFilter> filters) {
        this.matchers = List.copyOf(matchers);
        this.filters = List.copyOf(filters);
    }

    public static DirectoryQuery parse(String query) {
        if (query == null || query.isBlank()) {
            throw Errors.invalid("query is required. " + SUPPORTED);
        }
        var parser = new Parser(query.strip());
        return parser.parse();
    }

    public List<LabelMatcher> matchers() {
        return matchers;
    }

    public List<LineFilter> filters() {
        return filters;
    }

    public boolean matchesLabels(Map<String, String> labels) {
        for (LabelMatcher matcher : matchers) {
            if (!matcher.matches(labels.getOrDefault(matcher.label(), ""))) return false;
        }
        return true;
    }

    public boolean matchesLine(String line) {
        for (LineFilter filter : filters) {
            if (!filter.matches(line)) return false;
        }
        return true;
    }

    public enum Op {
        EQ, NEQ, RE, NRE
    }

    public record LabelMatcher(String label, Op op, String value, Pattern pattern) {
        boolean matches(String actual) {
            return switch (op) {
                case EQ -> actual.equals(value);
                case NEQ -> !actual.equals(value);
                case RE -> pattern.matcher(actual).matches();
                case NRE -> !pattern.matcher(actual).matches();
            };
        }
    }

    public record LineFilter(Op op, String value, Pattern pattern) {
        boolean matches(String line) {
            return switch (op) {
                case EQ -> line.contains(value);
                case NEQ -> !line.contains(value);
                case RE -> pattern.matcher(line).find();
                case NRE -> !pattern.matcher(line).find();
            };
        }
    }

    private static final class Parser {
        private final String input;
        private int pos;

        Parser(String input) {
            this.input = input;
        }

        DirectoryQuery parse() {
            skipWhitespace();
            if (!consume('{')) {
                throw Errors.invalid("A directory log query must start with a stream selector. " + SUPPORTED);
            }
            var matchers = new ArrayList<LabelMatcher>();
            skipWhitespace();
            if (peek() == '}') {
                throw Errors.invalid("Stream selector cannot be empty, e.g. {file=\"DefaultServer.log\"}.");
            }
            while (true) {
                skipWhitespace();
                String label = readLabelName();
                if (!label.equals("file")) {
                    throw Errors.invalid("Directory selectors support only the file label. "
                            + "Use a line filter to search log text.");
                }
                skipWhitespace();
                Op op = readSelectorOp();
                skipWhitespace();
                String value = readStringLiteral();
                Pattern regex = (op == Op.RE || op == Op.NRE) ? compileRegex(value) : null;
                matchers.add(new LabelMatcher(label, op, value, regex));
                skipWhitespace();
                if (consume(',')) {
                    skipWhitespace();
                    if (consume('}')) break;
                    continue;
                }
                if (consume('}')) break;
                throw Errors.invalid("Expected ',' or '}' in stream selector. " + SUPPORTED);
            }
            var filters = new ArrayList<LineFilter>();
            while (true) {
                skipWhitespace();
                if (pos >= input.length()) break;
                Op op = readFilterOp();
                skipWhitespace();
                String value = readStringLiteral();
                Pattern regex = (op == Op.RE || op == Op.NRE) ? compileRegex(value) : null;
                filters.add(new LineFilter(op, value, regex));
            }
            return new DirectoryQuery(matchers, filters);
        }

        private String readLabelName() {
            int start = pos;
            if (pos < input.length() && isLabelStart(input.charAt(pos))) {
                pos++;
                while (pos < input.length() && isLabelPart(input.charAt(pos))) pos++;
            }
            if (pos == start) {
                throw Errors.invalid("Expected a label name in stream selector. " + SUPPORTED);
            }
            return input.substring(start, pos);
        }

        private Op readSelectorOp() {
            if (consume("=~")) return Op.RE;
            if (consume("!~")) return Op.NRE;
            if (consume("!=")) return Op.NEQ;
            if (consume('=')) return Op.EQ;
            throw Errors.invalid("Expected label matcher operator (=, !=, =~, !~). " + SUPPORTED);
        }

        private Op readFilterOp() {
            if (consume("|=")) return Op.EQ;
            if (consume("|~")) return Op.RE;
            if (consume("!=")) return Op.NEQ;
            if (consume("!~")) return Op.NRE;
            throw Errors.invalid("Unsupported pipeline stage in directory query. " + SUPPORTED);
        }

        private String readStringLiteral() {
            if (pos >= input.length()) {
                throw Errors.invalid("Expected a quoted string in query. " + SUPPORTED);
            }
            char quote = input.charAt(pos);
            if (quote == '`') {
                pos++;
                int end = input.indexOf('`', pos);
                if (end < 0) throw Errors.invalid("Unterminated backtick string in query.");
                String value = input.substring(pos, end);
                pos = end + 1;
                return value;
            }
            if (quote != '"') {
                throw Errors.invalid("Expected a double-quoted or backtick string in query. " + SUPPORTED);
            }
            pos++;
            var sb = new StringBuilder();
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= input.length()) throw Errors.invalid("Unterminated escape sequence in query.");
                    char escaped = input.charAt(pos++);
                    switch (escaped) {
                        case '"', '\\' -> sb.append(escaped);
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        default -> sb.append('\\').append(escaped);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw Errors.invalid("Unterminated string literal in query.");
        }

        private Pattern compileRegex(String value) {
            try {
                return Pattern.compile(value);
            } catch (PatternSyntaxException e) {
                throw Errors.invalid("Invalid regular expression in query: " + e.getDescription());
            }
        }

        private void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) pos++;
        }

        private char peek() {
            return pos < input.length() ? input.charAt(pos) : '\0';
        }

        private boolean consume(char expected) {
            if (pos < input.length() && input.charAt(pos) == expected) {
                pos++;
                return true;
            }
            return false;
        }

        private boolean consume(String expected) {
            if (input.startsWith(expected, pos)) {
                pos += expected.length();
                return true;
            }
            return false;
        }

        private static boolean isLabelStart(char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
        }

        private static boolean isLabelPart(char c) {
            return isLabelStart(c) || (c >= '0' && c <= '9');
        }
    }
}
