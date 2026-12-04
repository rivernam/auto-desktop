package dev.desktop.supervisor;

import static dev.desktop.supervisor.CoreFixture.ASSIGNED;
import static dev.desktop.supervisor.CoreFixture.events;
import static dev.desktop.supervisor.CoreFixture.forRun;
import static dev.desktop.supervisor.CoreFixture.instr;
import static dev.desktop.supervisor.CoreFixture.list;
import static dev.desktop.supervisor.CoreFixture.run;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentCoreRecoveryTest {
    @TempDir Path dir;
    private final ManualClock clock = new ManualClock();

    private AgentCore open() throws Exception {
        return AgentCore.open(dir, clock);
    }

    private Path journal() {
        return dir.resolve("journal.ndjson");
    }

    @Test
    void stateSurvivesReopen() throws Exception {
        try (AgentCore core = open()) {
            core.recordIdentity("agent-1");
            core.onAssignment(ASSIGNED);
            core.onInstructions(list(run(1, "r1"), run(2, "r2")));
            core.onEventsAcked(1);
        }
        try (AgentCore core = open()) {
            assertEquals(2, core.instructionCursor());
            assertEquals(List.of("r1", "r2"), core.queuedRunIds());
            assertEquals(List.of("runStateChanged r2 QUEUED"), events(core));
            assertEquals(ASSIGNED, core.assignment().get());
            assertEquals("agent-1", core.agentId().get());
            assertEquals("s", core.peekNext().get().scenarioId);
            assertEquals(1, core.peekNext().get().version);
        }
    }

    private void startOne(AgentCore core) {
        core.onAssignment(ASSIGNED);
        core.onInstructions(list(run(1, "r1"), run(2, "r2")));
        core.startRun("r1");
    }

    @Test
    void runningWithoutDispatchBecomesFailedOnReopen() throws Exception {
        try (AgentCore core = open()) {
            startOne(core);
            core.stepStarted("r1", "load", 0);
        }
        try (AgentCore core = open()) {
            List<JsonNode> pending = core.pendingEvents(100);
            JsonNode last = pending.get(pending.size() - 1);
            assertEquals("runStateChanged r1 FAILED AGENT_RESTARTED", CoreFixture.summary(last));
            assertEquals("load", last.get("reason").get("stepId").asText());
            assertFalse(core.releaseInputPending());
            assertFalse(core.currentRunId().isPresent());
        }
    }

    @Test
    void runningAfterDispatchBecomesUnknownOnReopen() throws Exception {
        try (AgentCore core = open()) {
            startOne(core);
            core.stepStarted("r1", "load", 0);
            core.dispatched("r1", "load", true);
        }
        try (AgentCore core = open()) {
            List<String> all = events(core);
            assertEquals("runStateChanged r1 UNKNOWN AGENT_RESTARTED", all.get(all.size() - 1));
            assertTrue(core.releaseInputPending());
            core.releaseInputDone();
        }
        try (AgentCore core = open()) {
            assertFalse(core.releaseInputPending());
        }
    }

    @Test
    void dispatchOfAnAccessibilityActionNeedsNoRelease() throws Exception {
        try (AgentCore core = open()) {
            startOne(core);
            core.stepStarted("r1", "load", 0);
            core.dispatched("r1", "load", false);
        }
        try (AgentCore core = open()) {
            assertFalse(core.releaseInputPending());
        }
    }

    @Test
    void dispatchOfAnEarlierFinishedStepDoesNotCount() throws Exception {
        try (AgentCore core = open()) {
            startOne(core);
            core.stepStarted("r1", "a", 0);
            core.dispatched("r1", "a", false);
            core.stepFinished("r1", "a", 0, "OK", 1, null);
            core.stepStarted("r1", "b", 1);
        }
        try (AgentCore core = open()) {
            List<String> all = events(core);
            assertEquals("runStateChanged r1 FAILED AGENT_RESTARTED", all.get(all.size() - 1));
            assertEquals("r2", core.peekNext().get().runId);
        }
    }

    @Test
    void everyTruncationPointIsConsistent() throws Exception {
        ArrayNode all = list(run(1, "r1"), run(2, "r2"), forRun(3, "cancelRun", "r2"), run(4, "r1"),
                instr(5, "futureThing"), run(6, "r3"));
        try (AgentCore core = open()) {
            core.onAssignment(ASSIGNED);
            core.onInstructions(all.deepCopy());
            core.startRun("r1");
            core.stepStarted("r1", "a", 0);
            core.dispatched("r1", "a", false);
            core.stepFinished("r1", "a", 0, "OK", 1, null);
            core.finishRun("r1", RunState.SUCCEEDED, null);
            core.onEventsAcked(2);
        }
        byte[] bytes = Files.readAllBytes(journal());
        Set<Integer> cuts = new TreeSet<>();
        for (int i = 0, lineStart = 0; i < bytes.length; i++) {
            if (bytes[i] != '\n') continue;
            cuts.add(i + 1);
            cuts.add(lineStart + (i - lineStart) / 2);
            lineStart = i + 1;
        }
        cuts.add(0);
        for (int cut : cuts) {
            Files.write(journal(), Arrays.copyOf(bytes, cut));
            try (AgentCore core = open()) {
                assertFalse(core.corrupt(), "cut " + cut);
                if (!core.assignment().isPresent()) core.onAssignment(ASSIGNED);
                core.onInstructions(all.deepCopy());
                assertEquals(6, core.instructionCursor(), "cut " + cut);
                Set<String> queuedOnce = new HashSet<>();
                long expectedSeq = -1;
                for (JsonNode event : core.pendingEvents(100000)) {
                    long seq = event.get("eventSeq").asLong();
                    if (expectedSeq >= 0) assertEquals(expectedSeq, seq, "cut " + cut);
                    expectedSeq = seq + 1;
                    if ("QUEUED".equals(event.path("state").asText()))
                        assertTrue(queuedOnce.add(event.get("runId").asText()), "cut " + cut + " queued twice");
                }
            }
        }
        Files.write(journal(), bytes);
        try (AgentCore core = open()) {
            core.onInstructions(all.deepCopy());
            assertEquals(List.of("r3"), core.queuedRunIds());
            assertEquals(3, firstPendingSeq(core));
        }
    }

    private static long firstPendingSeq(AgentCore core) {
        List<JsonNode> pending = core.pendingEvents(1);
        return pending.isEmpty() ? Long.MAX_VALUE : pending.get(0).get("eventSeq").asLong();
    }

    @Test
    void resendAfterEveryCutNeverQueuesAReceivedRunTwice() throws Exception {
        try (AgentCore core = open()) {
            core.onAssignment(ASSIGNED);
            core.onInstructions(list(run(1, "r1")));
            core.startRun("r1");
            core.finishRun("r1", RunState.SUCCEEDED, null);
        }
        byte[] bytes = Files.readAllBytes(journal());
        for (int cut = 0; cut <= bytes.length; cut++) {
            Files.write(journal(), Arrays.copyOf(bytes, cut));
            try (AgentCore core = open()) {
                long cursor = core.instructionCursor();
                if (!core.assignment().isPresent()) core.onAssignment(ASSIGNED);
                core.onInstructions(list(run(1, "r1")));
                long queued = events(core).stream().filter("runStateChanged r1 QUEUED"::equals).count();
                assertEquals(1, queued, "cut " + cut);
                if (cursor == 1 && cut == bytes.length) assertTrue(core.queuedRunIds().isEmpty());
            }
        }
    }

    @Test
    void stepEndAndRunEndAreOneJournalLine() throws Exception {
        try (AgentCore core = open()) {
            startOne(core);
            core.stepStarted("r1", "load", 0);
            core.dispatched("r1", "load", true);
            long lines = Files.readAllLines(journal()).size();
            core.stepFinished("r1", "load", 0, "UNKNOWN", 5, new Reason("WORKER_TIMEOUT", "m", null),
                    RunState.UNKNOWN, new Reason("WORKER_TIMEOUT", "m", "load"));
            List<String> after = Files.readAllLines(journal());
            assertEquals(lines + 1, after.size());
            assertTrue(after.get(after.size() - 1).contains("stepFinished"));
            assertTrue(after.get(after.size() - 1).contains("\"state\":\"UNKNOWN\""));
            assertFalse(core.currentRunId().isPresent());
        }
        try (AgentCore core = open()) {
            List<String> all = events(core);
            assertEquals("runStateChanged r1 UNKNOWN WORKER_TIMEOUT", all.get(all.size() - 1));
        }
    }

    @Test
    void unexpectedRecordShapeBlocksInsteadOfFailingToStart() throws Exception {
        try (AgentCore core = open()) {
            core.onAssignment(ASSIGNED);
        }
        Files.write(journal(), "{\"n\":2,\"time\":\"x\",\"records\":[{\"k\":\"run\",\"runId\":\"r\",\"state\":\"NOPE\"}]}\n"
                .getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
        Files.write(journal(), "{\"n\":3,\"time\":\"x\",\"records\":[]}\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        try (AgentCore core = open()) {
            assertTrue(core.corrupt());
        }
    }

    @Test
    void journalWriteFailureStopsTheCore() throws Exception {
        AgentCore core = open();
        startOne(core);
        core.failJournalForTest();
        org.junit.jupiter.api.Assertions.assertThrows(java.io.UncheckedIOException.class,
                () -> core.onInstructions(list(run(3, "r3"))));
        assertTrue(core.blocked());
        assertEquals(2, core.instructionCursor());
        core.onInstructions(list(run(3, "r3")));
        assertEquals(2, core.instructionCursor());
        // An action must never be handed over when its hand-over cannot be recorded.
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> core.dispatched("r1", "load", false));
    }

    @Test
    void restartWorkerRequestDoesNotSurviveARestart() throws Exception {
        try (AgentCore core = open()) {
            core.onInstructions(list(instr(1, "restartWorker")));
            assertTrue(core.restartWorkerRequested());
        }
        try (AgentCore core = open()) {
            assertFalse(core.restartWorkerRequested());
            assertEquals(1, core.instructionCursor());
        }
    }

    @Test
    void corruptJournalBlocks() throws Exception {
        try (AgentCore core = open()) {
            core.onAssignment(ASSIGNED);
            core.onInstructions(list(run(1, "r1"), run(2, "r2"), run(3, "r3")));
        }
        List<String> lines = Files.readAllLines(journal());
        lines.set(2, "garbage");
        Files.write(journal(), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(journal());
        try (AgentCore core = open()) {
            assertTrue(core.corrupt());
            assertTrue(core.blocked());
            long cursor = core.instructionCursor();
            int events = events(core).size();
            core.onInstructions(list(run(cursor + 1, "r9")));
            core.localStop();
            core.setBlocked(false);
            assertEquals(cursor, core.instructionCursor());
            assertEquals(events, events(core).size());
            assertTrue(core.blocked());
            assertFalse(core.peekNext().isPresent());
        }
        assertArrayEquals(before, Files.readAllBytes(journal()));
    }

    @Test
    void compactKeepsEverythingThatMatters() throws Exception {
        try (AgentCore core = open()) {
            core.recordIdentity("agent-1");
            core.onAssignment(ASSIGNED);
            for (int i = 1; i <= 200; i++) {
                core.onInstructions(list(run(i, "done" + i)));
                core.startRun("done" + i);
                core.finishRun("done" + i, RunState.SUCCEEDED, null);
            }
            core.onInstructions(list(run(201, "waiting")));
            long lastSeq = core.pendingEvents(100000).get(core.pendingEvents(100000).size() - 1).get("eventSeq").asLong();
            core.onEventsAcked(lastSeq - 1);
            long before = Files.size(journal());
            core.compactNow();
            assertTrue(Files.size(journal()) < before);
            assertEquals(1, Files.readAllLines(journal()).size());
        }
        try (AgentCore core = open()) {
            assertEquals(201, core.instructionCursor());
            assertEquals(List.of("waiting"), core.queuedRunIds());
            assertEquals(List.of("runStateChanged waiting QUEUED"), events(core));
            assertEquals("agent-1", core.agentId().get());
            assertEquals(ASSIGNED, core.assignment().get());
            ArrayNode again = Json.MAPPER.createArrayNode();
            for (int i = 1; i <= 200; i++) again.add(run(201 + i, "done" + i));
            core.onInstructions(again);
            assertEquals(200, events(core).stream().filter(text -> text.endsWith("DUPLICATE_RUN")).count());
            long seq = core.pendingEvents(100000).get(1).get("eventSeq").asLong();
            assertEquals(core.pendingEvents(1).get(0).get("eventSeq").asLong() + 1, seq);
        }
    }

    @Test
    void compactIsSkippedWhileARunIsRunning() throws Exception {
        try (AgentCore core = open()) {
            startOne(core);
            long before = Files.size(journal());
            core.compactNow();
            assertEquals(before, Files.size(journal()));
        }
    }
}
