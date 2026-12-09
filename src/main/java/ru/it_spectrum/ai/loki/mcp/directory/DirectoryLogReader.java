package ru.it_spectrum.ai.loki.mcp.directory;

import ru.it_spectrum.ai.loki.mcp.client.LokiHttpClient.Direction;
import ru.it_spectrum.ai.loki.mcp.connection.ConnectionDefinition;
import ru.it_spectrum.ai.loki.mcp.connection.DirectoryFileRule;
import ru.it_spectrum.ai.loki.mcp.connection.DirectorySource;
import ru.it_spectrum.ai.loki.mcp.connection.RecordRule;
import ru.it_spectrum.ai.loki.mcp.error.ErrorCode;
import ru.it_spectrum.ai.loki.mcp.error.Errors;
import ru.it_spectrum.ai.loki.mcp.model.LogEvent;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/**
 * Reads bounded log pages from a configured directory, local or over SFTP.
 * Each file is opened read-only for the call, its size is snapshotted to stay consistent under live append, and
 * scan-byte, event-byte and wall-clock limits are enforced.
 */
public final class DirectoryLogReader {
    private static final int CHUNK_BYTES = 64 * 1024;
    private static final long OUT_OF_ORDER_TOLERANCE_SECONDS = 60;
    private static final BigInteger BILLION = BigInteger.valueOf(1_000_000_000L);
    private final LongSupplier nanoTime;

    public DirectoryLogReader() {
        this(System::nanoTime);
    }

