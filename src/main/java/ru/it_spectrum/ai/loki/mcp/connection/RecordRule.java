package ru.it_spectrum.ai.loki.mcp.connection;

import ru.it_spectrum.ai.loki.mcp.error.Errors;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recognises the first line of a log record in a file and extracts its timestamp.
 */
public record RecordRule(Pattern startPattern, TimestampType timestampType, String timestampGroup,
                         DateTimeFormatter timestampFormatter) {
    public enum TimestampType {
        EPOCH_MILLIS, ISO_OFFSET, PATTERN
    }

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
            };
        } catch (NumberFormatException | DateTimeException ignored) {
            return null;
        }
    }
}
