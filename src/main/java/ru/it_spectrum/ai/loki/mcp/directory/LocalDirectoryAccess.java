package ru.it_spectrum.ai.loki.mcp.directory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Local file access with the same shape as the SFTP implementation.
 */
final class LocalDirectoryAccess implements DirectoryAccess {
    private final Path directory;

    LocalDirectoryAccess(Path directory) {
        this.directory = directory;
    }

    @Override
    public boolean isDirectory() {
        return Files.isDirectory(directory);
    }

    @Override
    public List<Entry> list() throws IOException {
        var entries = new ArrayList<Entry>();
        try (Stream<Path> listing = Files.list(directory)) {
            for (Path entry : listing.toList()) {
                if (!Files.isRegularFile(entry)) continue;
                long modified = 0L;
                try {
                    modified = Files.getLastModifiedTime(entry).toMillis();
                } catch (IOException ignored) {
                    // The file name still participates; mtime 0 only affects scan order.
                }
                entries.add(new Entry(entry.getFileName().toString(), modified));
            }
        }
        return entries;
    }

    @Override
    public FileChannel openRead(String fileName) throws IOException {
        return FileChannel.open(directory.resolve(fileName), StandardOpenOption.READ);
    }

    @Override
    public void close() {
    }
}
