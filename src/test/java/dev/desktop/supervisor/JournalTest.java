package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JournalTest {
    @TempDir Path dir;

    private static ArrayNode records(String value) {
        ArrayNode records = Json.MAPPER.createArrayNode();
        records.addObject().put("k", "test").put("value", value);
        return records;
    }

    private Path file() {
        return dir.resolve("journal.ndjson");
    }

    private List<String> replay() throws Exception {
        List<String> seen = new ArrayList<>();
        Journal.open(file(), Clock.systemUTC(), line -> seen.add(line.get(0).get("value").asText())).close();
        return seen;
    }

    private void write(int lines) throws Exception {
        try (Journal journal = Journal.open(file(), Clock.systemUTC(), line -> { })) {
            for (int i = 1; i <= lines; i++) journal.append(records("v" + i));
        }
    }

    @Test
    void appendedLinesAreReplayedInOrder() throws Exception {
        write(3);
        assertEquals(List.of("v1", "v2", "v3"), replay());
    }

    @Test
    void tornTailIsDropped() throws Exception {
        write(2);
        long good = Files.size(file());
        Files.write(file(), "{\"n\":3,\"time\":\"x\",\"rec".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        List<String> seen = new ArrayList<>();
        try (Journal journal = Journal.open(file(), Clock.systemUTC(), line -> seen.add(line.get(0).get("value").asText()))) {
            assertEquals(List.of("v1", "v2"), seen);
            assertEquals(good, Files.size(file()));
            journal.append(records("v3"));
        }
        List<String> lines = Files.readAllLines(file());
        assertEquals(3, Json.MAPPER.readTree(lines.get(2)).get("n").asLong());
        assertEquals(List.of("v1", "v2", "v3"), replay());
    }

    @Test
    void unparsableLastLineWithNewlineIsDropped() throws Exception {
        write(2);
        long good = Files.size(file());
        Files.write(file(), "garbage\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        assertEquals(List.of("v1", "v2"), replay());
        assertEquals(good, Files.size(file()));
    }

    @Test
    void corruptMiddleLineThrows() throws Exception {
        write(3);
        List<String> lines = Files.readAllLines(file());
        lines.set(1, "garbage");
        Files.write(file(), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(file());
        assertThrows(JournalCorruptException.class, this::replay);
        assertArrayEquals(before, Files.readAllBytes(file()));
    }

    @Test
    void gapInNThrows() throws Exception {
        write(3);
        List<String> lines = Files.readAllLines(file());
        Files.write(file(), (lines.get(0) + "\n" + lines.get(2) + "\n").getBytes(StandardCharsets.UTF_8));
        assertThrows(JournalCorruptException.class, this::replay);
    }

    @Test
    void everyTruncationPointReplaysAPrefix() throws Exception {
        write(5);
        byte[] all = Files.readAllBytes(file());
        for (int length = 0; length <= all.length; length++) {
            Files.write(file(), java.util.Arrays.copyOf(all, length));
            int complete = 0;
            for (int i = 0; i < length; i++) if (all[i] == '\n') complete++;
            assertEquals(complete, replay().size(), "length " + length);
        }
    }

    @Test
    void compactReplacesFileWithOneLine() throws Exception {
        write(5);
        try (Journal journal = Journal.open(file(), Clock.systemUTC(), line -> { })) {
            long before = journal.sizeBytes();
            journal.compact(records("snapshot"));
            assertTrue(journal.sizeBytes() < before);
            journal.append(records("after"));
        }
        assertEquals(List.of("snapshot", "after"), replay());
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(List.of("journal.ndjson"),
                    files.map(path -> path.getFileName().toString()).collect(Collectors.toList()));
        }
    }

    @Test
    void interruptedThreadDoesNotCloseTheJournal() throws Exception {
        try (Journal journal = Journal.open(file(), Clock.systemUTC(), line -> { })) {
            Thread.currentThread().interrupt();
            try {
                journal.append(records("v1"));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            journal.append(records("v2"));
        }
        assertEquals(List.of("v1", "v2"), replay());
    }

    @Test
    void appendAfterCloseThrows() throws Exception {
        Journal journal = Journal.open(file(), Clock.systemUTC(), line -> { });
        journal.close();
        assertThrows(IOException.class, () -> journal.append(records("late")));
    }
}
