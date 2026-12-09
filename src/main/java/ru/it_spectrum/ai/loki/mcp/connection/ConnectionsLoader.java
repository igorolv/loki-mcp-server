package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.parser.JsonFormat;
import ru.it_spectrum.ai.loki.mcp.parser.LineFormat;
import ru.it_spectrum.ai.loki.mcp.error.Errors;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

public final class ConnectionsLoader {
    private static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final int MAX_SSH_TARGETS = 64;
    private static final int MAX_JDBC_TARGETS = 64;
    private static final int MAX_PATTERN_CHARS = 1000;
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private ConnectionsLoader() {
    }

    public static Config loadConfig(Path path, UnaryOperator<String> environment) {
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            if (bytes.length > MAX_FILE_BYTES) throw Errors.configuration();
            FileConfig config = MAPPER.readValue(bytes, FileConfig.class);
            if (config == null || config.connections() == null || config.connections().isEmpty()) {
                throw Errors.configuration();
            }
            var definitions = new ArrayList<ConnectionDefinition>();
            var loaded = new HashMap<Path, ParserFormats>();
            Map<String, SshTarget> sshTargets = loadSshTargets(path, config.sshTargets(), environment);
            Map<String, JdbcTarget> jdbcTargets = loadJdbcTargets(config.jdbcTargets(), environment);
            for (var pair : config.connections().entrySet()) {
                Entry entry = pair.getValue();
                if (entry == null) throw Errors.configuration();
                ConnectionSource source = loadSource(path, entry, sshTargets, jdbcTargets, environment);
                ParserFormats formats = entry.formatFile() == null ? new ParserFormats(List.of(), List.of(), null)
                        : loaded.computeIfAbsent(resolvePath(path, resolve(entry.formatFile(), environment)),
                        ConnectionsLoader::loadFormatFile);
                Limits l = entry.limits() == null ? new Limits(null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null) : entry.limits();
                ConnectionLimits d = ConnectionLimits.DEFAULTS;
                var limits = new ConnectionLimits(or(l.connectTimeoutMs(), d.connectTimeoutMs()),
                        or(l.requestTimeoutMs(), d.requestTimeoutMs()), or(l.maxHttpResponseBytes(), d.maxHttpResponseBytes()),
                        or(l.maxResponseBytes(), d.maxResponseBytes()), or(l.maxEntries(), d.maxEntries()),
                        l.maxIntervalSeconds() == null ? d.maxIntervalSeconds() : l.maxIntervalSeconds(),
                        or(l.maxExportLines(), d.maxExportLines()),
                        l.maxExportBytes() == null ? d.maxExportBytes() : l.maxExportBytes(),
                        l.maxCountIntervalSeconds() == null ? d.maxCountIntervalSeconds() : l.maxCountIntervalSeconds(),
                        l.maxTimeCountIntervalSeconds() == null ? d.maxTimeCountIntervalSeconds() : l.maxTimeCountIntervalSeconds(),
                        l.maxDiscoveryIntervalSeconds() == null ? d.maxDiscoveryIntervalSeconds() : l.maxDiscoveryIntervalSeconds(),
                        l.maxSeriesIntervalSeconds() == null ? d.maxSeriesIntervalSeconds() : l.maxSeriesIntervalSeconds(),
                        or(l.maxExportDurationMs(), d.maxExportDurationMs()),
                        l.maxScanBytes() == null ? d.maxScanBytes() : l.maxScanBytes(),
                        or(l.maxEventBytes(), d.maxEventBytes()),
                        or(l.maxScanRows(), d.maxScanRows()));
                definitions.add(new ConnectionDefinition(pair.getKey(), entry.description(), entry.hint(),
                        source, ZoneId.of(entry.timezone() == null ? "UTC" : entry.timezone()), limits,
                        entry.serviceLabels() == null ? ConnectionDefinition.DEFAULT_SERVICE_LABELS : entry.serviceLabels(),
                        formats.formats(), formats.jsonFormats(), formats.framePattern(),
                        template(entry.exportFormat())));
            }
            return new Config(List.copyOf(definitions), exportRoots(path, config.exportRoots(), environment));
        } catch (Exception ignored) {
            // Parser and filesystem errors can quote credentials or URLs; keep them out of diagnostics.
            throw Errors.configuration();
        }
    }

    public static List<LineFormat> loadFormats(Path path) {
        return loadFormatFile(path).formats();
    }

    public static List<JsonFormat> loadJsonFormats(Path path) {
        return loadFormatFile(path).jsonFormats();
    }

    private static ParserFormats loadFormatFile(Path path) {
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            if (bytes.length > MAX_FILE_BYTES) throw Errors.configuration();
            FormatConfig file = MAPPER.readValue(bytes, FormatConfig.class);
            if (file == null) throw Errors.configuration();
            var formats = new ArrayList<LineFormat>();
            if (file.formats() != null) {
                for (Format entry : file.formats()) {
                    if (entry == null) throw Errors.configuration();
                    formats.add(new LineFormat(entry.id(), compile(entry.pattern())));
                }
            }
            var jsonFormats = new ArrayList<JsonFormat>();
            if (file.jsonFormats() != null) {
                for (JsonFormatEntry entry : file.jsonFormats()) {
                    if (entry == null) throw Errors.configuration();
                    jsonFormats.add(new JsonFormat(entry.id(),
                            entry.requiredFields() == null ? List.of() : entry.requiredFields(),
                            entry.fieldEquals() == null ? Map.of() : entry.fieldEquals(),
                            entry.fields() == null ? Map.of() : entry.fields()));
                }
            }
            if (jsonFormats.size() > ConnectionDefinition.MAX_JSON_FORMATS
                    || jsonFormats.stream().map(JsonFormat::id).distinct().count() != jsonFormats.size()) {
                throw Errors.configuration();
            }
            return new ParserFormats(List.copyOf(formats), List.copyOf(jsonFormats),
                    file.framePattern() == null ? null : compile(file.framePattern()));
        } catch (Exception ignored) {
            throw Errors.configuration();
        }
    }

    private static Pattern compile(String regex) {
        if (regex == null || regex.isBlank() || regex.length() > MAX_PATTERN_CHARS) throw Errors.configuration();
        try {
            return Pattern.compile(regex);
        } catch (RuntimeException ignored) {
            throw Errors.configuration();
        }
    }

    private static List<Path> exportRoots(Path connections, List<String> roots, UnaryOperator<String> environment) {
        if (roots == null) return List.of();
        if (roots.isEmpty() || roots.size() > ExportRoots.MAX_ROOTS) throw Errors.configuration();
        var paths = new ArrayList<Path>();
        for (String root : roots) {
            if (root == null || root.isBlank()) throw Errors.configuration();
            paths.add(resolvePath(connections, resolve(root, environment)));
        }
        return List.copyOf(paths);
    }

    private static Path resolvePath(Path connections, String value) {
        Path path = Path.of(value);
        if (path.isAbsolute()) return path.normalize();
        Path directory = connections.toAbsolutePath().getParent();
        return (directory == null ? path : directory.resolve(path)).normalize();
    }

    private static int or(Integer value, int fallback) {
        return value == null ? fallback : value;
    }

    private static String resolve(String value, UnaryOperator<String> environment) {
        if (value == null) return null;
        var matcher = PLACEHOLDER.matcher(value);
        StringBuilder result = new StringBuilder();
        int end = 0;
        while (matcher.find()) {
            String replacement = environment.apply(matcher.group(1));
            if (replacement == null) throw Errors.configuration();
            result.append(value, end, matcher.start()).append(replacement);
            end = matcher.end();
        }
        result.append(value, end, value.length());
        if (result.indexOf("${") >= 0) throw Errors.configuration();
        return result.toString();
    }

    /**
     * The default export template is literal operator configuration, not environment-substituted; blank means raw.
     */
    private static String template(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static Map<String, SshTarget> loadSshTargets(Path connectionsPath, Map<String, SshTargetEntry> entries,
                                                         UnaryOperator<String> environment) {
        if (entries == null) return Map.of();
        if (entries.isEmpty() || entries.size() > MAX_SSH_TARGETS) throw Errors.configuration();
        var targets = new HashMap<String, SshTarget>();
        for (var pair : entries.entrySet()) {
            SshTargetEntry entry = pair.getValue();
            if (!ConnectionDefinition.validName(pair.getKey()) || entry == null || entry.host() == null
                    || entry.user() == null || entry.password() == null
                    || (entry.knownHosts() != null && entry.knownHosts().isBlank())) {
                throw Errors.configuration();
            }
            HostKeyPolicy policy = parseHostKeyPolicy(entry.hostKeyPolicy());
            Path knownHosts = null;
            String hostKey = null;
            if (policy != HostKeyPolicy.NONE) {
                if (entry.knownHosts() == null && policy == HostKeyPolicy.TOFU) {
                    knownHosts = resolvePath(connectionsPath, "known_hosts");
                } else if (entry.knownHosts() != null) {
                    knownHosts = resolvePath(connectionsPath, resolve(entry.knownHosts(), environment));
                }
                hostKey = resolve(entry.hostKey(), environment);
            }
            targets.put(pair.getKey(), new SshTarget(resolve(entry.host(), environment),
                    entry.port() == null ? SshTarget.DEFAULT_PORT : entry.port(),
                    resolve(entry.user(), environment), resolve(entry.password(), environment), policy, knownHosts,
                    hostKey));
        }
        return Map.copyOf(targets);
    }

    private static HostKeyPolicy parseHostKeyPolicy(String value) {
        if (value == null) return HostKeyPolicy.TOFU;
        return switch (value) {
            case "strict" -> HostKeyPolicy.STRICT;
            case "tofu", "accept-new" -> HostKeyPolicy.TOFU;
            case "none" -> HostKeyPolicy.NONE;
            default -> throw Errors.configuration();
        };
    }

    private static Map<String, JdbcTarget> loadJdbcTargets(Map<String, JdbcTargetEntry> entries,
                                                           UnaryOperator<String> environment) {
        if (entries == null) return Map.of();
        if (entries.isEmpty() || entries.size() > MAX_JDBC_TARGETS) throw Errors.configuration();
        var targets = new HashMap<String, JdbcTarget>();
        for (var pair : entries.entrySet()) {
            JdbcTargetEntry entry = pair.getValue();
            if (!ConnectionDefinition.validName(pair.getKey()) || entry == null || entry.url() == null
                    || entry.user() == null || entry.password() == null) {
                throw Errors.configuration();
            }
            String url = resolve(entry.url(), environment);
            JdbcDialect dialect = parseJdbcDialect(entry.dialect(), url);
            targets.put(pair.getKey(), new JdbcTarget(url, resolve(entry.user(), environment),
                    resolve(entry.password(), environment), dialect));
        }
        return Map.copyOf(targets);
    }

    private static JdbcDialect parseJdbcDialect(String value, String url) {
        if (value == null) {
            JdbcDialect inferred = JdbcDialect.fromUrl(url);
            if (inferred == null) throw Errors.configuration();
            return inferred;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "oracle" -> JdbcDialect.ORACLE;
            case "postgresql", "postgres" -> JdbcDialect.POSTGRESQL;
            default -> throw Errors.configuration();
        };
    }

    private static ConnectionSource loadSource(Path connectionsPath, Entry entry, Map<String, SshTarget> sshTargets,
                                               Map<String, JdbcTarget> jdbcTargets,
                                               UnaryOperator<String> environment) {
        String type = entry.type() == null ? "loki" : entry.type();
        boolean hasJdbcFields = entry.jdbc() != null || entry.sql() != null || entry.timestamp() != null
                || entry.id() != null || entry.labels() != null || entry.fields() != null || entry.line() != null;
        if ("loki".equals(type)) {
            if (entry.directory() != null || entry.files() != null || entry.ssh() != null || hasJdbcFields) {
                throw Errors.configuration();
            }
            Auth a = entry.auth();
            ConnectionAuth auth = a == null ? ConnectionAuth.NONE : new ConnectionAuth(a.type(),
                    resolve(a.username(), environment), resolve(a.password(), environment), resolve(a.token(), environment));
            return new LokiSource(URI.create(resolve(entry.url(), environment)), auth,
                    resolve(entry.tenant(), environment));
        }
        if ("directory".equals(type)) {
            if (entry.url() != null || entry.auth() != null || entry.tenant() != null || hasJdbcFields) {
                throw Errors.configuration();
            }
            if (entry.directory() == null || entry.directory().isBlank() || entry.files() == null) {
                throw Errors.configuration();
            }
            String directory = resolve(entry.directory(), environment);
            DirectoryLocation location;
            if (entry.ssh() == null) {
                location = new LocalDirectory(resolvePath(connectionsPath, directory));
            } else {
                if (entry.ssh().isBlank()) throw Errors.configuration();
                SshTarget target = sshTargets.get(entry.ssh());
                if (target == null) throw Errors.configuration();
                location = new SshDirectory(target, directory);
            }
            var fileRules = new ArrayList<DirectoryFileRule>();
            for (FileRuleEntry file : entry.files()) {
                if (file == null || file.records() == null) throw Errors.configuration();
                Charset charset = file.charset() == null ? StandardCharsets.UTF_8 : Charset.forName(file.charset());
                var records = new ArrayList<RecordRule>();
                for (RecordRuleEntry record : file.records()) {
                    if (record == null) throw Errors.configuration();
                    RecordRule.TimestampType tsType = parseTimestampType(record.timestampType());
                    DateTimeFormatter formatter = tsType == RecordRule.TimestampType.PATTERN
                            ? compileFormatter(record.timestampPattern())
                            : null;
                    if (tsType != RecordRule.TimestampType.PATTERN && record.timestampPattern() != null) {
                        throw Errors.configuration();
                    }
                    records.add(new RecordRule(compile(record.startPattern()), tsType,
                            record.timestampGroup(), formatter));
                }
                fileRules.add(new DirectoryFileRule(file.glob(), charset, records));
            }
            return new DirectorySource(location, fileRules);
        }
        if ("jdbc".equals(type)) {
            if (entry.url() != null || entry.auth() != null || entry.tenant() != null
                    || entry.directory() != null || entry.files() != null || entry.ssh() != null) {
                throw Errors.configuration();
            }
            if (entry.jdbc() == null || entry.jdbc().isBlank()) throw Errors.configuration();
            JdbcTarget target = jdbcTargets.get(entry.jdbc());
            if (target == null) throw Errors.configuration();
            String sql = parseSql(entry.sql());
            return new JdbcSource(target, sql, entry.timestamp(), entry.id(),
                    entry.labels(), entry.fields(), entry.line());
        }
        throw Errors.configuration();
    }

    private static String parseSql(JsonNode node) {
        if (node == null || node.isNull()) throw Errors.configuration();
        if (node.isString()) return node.asString();
        if (node.isArray() && !node.isEmpty()) {
            var lines = new ArrayList<String>(node.size());
            for (JsonNode item : node) {
                if (item == null || !item.isString()) throw Errors.configuration();
                lines.add(item.asString());
            }
            return String.join("\n", lines);
        }
        throw Errors.configuration();
    }

    private static RecordRule.TimestampType parseTimestampType(String value) {
        if (value == null) throw Errors.configuration();
        return switch (value) {
            case "epochMillis" -> RecordRule.TimestampType.EPOCH_MILLIS;
            case "isoOffset" -> RecordRule.TimestampType.ISO_OFFSET;
            case "pattern" -> RecordRule.TimestampType.PATTERN;
            case "ncsa" -> RecordRule.TimestampType.NCSA;
            default -> throw Errors.configuration();
        };
    }

    private static DateTimeFormatter compileFormatter(String pattern) {
        if (pattern == null || pattern.isBlank() || pattern.length() > 128) throw Errors.configuration();
        return DateTimeFormatter.ofPattern(pattern, Locale.ROOT);
    }

    public record Config(List<ConnectionDefinition> connections, List<Path> exportRoots) {
    }

    private record FileConfig(Map<String, Entry> connections, Map<String, SshTargetEntry> sshTargets,
                              Map<String, JdbcTargetEntry> jdbcTargets, List<String> exportRoots) {
    }

    private record Entry(String type, String description, String hint, String url, Auth auth, String tenant,
                         String directory, String ssh, List<FileRuleEntry> files,
                         String jdbc, JsonNode sql, String timestamp, String id,
                         List<String> labels, List<String> fields, String line,
                         String timezone, Limits limits,
                         List<String> serviceLabels, String formatFile, String exportFormat) {
    }

    private record SshTargetEntry(String host, Integer port, String user, String password, String hostKeyPolicy,
                                  String knownHosts, String hostKey) {
    }

    private record JdbcTargetEntry(String url, String user, String password, String dialect) {
    }

    private record FileRuleEntry(String glob, String charset, List<RecordRuleEntry> records) {
    }

    private record RecordRuleEntry(String startPattern, String timestampType, String timestampGroup,
                                   String timestampPattern) {
    }

    private record ParserFormats(List<LineFormat> formats, List<JsonFormat> jsonFormats, Pattern framePattern) {
    }

    private record FormatConfig(List<Format> formats, List<JsonFormatEntry> jsonFormats, String framePattern) {
    }

    private record Format(String id, String pattern) {
    }

    private record JsonFormatEntry(String id, List<String> requiredFields, Map<String, String> fieldEquals,
                                   Map<String, List<String>> fields) {
    }

    private record Auth(ConnectionAuth.Type type, String username, String password, String token) {
    }

    private record Limits(Integer connectTimeoutMs, Integer requestTimeoutMs, Integer maxHttpResponseBytes,
                          Integer maxResponseBytes, Integer maxEntries, Long maxIntervalSeconds,
                          Integer maxExportLines, Long maxExportBytes,
                          Long maxCountIntervalSeconds, Long maxTimeCountIntervalSeconds,
                          Long maxDiscoveryIntervalSeconds, Long maxSeriesIntervalSeconds,
                          Integer maxExportDurationMs, Long maxScanBytes, Integer maxEventBytes,
                          Integer maxScanRows) {
    }
}
