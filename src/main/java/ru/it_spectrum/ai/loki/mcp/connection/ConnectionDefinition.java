package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;
import ru.it_spectrum.ai.loki.mcp.parser.JsonFormat;
import ru.it_spectrum.ai.loki.mcp.parser.LineFormat;

import java.net.URI;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One isolated connection (Loki HTTP or local directory). The hint explains the stand's selectors; formats only affect
 * local rendering. {@code exportFormat} is an optional default template for {@code exportLogs}; it is operator
 * configuration and is not shown by listConnections.
 */
public record ConnectionDefinition(String name, String description, String hint, ConnectionSource source,
                                   ZoneId timezone, ConnectionLimits limits, List<String> serviceLabels,
                                   List<LineFormat> formats, List<JsonFormat> jsonFormats, Pattern framePattern,
                                   String exportFormat) {
    public static final List<String> DEFAULT_SERVICE_LABELS = List.of("service_name", "service", "app", "container", "job");
    public static final int MAX_FORMATS = 32;
    public static final int MAX_JSON_FORMATS = 32;

    public ConnectionDefinition(String name, String description, URI url, ConnectionAuth auth,
                                String tenant, ZoneId timezone, ConnectionLimits limits) {
        this(name, description, null, new LokiSource(url, auth, tenant), timezone, limits, DEFAULT_SERVICE_LABELS,
                List.of(), List.of(), null, null);
    }

    public ConnectionDefinition(String name, String description, String hint, URI url, ConnectionAuth auth,
                                String tenant, ZoneId timezone, ConnectionLimits limits, List<String> serviceLabels) {
        this(name, description, hint, new LokiSource(url, auth, tenant), timezone, limits, serviceLabels,
                List.of(), List.of(), null, null);
    }

    public ConnectionDefinition(String name, String description, String hint, URI url, ConnectionAuth auth,
                                String tenant, ZoneId timezone, ConnectionLimits limits, List<String> serviceLabels,
                                List<LineFormat> formats) {
        this(name, description, hint, new LokiSource(url, auth, tenant), timezone, limits, serviceLabels,
                formats, List.of(), null, null);
    }

    public ConnectionDefinition(String name, String description, String hint, URI url, ConnectionAuth auth,
                                String tenant, ZoneId timezone, ConnectionLimits limits, List<String> serviceLabels,
                                List<LineFormat> formats, Pattern framePattern) {
        this(name, description, hint, new LokiSource(url, auth, tenant), timezone, limits, serviceLabels,
                formats, List.of(), framePattern, null);
    }

    public ConnectionDefinition(String name, String description, String hint, URI url, ConnectionAuth auth,
                                String tenant, ZoneId timezone, ConnectionLimits limits, List<String> serviceLabels,
                                List<LineFormat> formats, List<JsonFormat> jsonFormats, Pattern framePattern,
                                String exportFormat) {
        this(name, description, hint, new LokiSource(url, auth, tenant), timezone, limits, serviceLabels,
                formats, jsonFormats, framePattern, exportFormat);
    }

    public ConnectionDefinition {
        if (!validName(name) || (description != null && description.length() > 512)
                || (hint != null && hint.length() > 1024)
                || source == null || timezone == null || limits == null
                || serviceLabels == null || serviceLabels.isEmpty()
                || serviceLabels.stream().anyMatch(l -> l == null || !l.matches("[a-zA-Z_][a-zA-Z0-9_]*"))
                || formats == null || formats.size() > MAX_FORMATS || formats.stream().anyMatch(Objects::isNull)
                || formats.stream().map(LineFormat::id).distinct().count() != formats.size()
                || jsonFormats == null || jsonFormats.size() > MAX_JSON_FORMATS
                || jsonFormats.stream().anyMatch(Objects::isNull)
                || jsonFormats.stream().map(JsonFormat::id).distinct().count() != jsonFormats.size()) {
            throw Errors.configuration();
        }
        serviceLabels = List.copyOf(serviceLabels);
        formats = List.copyOf(formats);
        jsonFormats = List.copyOf(jsonFormats);
    }

    public URI url() {
        return source instanceof LokiSource loki ? loki.url() : null;
    }

    public ConnectionAuth auth() {
        return source instanceof LokiSource loki ? loki.auth() : ConnectionAuth.NONE;
    }

    public String tenant() {
        return source instanceof LokiSource loki ? loki.tenant() : null;
    }

    public static boolean validName(String name) {
        return name != null && name.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    }

    @Override
    public String toString() {
        return "ConnectionDefinition[redacted]";
    }
}
