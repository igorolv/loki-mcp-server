package ru.it_spectrum.ai.loki.mcp.jdbc;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Parses and evaluates the supported LogQL subset for JDBC connections:
 * a stream selector {@code {}} or {@code {label="value", ...}} over configured labels
 * ({@code =}, {@code !=}, {@code =~}, {@code !~}) and optional line filters ({@code |=}, {@code !=}, {@code |~}, {@code !~}).
 */
public final class JdbcQuery {
    private static final String SUPPORTED = "JDBC connections support a stream selector over configured labels "
            + "(with =, !=, =~, !~, or empty {}) and optional line filters (|=, !=, |~, !~). "
            + "Parsers (| json, | logfmt, | regexp), line_format, 'or' and metric queries are not supported.";

    private final List<LabelMatcher> matchers;
    private final List<LineFilter> filters;

    private JdbcQuery(List<LabelMatcher> matchers, List<LineFilter> filters) {
        this.matchers = List.copyOf(matchers);
        this.filters = List.copyOf(filters);
    }

    public static JdbcQuery parse(String query, List<String> allowedLabels) {
        if (query == null || query.isBlank()) {
            throw Errors.invalid("query is required. " + SUPPORTED);
        }
        return new Parser(query.strip(), allowedLabels, true).parse();
    }

    public static JdbcQuery parseSelector(String selector, List<String> allowedLabels) {
        if (selector == null || selector.isBlank()) {
            throw Errors.invalid("match must be a non-empty LogQL stream selector, e.g. {service=\"api\"}.");
        }
        JdbcQuery parsed = new Parser(selector.strip(), allowedLabels, false).parse();
        if (parsed.matchers().isEmpty()) {
            throw Errors.invalid("match must be a non-empty LogQL stream selector.");
        }
        return parsed;
    }

    public List<LabelMatcher> matchers() {
        return matchers;
    }

    public List<LineFilter> filters() {
        return filters;
    }

    public boolean hasJavaLabelFilters() {
        for (LabelMatcher matcher : matchers) {
            if (matcher.op() == Op.RE || matcher.op() == Op.NRE) return true;
        }
        return false;
    }

    public boolean hasJavaLineFilters() {
        for (LineFilter filter : filters) {
            if (filter.op() == Op.RE || filter.op() == Op.NRE) return true;
        }
        return false;
    }

    public boolean hasJavaFilters() {
        return hasJavaLabelFilters() || hasJavaLineFilters();
    }

    public boolean matchesJavaLabels(Map<String, String> labels) {
        for (LabelMatcher matcher : matchers) {
            if (matcher.op() == Op.RE || matcher.op() == Op.NRE) {
                if (!matcher.matches(labels.getOrDefault(matcher.label(), ""))) return false;
            }
        }
        return true;
    }

    public boolean matchesJavaLine(String line) {
        for (LineFilter filter : filters) {
            if (filter.op() == Op.RE || filter.op() == Op.NRE) {
                if (!filter.matches(line)) return false;
            }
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
        private final List<String> allowedLabels;
        private final Set<String> allowedSet;
        private final boolean allowLineFilters;
        private int pos;

        Parser(String input, List<String> allowedLabels, boolean allowLineFilters) {
            this.input = input;
            this.allowedLabels = allowedLabels;
            this.allowedSet = Set.copyOf(allowedLabels);
            this.allowLineFilters = allowLineFilters;
        }

        JdbcQuery parse() {
            skipWhitespace();
            if (!consume('{')) {
                throw Errors.invalid("A JDBC log query must start with a stream selector. " + SUPPORTED);
            }
            var matchers = new ArrayList<LabelMatcher>();
            skipWhitespace();
            if (!consume('}')) {
                while (true) {
                    skipWhitespace();
                    String label = readLabelName();
                    if (!allowedSet.contains(label)) {
                        String available = allowedLabels.isEmpty()
                                ? "This connection defines no labels; use {} with line filters."
                                : "Available labels: " + String.join(", ", allowedLabels) + ".";
                        throw Errors.invalid("Unknown label \"" + label + "\". " + available);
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
            }
            var filters = new ArrayList<LineFilter>();
            while (true) {
                skipWhitespace();
                if (pos >= input.length()) break;
                if (!allowLineFilters) {
                    throw Errors.invalid("match must be a stream selector only; no line filters.");
                }
                Op op = readFilterOp();
                skipWhitespace();
                String value = readStringLiteral();
                Pattern regex = (op == Op.RE || op == Op.NRE) ? compileRegex(value) : null;
                filters.add(new LineFilter(op, value, regex));
            }
            return new JdbcQuery(matchers, filters);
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
            if (consume("!=")) return Op.NEQ;
            if (consume("|~")) return Op.RE;
            if (consume("!~")) return Op.NRE;
            throw Errors.invalid("Unsupported LogQL stage near \"" + preview() + "\". " + SUPPORTED);
        }

        private String readStringLiteral() {
            if (pos >= input.length()) {
                throw Errors.invalid("Expected a quoted string literal. " + SUPPORTED);
            }
            char quote = input.charAt(pos);
            if (quote == '`') {
                pos++;
                int start = pos;
                int close = input.indexOf('`', pos);
                if (close < 0) throw Errors.invalid("Unterminated backtick string literal.");
                pos = close + 1;
                return input.substring(start, close);
            }
            if (quote != '"') {
                throw Errors.invalid("Expected '\"' or '`' string literal near \"" + preview() + "\".");
            }
            pos++;
            var sb = new StringBuilder();
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= input.length()) throw Errors.invalid("Unterminated escape in string literal.");
                    char esc = input.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        default -> {
                            sb.append('\\');
                            sb.append(esc);
                        }
                    }
                } else {
                    sb.append(c);
                }
            }
            throw Errors.invalid("Unterminated string literal.");
        }

        private static Pattern compileRegex(String value) {
            try {
                return Pattern.compile(value);
            } catch (PatternSyntaxException e) {
                throw Errors.invalid("Invalid regular expression in query: " + e.getDescription());
            }
        }

        private String preview() {
            int end = Math.min(input.length(), pos + 20);
            return input.substring(pos, end);
        }

        private void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) pos++;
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
