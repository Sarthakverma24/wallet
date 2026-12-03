package wallet;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * File handling for the wallet: an append-only journal of changes (one line
 * each, fsynced before the change is applied in memory), and atomic writes
 * for the snapshot. The wallet decides what the lines mean.
 */
final class Journal implements Closeable {

    private final FileChannel channel;

    private Journal(FileChannel channel) {
        this.channel = channel;
    }

    /**
     * Reads the complete lines of the file. A last line without its newline was
     * cut off by a crash mid-write; that change was never applied, so it is
     * dropped and the file is truncated back to the last complete line.
     */
    static List<String> recover(Path file) throws IOException {
        List<String> lines = new ArrayList<>();
        if (!Files.exists(file)) {
            return lines;
        }
        byte[] bytes = Files.readAllBytes(file);
        int end = bytes.length;
        while (end > 0 && bytes[end - 1] != '\n') {
            end--;
        }
        if (end < bytes.length) {
            try (FileChannel c = FileChannel.open(file, StandardOpenOption.WRITE)) {
                c.truncate(end);
            }
        }
        for (String line : new String(bytes, 0, end, StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                lines.add(line);
            }
        }
        return lines;
    }

    static Journal open(Path file) throws IOException {
        return new Journal(FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND));
    }

    /**
     * Replaces target with the given lines so that a crash leaves either the
     * old file or the new one, never half of each: write a temp file, fsync
     * it, then rename it over the target.
     */
    static void writeAtomically(Path target, List<String> lines) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (FileChannel c = FileChannel.open(tmp, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            write(c, String.join("\n", lines) + "\n");
            c.force(true);
        }
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    void append(String line) throws IOException {
        write(channel, line + "\n");
        channel.force(false); // on disk before we report success
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    private static void write(FileChannel c, String text) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
        while (buf.hasRemaining()) {
            c.write(buf);
        }
    }
}