    public DirectoryLogReader(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /**
     * Opens one directory session for a tool call. Export reuses it across pages instead of reconnecting each time.
     */
    public Session open(ConnectionDefinition definition, int timeoutMs) {
        if (!(definition.source() instanceof DirectorySource source)) throw Errors.configuration();
        return new Session(definition, source, DirectoryAccess.open(definition, timeoutMs));
    }

    public DirectoryPage readPage(ConnectionDefinition definition, String queryText, Instant start, Instant end,
                                  int limit, Direction direction, int timeoutMs) {
        try (Session session = open(definition, timeoutMs)) {
            return session.readPage(queryText, start, end, limit, direction, timeoutMs);
        }
    }

    public List<String> discoverLabels(ConnectionDefinition definition) {
        try (Session session = open(definition, definition.limits().requestTimeoutMs())) {
            return session.discoverLabels();
        }
    }

    public List<String> discoverLabelValues(ConnectionDefinition definition, String label) {
        try (Session session = open(definition, definition.limits().requestTimeoutMs())) {
            return session.discoverLabelValues(label);
        }
    }

    public List<Map<String, String>> discoverSeries(ConnectionDefinition definition, String matchSelector) {
        try (Session session = open(definition, definition.limits().requestTimeoutMs())) {
            return session.discoverSeries(matchSelector);
        }
    }

    /**
     * Counts matching events in a streaming pass without retaining event bodies in memory.
     */
    public DirectoryCount count(ConnectionDefinition definition, String queryText, Instant start, Instant end,
                                String label, Long bucketStepSeconds, Long firstEvalSecond, Long lastEvalSecond,
                                int timeoutMs) {
        try (Session session = open(definition, timeoutMs)) {
            return session.count(queryText, start, end, label, bucketStepSeconds, firstEvalSecond, lastEvalSecond,
                    timeoutMs);
        }
    }

    public final class Session implements AutoCloseable {
        private final ConnectionDefinition definition;
        private final DirectorySource source;
        private final DirectoryAccess access;

        private Session(ConnectionDefinition definition, DirectorySource source, DirectoryAccess access) {
            this.definition = definition;
            this.source = source;
            this.access = access;
        }

        public DirectoryPage readPage(String queryText, Instant start, Instant end, int limit, Direction direction,
                                      int timeoutMs) {
            DirectoryQuery query = DirectoryQuery.parse(queryText);
            requireAccessibleDirectory();
            List<MatchedFile> files = matchingFiles(query, direction);
            if (files.isEmpty()) {
                return new DirectoryPage(List.of(), false, null);
            }

            var budget = new ScanBudget(definition.limits().maxScanBytes(), definition.limits().maxEventBytes(),
                    nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(timeoutMs), nanoTime);
            var collected = new ArrayList<LogEvent>();
            for (MatchedFile file : files) {
                if (budget.stopped()) break;
                if (olderThanWindow(file, start)) {
                    budget.skipFile();
                    continue;
                }
                if (direction == Direction.BACKWARD) {
                    scanBackward(file, query, start, end, limit, definition.timezone(), budget, collected);
                } else {
                    scanForward(file, query, start, end, limit, definition.timezone(), budget, collected);
                }
            }
            collected.sort(Comparator.comparingLong(LogEvent::nanos));
            List<LogEvent> result = collected;
            if (collected.size() > limit) {
                result = direction == Direction.BACKWARD
                        ? collected.subList(collected.size() - limit, collected.size())
                        : collected.subList(0, limit);
            }
            return new DirectoryPage(result, budget.stopped(), budget.note());
        }

        public List<String> discoverLabels() {
            requireAccessibleDirectory();
            return List.of("file");
        }

        public List<String> discoverLabelValues(String label) {
            requireAccessibleDirectory();
            if (!"file".equals(label)) return List.of();
            var names = new TreeSet<String>();
            for (MatchedFile file : listConfiguredFiles()) {
                names.add(file.fileName());
            }
            return List.copyOf(names);
        }

        public List<Map<String, String>> discoverSeries(String matchSelector) {
            requireAccessibleDirectory();
            DirectoryQuery query = DirectoryQuery.parse(matchSelector);
            if (!query.filters().isEmpty()) {
                throw Errors.invalid("match must be a non-empty LogQL stream selector, e.g. {file=\"DefaultServer.log\"}; no line filters.");
            }
            var sets = new ArrayList<Map<String, String>>();
            for (MatchedFile file : listConfiguredFiles()) {
                if (query.matchesLabels(file.labels())) {
                    sets.add(file.labels());
                }
            }
            return List.copyOf(sets);
        }

        public DirectoryCount count(String queryText, Instant start, Instant end, String label,
                                    Long bucketStepSeconds, Long firstEvalSecond, Long lastEvalSecond, int timeoutMs) {
            requireAccessibleDirectory();
            DirectoryQuery query = DirectoryQuery.parse(queryText);
            List<MatchedFile> files = matchingFiles(query, Direction.FORWARD);

            var byLabel = new TreeMap<String, Long>();
            var byTime = new TreeMap<Long, Long>();
            var byLabelAndTime = new TreeMap<String, TreeMap<Long, Long>>();
            if (bucketStepSeconds != null && label == null && firstEvalSecond != null && lastEvalSecond != null) {
                for (long t = firstEvalSecond; t <= lastEvalSecond; t += bucketStepSeconds) {
                    byTime.put(t, 0L);
                }
            }
            if (files.isEmpty()) {
                return new DirectoryCount(0L, Map.copyOf(byLabel), byTime, byLabelAndTime, false, null);
            }

            var budget = new ScanBudget(definition.limits().maxScanBytes(), definition.limits().maxEventBytes(),
                    nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(timeoutMs), nanoTime);
            long[] total = new long[1];

            for (MatchedFile file : files) {
                if (budget.stopped()) break;
                if (olderThanWindow(file, start)) {
                    budget.skipFile();
                    continue;
                }
                streamForward(file, query, start, end, definition.timezone(), budget, (ts, labels) -> {
                    total[0]++;
                    if (bucketStepSeconds != null && firstEvalSecond != null && lastEvalSecond != null) {
                        long evalSecond = Math.floorDiv(ts.getEpochSecond(), bucketStepSeconds) * bucketStepSeconds
                                + bucketStepSeconds;
                        if (evalSecond >= firstEvalSecond && evalSecond <= lastEvalSecond) {
                            if (label == null) {
                                byTime.merge(evalSecond, 1L, Long::sum);
                            } else {
                                String value = labels.getOrDefault(label, "");
                                byLabelAndTime.computeIfAbsent(value, ignored -> new TreeMap<>())
                                        .merge(evalSecond, 1L, Long::sum);
                            }
                        }
                    } else if (label != null) {
                        byLabel.merge(labels.getOrDefault(label, ""), 1L, Long::sum);
                    }
                });
            }
            return new DirectoryCount(total[0], Map.copyOf(byLabel), byTime, byLabelAndTime,
                    budget.stopped(), budget.note());
        }

        private void requireAccessibleDirectory() {
            if (!access.isDirectory()) {
                throw Errors.failure(ErrorCode.UPSTREAM_UNAVAILABLE,
                        "Log directory is not accessible for connection \"" + definition.name() + "\".");
            }
        }

        private List<MatchedFile> listConfiguredFiles() {
            var matched = new ArrayList<MatchedFile>();
            try {
                for (DirectoryAccess.Entry entry : access.list()) {
                    String name = entry.name();
                    DirectoryFileRule rule = source.ruleFor(name);
                    if (rule == null) continue;
                    matched.add(new MatchedFile(name, rule, Map.of("file", name), entry.lastModifiedMillis()));
                }
            } catch (IOException ignored) {
                throw Errors.failure(ErrorCode.UPSTREAM_UNAVAILABLE,
                        "Cannot list files in the configured directory.");
            }
            matched.sort(Comparator.comparing(MatchedFile::fileName));
            return matched;
        }

        private List<MatchedFile> matchingFiles(DirectoryQuery query, Direction direction) {
            var matched = new ArrayList<MatchedFile>();
            try {
                for (DirectoryAccess.Entry entry : access.list()) {
                    String name = entry.name();
                    DirectoryFileRule rule = source.ruleFor(name);
                    if (rule == null) continue;
                    Map<String, String> labels = Map.of("file", name);
                    if (!query.matchesLabels(labels)) continue;
                    matched.add(new MatchedFile(name, rule, labels, entry.lastModifiedMillis()));
                }
            } catch (IOException ignored) {
                throw Errors.failure(ErrorCode.UPSTREAM_UNAVAILABLE,
                        "Cannot list files in the configured directory.");
            }
            Comparator<MatchedFile> order = Comparator.comparingLong(MatchedFile::lastModifiedMillis);
            if (direction == Direction.BACKWARD) order = order.reversed();
            matched.sort(order.thenComparing(MatchedFile::fileName));
            return matched;
        }

        /**
         * A rotated file whose last write is older than the window cannot contain a matching record. The
         * out-of-order tolerance allows for small clock differences between the host and the application.
         */
        private boolean olderThanWindow(MatchedFile file, Instant start) {
            if (file.lastModifiedMillis() <= 0) return false;
            return file.lastModifiedMillis() < start.minusSeconds(OUT_OF_ORDER_TOLERANCE_SECONDS).toEpochMilli();
        }

        /**
         * Scans one file from its snapshot end backwards in chunks so recent windows in large files finish quickly.
         */
        private void scanBackward(MatchedFile file, DirectoryQuery query, Instant start, Instant end, int limit,
                                  ZoneId zone, ScanBudget budget, List<LogEvent> output) {
            var fileEvents = new ArrayList<LogEvent>();
            Instant earlyStopBefore = start.minusSeconds(OUT_OF_ORDER_TOLERANCE_SECONDS);
            var scan = new FileScan();
            try (FileChannel channel = access.openRead(file.fileName())) {
                long snapshotSize = channel.size();
                if (snapshotSize <= 0) return;

                long position = snapshotSize;
                byte[] carry = new byte[0];
                var continuation = new ArrayDeque<String>();
                int continuationBytes = 0;
                boolean continuationTruncated = false;

                while (position > 0 && !budget.checkDeadline()) {
                    long remainingBudget = budget.remainingBytes();
                    if (remainingBudget <= 0) {
                        budget.stopScanBytes();
                        break;
                    }
                    int toRead = (int) Math.min(Math.min(CHUNK_BYTES, position), remainingBudget);
                    long chunkStart = position - toRead;
                    byte[] chunk = readFully(channel, chunkStart, toRead);
                    if (chunk == null) {
                        budget.stopTruncated();
                        break;
                    }
                    budget.consumeBytes(chunk.length);
                    scan.bytes += chunk.length;
                    position = chunkStart;

                    byte[] combined = carry.length == 0 ? chunk : concat(chunk, carry);
                    int lineEnd = combined.length;
                    for (int i = combined.length - 1; i >= 0; i--) {
                        if (combined[i] == '\n') {
                            String line = decodeLine(combined, i + 1, lineEnd, file.rule().charset());
                            lineEnd = i;
                            if (line.isEmpty() && i == combined.length - 1 && carry.length == 0 && position + toRead == snapshotSize) {
                                continue;
                            }
                            Instant ts = matchRecordStart(line, file.rule().records(), zone);
                            if (ts != null) {
                                scan.records++;
                                String record = assembleBackwardRecord(line, continuation, continuationTruncated,
                                        budget.maxEventBytes());
                                continuation.clear();
                                continuationBytes = 0;
                                continuationTruncated = false;

                                if (!ts.isBefore(start) && !ts.isAfter(end) && query.matchesLine(record)) {
                                    fileEvents.add(new LogEvent(toNanos(ts), file.labels(), record, Map.of()));
                                    if (fileEvents.size() >= limit) {
                                        Collections.reverse(fileEvents);
                                        output.addAll(fileEvents);
                                        return;
                                    }
                                }
                                if (ts.isBefore(earlyStopBefore)) {
                                    Collections.reverse(fileEvents);
                                    output.addAll(fileEvents);
                                    return;
                                }
                            } else {
                                continuation.addLast(line);
                                continuationBytes += line.length() + 1;
                                while (continuationBytes > budget.maxEventBytes() && continuation.size() > 1) {
                                    String dropped = continuation.removeFirst();
                                    continuationBytes -= dropped.length() + 1;
                                    continuationTruncated = true;
                                }
                            }
                        }
                    }
                    carry = lineEnd > 0 ? Arrays.copyOfRange(combined, 0, lineEnd) : new byte[0];
                }

                if (position == 0 && carry.length > 0 && !budget.stopped() && fileEvents.size() < limit) {
                    String line = decodeLine(carry, 0, carry.length, file.rule().charset());
                    Instant ts = matchRecordStart(line, file.rule().records(), zone);
                    if (ts != null) {
                        scan.records++;
                        String record = assembleBackwardRecord(line, continuation, continuationTruncated,
                                budget.maxEventBytes());
                        if (!ts.isBefore(start) && !ts.isAfter(end) && query.matchesLine(record)) {
                            fileEvents.add(new LogEvent(toNanos(ts), file.labels(), record, Map.of()));
                        }
                    }
                }
            } catch (NoSuchFileException ignored) {
                budget.stopRotated();
            } catch (IOException ignored) {
                budget.stopIoError();
            } finally {
                budget.fileFinished(file.fileName(), scan);
            }
            Collections.reverse(fileEvents);
            output.addAll(fileEvents);
        }

        /**
         * Scans one file forward from byte 0 up to its snapshot size.
         */
        private void scanForward(MatchedFile file, DirectoryQuery query, Instant start, Instant end, int limit,
                                 ZoneId zone, ScanBudget budget, List<LogEvent> output) {
            int fileMatches = 0;
            Instant earlyStopAfter = end.plusSeconds(OUT_OF_ORDER_TOLERANCE_SECONDS);
            var scan = new FileScan();
            try (FileChannel channel = access.openRead(file.fileName())) {
                long snapshotSize = channel.size();
                if (snapshotSize <= 0) return;

                long position = 0;
                byte[] carry = new byte[0];
                Instant currentTs = null;
                var currentText = new StringBuilder();
                boolean currentTruncated = false;

                while (position < snapshotSize && !budget.checkDeadline()) {
                    long remainingBudget = budget.remainingBytes();
                    if (remainingBudget <= 0) {
                        budget.stopScanBytes();
                        return;
                    }
                    int toRead = (int) Math.min(Math.min(CHUNK_BYTES, snapshotSize - position), remainingBudget);
                    byte[] chunk = readFully(channel, position, toRead);
                    if (chunk == null) {
                        budget.stopTruncated();
                        break;
                    }
                    budget.consumeBytes(chunk.length);
                    scan.bytes += chunk.length;
                    position += chunk.length;

                    byte[] combined = carry.length == 0 ? chunk : concat(carry, chunk);
                    int lineStart = 0;
                    for (int i = 0; i < combined.length; i++) {
                        if (combined[i] == '\n') {
                            String line = decodeLine(combined, lineStart, i, file.rule().charset());
                            lineStart = i + 1;
                            Instant ts = matchRecordStart(line, file.rule().records(), zone);
                            if (ts != null) {
                                scan.records++;
                                if (currentTs != null) {
                                    if (emitForward(currentTs, currentText, currentTruncated, budget.maxEventBytes(),
                                            file.labels(), query, start, end, output)) {
                                        fileMatches++;
                                        if (fileMatches >= limit) return;
                                    }
                                    if (currentTs.isAfter(earlyStopAfter)) return;
                                }
                                currentTs = ts;
                                currentText.setLength(0);
                                currentTruncated = appendCapped(currentText, line, budget.maxEventBytes());
                            } else if (currentTs != null && !currentTruncated) {
                                currentText.append('\n');
                                currentTruncated = appendCapped(currentText, line, budget.maxEventBytes());
                            }
                        }
                    }
                    carry = lineStart < combined.length ? Arrays.copyOfRange(combined, lineStart, combined.length) : new byte[0];
                }

                if (position == snapshotSize && carry.length > 0 && !budget.stopped()) {
                    String line = decodeLine(carry, 0, carry.length, file.rule().charset());
                    Instant ts = matchRecordStart(line, file.rule().records(), zone);
                    if (ts != null) {
                        scan.records++;
                        if (currentTs != null) {
                            if (emitForward(currentTs, currentText, currentTruncated, budget.maxEventBytes(),
                                    file.labels(), query, start, end, output)) {
                                fileMatches++;
                                if (fileMatches >= limit) return;
                            }
                        }
                        currentTs = ts;
                        currentText.setLength(0);
                        currentTruncated = appendCapped(currentText, line, budget.maxEventBytes());
                    } else if (currentTs != null && !currentTruncated) {
                        currentText.append('\n');
                        currentTruncated = appendCapped(currentText, line, budget.maxEventBytes());
                    }
                }
                if (currentTs != null && !budget.stopped() && fileMatches < limit) {
                    emitForward(currentTs, currentText, currentTruncated, budget.maxEventBytes(),
                            file.labels(), query, start, end, output);
                }
            } catch (NoSuchFileException ignored) {
                budget.stopRotated();
            } catch (IOException ignored) {
                budget.stopIoError();
            } finally {
                budget.fileFinished(file.fileName(), scan);
            }
        }

        private void streamForward(MatchedFile file, DirectoryQuery query, Instant start, Instant end,
                                   ZoneId zone, ScanBudget budget, BiConsumer<Instant, Map<String, String>> consumer) {
            Instant earlyStopAfter = end.plusSeconds(OUT_OF_ORDER_TOLERANCE_SECONDS);
            var scan = new FileScan();
            try (FileChannel channel = access.openRead(file.fileName())) {
                long snapshotSize = channel.size();
                if (snapshotSize <= 0) return;

                long position = 0;
                byte[] carry = new byte[0];
                Instant currentTs = null;
                var currentText = new StringBuilder();
                boolean currentTruncated = false;

                while (position < snapshotSize && !budget.checkDeadline()) {
                    long remainingBudget = budget.remainingBytes();
                    if (remainingBudget <= 0) {
                        budget.stopScanBytes();
                        return;
                    }
                    int toRead = (int) Math.min(Math.min(CHUNK_BYTES, snapshotSize - position), remainingBudget);
                    byte[] chunk = readFully(channel, position, toRead);
                    if (chunk == null) {
                        budget.stopTruncated();
                        break;
                    }
                    budget.consumeBytes(chunk.length);
                    scan.bytes += chunk.length;
                    position += chunk.length;

                    byte[] combined = carry.length == 0 ? chunk : concat(carry, chunk);
                    int lineStart = 0;
                    for (int i = 0; i < combined.length; i++) {
                        if (combined[i] == '\n') {
                            String line = decodeLine(combined, lineStart, i, file.rule().charset());
                            lineStart = i + 1;
                            Instant ts = matchRecordStart(line, file.rule().records(), zone);
                            if (ts != null) {
                                scan.records++;
                                if (currentTs != null) {
                                    if (!currentTs.isBefore(start) && !currentTs.isAfter(end)
                                            && query.matchesLine(finalizeText(currentText, currentTruncated, budget.maxEventBytes()))) {
                                        consumer.accept(currentTs, file.labels());
                                    }
                                    if (currentTs.isAfter(earlyStopAfter)) return;
                                }
                                currentTs = ts;
                                currentText.setLength(0);
                                currentTruncated = appendCapped(currentText, line, budget.maxEventBytes());
                            } else if (currentTs != null && !currentTruncated) {
                                currentText.append('\n');
                                currentTruncated = appendCapped(currentText, line, budget.maxEventBytes());
                            }
                        }
                    }
                    carry = lineStart < combined.length ? Arrays.copyOfRange(combined, lineStart, combined.length) : new byte[0];
                }

                if (position == snapshotSize && carry.length > 0 && !budget.stopped()) {
                    String line = decodeLine(carry, 0, carry.length, file.rule().charset());
                    Instant ts = matchRecordStart(line, file.rule().records(), zone);
                    if (ts != null) {
                        scan.records++;
                        if (currentTs != null && !currentTs.isBefore(start) && !currentTs.isAfter(end)
                                && query.matchesLine(finalizeText(currentText, currentTruncated, budget.maxEventBytes()))) {
                            consumer.accept(currentTs, file.labels());
                        }
                        currentTs = ts;
                        currentText.setLength(0);
                        currentTruncated = appendCapped(currentText, line, budget.maxEventBytes());
                    } else if (currentTs != null && !currentTruncated) {
                        currentText.append('\n');
                        currentTruncated = appendCapped(currentText, line, budget.maxEventBytes());
                    }
                }
                if (currentTs != null && !budget.stopped() && !currentTs.isBefore(start) && !currentTs.isAfter(end)
                        && query.matchesLine(finalizeText(currentText, currentTruncated, budget.maxEventBytes()))) {
                    consumer.accept(currentTs, file.labels());
                }
            } catch (NoSuchFileException ignored) {
                budget.stopRotated();
            } catch (IOException ignored) {
                budget.stopIoError();
            } finally {
                budget.fileFinished(file.fileName(), scan);
            }
        }

        @Override
        public void close() {
            access.close();
        }
    }

    private static String finalizeText(StringBuilder text, boolean truncated, int maxEventBytes) {
        return truncated ? text + "\n... [event truncated at " + maxEventBytes + " bytes]" : text.toString();
    }

    private static boolean emitForward(Instant ts, StringBuilder text, boolean truncated, int maxEventBytes,
                                       Map<String, String> labels, DirectoryQuery query, Instant start, Instant end,
                                       List<LogEvent> output) {
        if (ts.isBefore(start) || ts.isAfter(end)) return false;
        String record = truncated ? text + "\n... [event truncated at " + maxEventBytes + " bytes]" : text.toString();
        if (!query.matchesLine(record)) return false;
        output.add(new LogEvent(toNanos(ts), labels, record, Map.of()));
        return true;
    }

    private static boolean appendCapped(StringBuilder target, String line, int maxEventBytes) {
        int remaining = maxEventBytes - target.length();
        if (remaining <= 0) return true;
        if (line.length() <= remaining) {
            target.append(line);
            return false;
        }
        target.append(line, 0, remaining);
        return true;
    }

    private static String assembleBackwardRecord(String header, ArrayDeque<String> continuation,
                                                 boolean truncated, int maxEventBytes) {
        if (continuation.isEmpty() && !truncated) {
            if (header.length() <= maxEventBytes) return header;
            return header.substring(0, maxEventBytes) + "\n... [event truncated at " + maxEventBytes + " bytes]";
        }
        var sb = new StringBuilder();
        boolean capped = appendCapped(sb, header, maxEventBytes);
        if (!capped) {
            for (var it = continuation.descendingIterator(); it.hasNext(); ) {
                sb.append('\n');
                capped = appendCapped(sb, it.next(), maxEventBytes);
                if (capped) break;
            }
        }
        if (capped || truncated) {
            sb.append("\n... [event truncated at ").append(maxEventBytes).append(" bytes]");
        }
        return sb.toString();
    }

    private static Instant matchRecordStart(String line, List<RecordRule> rules, ZoneId zone) {
        for (RecordRule rule : rules) {
            Instant ts = rule.matchTimestamp(line, zone);
            if (ts != null) return ts;
        }
        return null;
    }

    private static byte[] readFully(FileChannel channel, long offset, int length) throws IOException {
        byte[] data = new byte[length];
        ByteBuffer buffer = ByteBuffer.wrap(data);
        long pos = offset;
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, pos);
            if (read < 0) return null;
            pos += read;
        }
        return data;
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = new byte[first.length + second.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static String decodeLine(byte[] bytes, int start, int end, Charset charset) {
        int actualEnd = end;
        if (actualEnd > start && bytes[actualEnd - 1] == '\r') actualEnd--;
        return new String(bytes, start, actualEnd - start, charset);
    }

    private static String toNanos(Instant instant) {
        return BigInteger.valueOf(instant.getEpochSecond()).multiply(BILLION)
                .add(BigInteger.valueOf(instant.getNano())).toString();
    }

    private record MatchedFile(String fileName, DirectoryFileRule rule,
                               Map<String, String> labels, long lastModifiedMillis) {
    }

    private static final class FileScan {
        long bytes;
        int records;
    }

    private static final class ScanBudget {
        private final long maxScanBytes;
        private final int maxEventBytes;
        private final long deadlineNanos;
        private final LongSupplier nanoTime;
        private long scannedBytes;
        private String stopNote;
        private final List<String> unparsedFiles = new ArrayList<>();
        private int unparsedMore;
        private int filesSkipped;

        ScanBudget(long maxScanBytes, int maxEventBytes, long deadlineNanos, LongSupplier nanoTime) {
            this.maxScanBytes = maxScanBytes;
            this.maxEventBytes = maxEventBytes;
            this.deadlineNanos = deadlineNanos;
            this.nanoTime = nanoTime;
        }

        int maxEventBytes() {
            return maxEventBytes;
        }

        long remainingBytes() {
            return Math.max(0L, maxScanBytes - scannedBytes);
        }

        void consumeBytes(int bytes) {
            scannedBytes += bytes;
        }

        boolean checkDeadline() {
            if (stopNote != null) return true;
            if (nanoTime.getAsLong() >= deadlineNanos) {
                stopNote = "Scan time limit reached after reading " + formatBytes(scannedBytes)
                        + "; narrow the time window or file selector.";
                return true;
            }
            return false;
        }

        void stopScanBytes() {
            if (stopNote == null) {
                stopNote = "Scan byte limit reached after reading " + formatBytes(scannedBytes)
                        + "; narrow the time window or file selector.";
            }
        }

        void stopTruncated() {
            if (stopNote == null) {
                stopNote = "A log file was truncated while reading; results may be incomplete.";
            }
        }

        void stopRotated() {
            if (stopNote == null) {
                stopNote = "A log file was rotated or removed while reading; results may be incomplete.";
            }
        }

        void stopIoError() {
            if (stopNote == null) {
                stopNote = "A log file could not be read completely; results may be incomplete.";
            }
        }

        boolean stopped() {
            return stopNote != null;
        }

        void fileFinished(String fileName, FileScan scan) {
            if (scan.bytes <= 0 || scan.records > 0) return;
            if (unparsedFiles.size() < 3) unparsedFiles.add(fileName);
            else unparsedMore++;
        }

        void skipFile() {
            filesSkipped++;
        }

        String note() {
            String info = infoNote();
            if (stopNote == null) return info.isEmpty() ? null : info;
            return info.isEmpty() ? stopNote : stopNote + " " + info;
        }

        private String infoNote() {
            var notes = new ArrayList<String>();
            if (filesSkipped > 0) {
                notes.add(filesSkipped == 1
                        ? "1 file was skipped because it was last modified before the window."
                        : filesSkipped + " files were skipped because they were last modified before the window.");
            }
            if (!unparsedFiles.isEmpty()) {
                int count = unparsedFiles.size() + unparsedMore;
                String names = String.join(", ", unparsedFiles);
                if (unparsedMore > 0) names += " (+" + unparsedMore + " more)";
                notes.add((count == 1 ? "1 file was" : count + " files were")
                        + " read but no line matched a configured record start: " + names
                        + ". Check files[].records for this connection.");
            }
            return String.join(" ", notes);
        }

        private static String formatBytes(long bytes) {
            if (bytes >= 1024L * 1024) {
                return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
            }
            if (bytes >= 1024L) {
                return (bytes / 1024L) + " KB";
            }
            return bytes + " B";
        }
    }
}
