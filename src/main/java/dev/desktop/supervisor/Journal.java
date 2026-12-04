package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.function.Consumer;

/**
 * Append-only record file. One line is one set of changes that must happen together: it is on disk
 * whole or not at all. A change counts as made only after {@link #append} returns.
 *
 * <p>The file is written through RandomAccessFile on purpose: a FileChannel closes itself for good
 * when the writing thread is interrupted, and the journal must outlive a canceled thread.
 */
final class Journal implements Closeable {
    static final long COMPACT_BYTES = 8L * 1024 * 1024;

    private final Path file;
    private final Clock clock;
    private RandomAccessFile out;
    private long length;
    private long nextN;

    private Journal(Path file, Clock clock) {
        this.file = file;
        this.clock = clock;
    }

    /** Reads the file, calls the consumer for each line, then opens it for appending. */
    static Journal open(Path file, Clock clock, Consumer<ArrayNode> recordsOfOneLine)
            throws IOException, JournalCorruptException {
        Journal journal = new Journal(file, clock);
        journal.out = new RandomAccessFile(file.toFile(), "rw");
        try {
            journal.replay(recordsOfOneLine);
        } catch (IOException | JournalCorruptException | RuntimeException e) {
            journal.out.close();
            throw e;
        }
        return journal;
    }

    private void replay(Consumer<ArrayNode> consumer) throws IOException, JournalCorruptException {
        byte[] bytes = new byte[(int) out.length()];
        out.readFully(bytes);
        long expected = 1;
        int start = 0;
        int goodEnd = 0;
        while (start < bytes.length) {
            int newline = start;
            while (newline < bytes.length && bytes[newline] != '\n') newline++;
            boolean last = newline >= bytes.length - 1;
            ArrayNode records = newline < bytes.length ? parse(bytes, start, newline, expected) : null;
            if (records == WRONG_NUMBER) throw new JournalCorruptException("Journal line " + expected + " is missing.");
            if (records == null) {
                // A line that was being written when the power went out is dropped; anything else is damage.
                if (!last) throw new JournalCorruptException("Journal line " + expected + " cannot be read.");
                break;
            }
            consumer.accept(records);
            expected++;
            start = newline + 1;
            goodEnd = start;
        }
        if (goodEnd < bytes.length) {
            out.setLength(goodEnd);
            out.getFD().sync();
        }
        length = goodEnd;
        nextN = expected;
    }

    private static final ArrayNode WRONG_NUMBER = Json.MAPPER.createArrayNode();

    /** Null for a line that is not a journal line; WRONG_NUMBER for a whole line out of sequence. */
    private static ArrayNode parse(byte[] bytes, int start, int end, long expectedN) {
        try {
            JsonNode line = Json.MAPPER.readTree(new String(bytes, start, end - start, StandardCharsets.UTF_8));
            if (line == null || !line.isObject() || !line.path("n").isIntegralNumber()
                    || !line.path("records").isArray()) return null;
            if (line.get("n").asLong() != expectedN) return WRONG_NUMBER;
            return (ArrayNode) line.get("records");
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Writes the records as one line and returns after the bytes are forced to disk. When that
     * fails, whatever part of the line reached the file is cut off again.
     */
    synchronized void append(ArrayNode records) throws IOException {
        if (out == null) throw new IOException("The journal is closed.");
        byte[] bytes = line(nextN, records);
        try {
            out.seek(length);
            out.write(bytes);
            out.getFD().sync();
        } catch (IOException e) {
            try {
                out.setLength(length);
            } catch (IOException ignored) {
                // A partial last line is dropped at the next start.
            }
            throw e;
        }
        length += bytes.length;
        nextN++;
    }

    private byte[] line(long n, ArrayNode records) throws IOException {
        ObjectNode line = Json.MAPPER.createObjectNode().put("n", n).put("time", Json.utc(clock.instant()));
        line.set("records", records);
        return (Json.MAPPER.writeValueAsString(line) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    synchronized long sizeBytes() {
        return length;
    }

    /** Replaces the file atomically with one that holds only the snapshot line. */
    synchronized void compact(ArrayNode snapshotRecords) throws IOException {
        if (out == null) throw new IOException("The journal is closed.");
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.deleteIfExists(temporary);
        try (RandomAccessFile next = new RandomAccessFile(temporary.toFile(), "rw")) {
            next.write(line(1, snapshotRecords));
            next.getFD().sync();
        }
        out.close();
        out = null;
        boolean moved = false;
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved = true;
        } finally {
            out = new RandomAccessFile(file.toFile(), "rw");
            length = out.length();
        }
        if (moved) nextN = 2;
    }

    @Override
    public synchronized void close() throws IOException {
        if (out != null) out.close();
        out = null;
    }
}
