package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recognises the first line of a log record in a file and extracts its timestamp.
 */
public record RecordRule(Pattern startPattern, TimestampType timestampType, String timestampGroup,
                         DateTimeFormatter timestampFormatter) {
    public enum TimestampType {
        EPOCH_MILLIS, ISO_OFFSET, PATTERN, NCSA
    }

    private static final Pattern NCSA = Pattern.compile(
            "^(\\d{1,2})/([^/]+)/(\\d{4}):(\\d{2}):(\\d{2}):(\\d{2})(?: ([+-]\\d{2}:?\\d{2}))?$");
    private static final Map<String, Integer> NCSA_MONTHS = Map.ofEntries(
            Map.entry("jan", 1), Map.entry("january", 1), Map.entry("янв", 1), Map.entry("январь", 1),
            Map.entry("feb", 2), Map.entry("february", 2), Map.entry("фев", 2), Map.entry("февр", 2),
            Map.entry("февраль", 2),
            Map.entry("mar", 3), Map.entry("march", 3), Map.entry("мар", 3), Map.entry("март", 3),
            Map.entry("apr", 4), Map.entry("april", 4), Map.entry("апр", 4), Map.entry("апрель", 4),
            Map.entry("may", 5), Map.entry("май", 5), Map.entry("мая", 5),
            Map.entry("jun", 6), Map.entry("june", 6), Map.entry("июн", 6), Map.entry("июнь", 6),
            Map.entry("jul", 7), Map.entry("july", 7), Map.entry("июл", 7), Map.entry("июль", 7),
            Map.entry("aug", 8), Map.entry("august", 8), Map.entry("авг", 8), Map.entry("август", 8),
            Map.entry("sep", 9), Map.entry("sept", 9), Map.entry("september", 9), Map.entry("сен", 9),
            Map.entry("сент", 9), Map.entry("сентябрь", 9),
            Map.entry("oct", 10), Map.entry("october", 10), Map.entry("окт", 10), Map.entry("октябрь", 10),
            Map.entry("nov", 11), Map.entry("november", 11), Map.entry("ноя", 11), Map.entry("нояб", 11),
            Map.entry("ноябрь", 11),
            Map.entry("dec", 12), Map.entry("december", 12), Map.entry("дек", 12), Map.entry("декабрь", 12));

    public RecordRule {
        if (startPattern == null || timestampType == null || timestampGroup == null || timestampGroup.isBlank()
                || !startPattern.namedGroups().containsKey(timestampGroup)) {
            throw Errors.configuration();
        }
        if ((timestampType == TimestampType.PATTERN) != (timestampFormatter != null)) {
            throw Errors.configuration();
        }
    }

    /**
     * Returns the parsed event instant when {@code line} starts a record matching this rule, or {@code null} otherwise.
     */
    public Instant matchTimestamp(String line, ZoneId zone) {
        Matcher matcher = startPattern.matcher(line);
        if (!matcher.find()) return null;
        String raw = matcher.group(timestampGroup);
        if (raw == null || raw.isBlank()) return null;
        return parseTimestamp(raw.strip(), zone);
    }

    private Instant parseTimestamp(String raw, ZoneId zone) {
        try {
            return switch (timestampType) {
                case EPOCH_MILLIS -> Instant.ofEpochMilli(Long.parseLong(raw));
                case ISO_OFFSET -> OffsetDateTime.parse(raw).toInstant();
                case PATTERN -> {
                    TemporalAccessor parsed = timestampFormatter.parseBest(raw,
                            OffsetDateTime::from, ZonedDateTime::from, LocalDateTime::from);
                    if (parsed instanceof OffsetDateTime offset) yield offset.toInstant();
                    if (parsed instanceof ZonedDateTime zoned) yield zoned.toInstant();
                    yield ((LocalDateTime) parsed).atZone(zone).toInstant();
                }
                case NCSA -> parseNcsa(raw, zone);
            };
        } catch (NumberFormatException | DateTimeException ignored) {
            return null;
        }
    }

    /**
     * Parses an NCSA/WebLogic access-log timestamp such as {@code 19/июн/2026:09:28:55 +0300}. Java's Russian
     * short-month names include a trailing period, while these logs omit it, so the month is resolved explicitly.
     */
    private static Instant parseNcsa(String raw, ZoneId zone) {
        Matcher matcher = NCSA.matcher(raw);
        if (!matcher.matches()) return null;
        String monthText = matcher.group(2).toLowerCase(Locale.ROOT);
        if (monthText.endsWith(".")) monthText = monthText.substring(0, monthText.length() - 1);
        Integer month = NCSA_MONTHS.get(monthText);
        if (month == null) return null;
        LocalDateTime local = LocalDateTime.of(Integer.parseInt(matcher.group(3)), month,
                Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(4)),
                Integer.parseInt(matcher.group(5)), Integer.parseInt(matcher.group(6)));
        String offset = matcher.group(7);
        if (offset == null) return local.atZone(zone).toInstant();
        String normalized = offset.length() == 5
                ? offset.substring(0, 3) + ":" + offset.substring(3)
                : offset;
        return local.atOffset(ZoneOffset.of(normalized)).toInstant();
    }
}
