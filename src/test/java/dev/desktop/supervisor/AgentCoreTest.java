package dev.desktop.supervisor;

import static dev.desktop.supervisor.CoreFixture.ASSIGNED;
import static dev.desktop.supervisor.CoreFixture.events;
import static dev.desktop.supervisor.CoreFixture.forRun;
import static dev.desktop.supervisor.CoreFixture.instr;
import static dev.desktop.supervisor.CoreFixture.list;
import static dev.desktop.supervisor.CoreFixture.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.desktop.contract.ContractExamplesTest;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentCoreTest {
    @TempDir Path dir;
    private final ManualClock clock = new ManualClock();
    private AgentCore core;
    private static final List<JsonNode> EMITTED = new ArrayList<>();

    @BeforeEach
    void open() throws Exception {
        core = AgentCore.open(dir, clock);
        core.onAssignment(ASSIGNED);
    }

    @AfterEach
    void close() throws Exception {
        synchronized (EMITTED) {
            EMITTED.addAll(core.pendingEvents(100000));
        }
        core.close();
    }

    @Test
    void runScenarioIsQueued() {
        core.onInstructions(list(run(1, "r1")));
        assertEquals(1, core.instructionCursor());
        assertEquals(List.of("r1"), core.queuedRunIds());
        assertEquals(List.of("runStateChanged r1 QUEUED"), events(core));
        assertEquals(1, core.pendingEvents(10).get(0).get("eventSeq").asLong());
    }

    @Test
    void sameSeqIsIgnored() {
        core.onInstructions(list(run(1, "r1")));
        core.onInstructions(list(run(1, "r1")));
        assertEquals(1, events(core).size());
    }

    @Test
    void gapInSeqIsNotProcessed() {
        core.onInstructions(list(run(1, "r1")));
        core.onInstructions(list(run(3, "r3")));
        assertEquals(1, core.instructionCursor());
        assertEquals(1, core.queuedRunIds().size());
        core.onInstructions(list(run(2, "r2"), run(3, "r3")));
        assertEquals(3, core.instructionCursor());
        assertEquals(List.of("r1", "r2", "r3"), core.queuedRunIds());
    }

    @Test
    void duplicateRunIdIsRejectedWithoutStateChange() {
        core.onInstructions(list(run(1, "r1"), run(2, "r1")));
        assertEquals(List.of("runStateChanged r1 QUEUED", "instructionRejected 2 DUPLICATE_RUN"), events(core));
        assertEquals(2, core.instructionCursor());
    }

    @Test
    void unassignedAgentRejects() {
        core.onAssignment(null);
        core.onInstructions(list(run(1, "r1"), run(2, "r1")));
        assertEquals(List.of("runStateChanged r1 REJECTED NOT_ASSIGNED", "instructionRejected 1 NOT_ASSIGNED",
                "instructionRejected 2 DUPLICATE_RUN"), events(core));
        assertTrue(core.queuedRunIds().isEmpty());
    }

    @Test
    void blockedAgentRejects() {
        core.setBlocked(true);
        core.onInstructions(list(run(1, "r1")));
        assertEquals(List.of("runStateChanged r1 REJECTED AGENT_BLOCKED", "instructionRejected 1 AGENT_BLOCKED"),
                events(core));
    }

    @Test
    void sixtyFifthRunIsRejected() {
        for (int i = 1; i <= 65; i++) core.onInstructions(list(run(i, "r" + i)));
        assertEquals(64, core.queuedRunIds().size());
        List<String> all = events(core);
        assertEquals("instructionRejected 65 QUEUE_FULL", all.get(all.size() - 1));
        assertEquals("runStateChanged r65 REJECTED QUEUE_FULL", all.get(all.size() - 2));
    }

    @Test
    void unknownTypeIsRejectedAndCursorAdvances() {
        core.onInstructions(list(instr(1, "futureThing").put("anything", true)));
        assertEquals(List.of("instructionRejected 1 UNSUPPORTED_INSTRUCTION"), events(core));
        assertEquals(1, core.instructionCursor());
    }

    @Test
    void updateAgentIsUnsupported() {
        core.onInstructions(list(instr(1, "updateAgent").put("version", "2").put("url", "https://x.invalid/a")
                .put("sha256", CoreFixture.SHA).put("signature", "sig")));
        assertEquals(List.of("instructionRejected 1 UNSUPPORTED_INSTRUCTION"), events(core));
    }

    @Test
    void malformedRunScenarioWithRunId() {
        ObjectNode bad = run(1, "r1");
        bad.remove("version");
        core.onInstructions(list(bad, run(2, "r1")));
        assertEquals(List.of("runStateChanged r1 REJECTED INVALID_INSTRUCTION",
                "instructionRejected 1 INVALID_INSTRUCTION", "instructionRejected 2 DUPLICATE_RUN"), events(core));
    }

    @Test
    void malformedRunScenarioWithoutRunId() {
        ObjectNode bad = run(1, "r1");
        bad.remove("runId");
        core.onInstructions(list(bad));
        assertEquals(List.of("instructionRejected 1 INVALID_INSTRUCTION"), events(core));
        assertEquals(1, core.instructionCursor());
    }

    @Test
    void cancelQueuedRun() {
        core.onInstructions(list(run(1, "r1"), run(2, "r2"), forRun(3, "cancelRun", "r2")));
        assertEquals("runStateChanged r2 CANCELED CANCEL_REQUESTED", events(core).get(2));
        assertTrue(core.startRun("r1"));
        int before = events(core).size();
        core.onInstructions(list(forRun(4, "cancelRun", "r1"), forRun(5, "cancelRun", "r2"),
                forRun(6, "cancelRun", "nobody")));
        assertEquals(before, events(core).size());
        assertEquals(6, core.instructionCursor());
        assertFalse(core.stopRequestCode("r1").isPresent());
    }

    @Test
    void stopQueuedRunCancelsIt() {
        core.onInstructions(list(run(1, "r1"), forRun(2, "stopRun", "r1")));
        assertEquals("runStateChanged r1 CANCELED STOP_REQUESTED", events(core).get(1));
    }

    @Test
    void stopRunningRunSetsFlagOnly() {
        core.onInstructions(list(run(1, "r1")));
        core.startRun("r1");
        int before = events(core).size();
        core.onInstructions(list(forRun(2, "stopRun", "r1")));
        assertEquals(before, events(core).size());
        assertTrue(core.stopRequested("r1"));
        assertEquals("STOP_REQUESTED", core.stopRequestCode("r1").get());
    }

    @Test
    void startRunReturnsFalseAfterCancel() {
        core.onInstructions(list(run(1, "r1")));
        assertEquals("r1", core.peekNext().get().runId);
        core.onInstructions(list(forRun(2, "cancelRun", "r1")));
        assertFalse(core.startRun("r1"));
        assertFalse(core.failBeforeStart("r1", new Reason("SCENARIO_INVALID", "x", null)));
    }

    @Test
    void peekNextIsEmptyWhileRunning() {
        core.onInstructions(list(run(1, "r1"), run(2, "r2")));
        core.startRun("r1");
        assertFalse(core.peekNext().isPresent());
        assertEquals("r1", core.currentRunId().get());
        assertEquals(List.of("r2"), core.queuedRunIds());
    }

    @Test
    void finishRunAdvancesQueue() {
        core.onInstructions(list(run(1, "r1"), run(2, "r2"), run(3, "r3")));
        core.startRun("r1");
        core.finishRun("r1", RunState.SUCCEEDED, null);
        assertEquals("r2", core.peekNext().get().runId);
        core.startRun("r2");
        core.finishRun("r2", RunState.UNKNOWN, new Reason("POSTCONDITION_UNCONFIRMED", "m", "load"));
        assertEquals("r3", core.peekNext().get().runId);
        assertFalse(core.blocked());
    }

    @Test
    void failBeforeStartSkipsRunning() {
        core.onInstructions(list(run(1, "r1")));
        assertTrue(core.failBeforeStart("r1", new Reason("SCENARIO_INVALID", "The scenario is not valid.", null)));
        assertEquals(List.of("runStateChanged r1 QUEUED", "runStateChanged r1 FAILED SCENARIO_INVALID"), events(core));
    }

    @Test
    void stepEventsCarryIndexAndOutcome() throws Exception {
        core.onInstructions(list(run(1, "r1")));
        core.startRun("r1");
        core.stepStarted("r1", "ready", 0);
        clock.advance(121);
        core.stepFinished("r1", "ready", 0, "OK", 121, null);
        core.finishRun("r1", RunState.SUCCEEDED, null);
        JsonNode example = Json.MAPPER.readTree(ContractExamplesTest.contractRoot()
                .resolve("examples/valid/events.request/run-succeeded.json").toFile()).get("events");
        List<JsonNode> mine = core.pendingEvents(10);
        assertEquals(example.size(), mine.size());
        for (int i = 0; i < mine.size(); i++)
            assertEquals(fieldNames(example.get(i)), fieldNames(mine.get(i)), "event " + i);
        assertEquals("2026-12-04T00:00:00.121Z", mine.get(3).get("time").asText());
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names.stream().sorted().collect(Collectors.toList());
    }

    @Test
    void assignmentChangeCancelsQueuedRuns() {
        core.syncDone();
        core.onInstructions(list(run(1, "r1"), run(2, "r2"), run(3, "r3")));
        core.startRun("r1");
        int before = events(core).size();
        core.onAssignment(ASSIGNED);
        assertEquals(before, events(core).size());
        assertFalse(core.syncRequested());
        core.onAssignment(new Assignment("E1", "M", "SUB"));
        List<String> all = events(core);
        assertEquals(List.of("runStateChanged r2 CANCELED ASSIGNMENT_CHANGED",
                "runStateChanged r3 CANCELED ASSIGNMENT_CHANGED"), all.subList(before, all.size()));
        assertEquals("r1", core.currentRunId().get());
        assertTrue(core.syncRequested());
        assertEquals("SUB", core.assignment().get().pcRole);
    }

    @Test
    void blockingCancelsQueuedRuns() {
        core.onInstructions(list(run(1, "r1")));
        core.setBlocked(true);
        assertEquals("runStateChanged r1 CANCELED AGENT_BLOCKED", events(core).get(1));
        assertTrue(core.blocked());
        core.setBlocked(false);
        assertFalse(core.blocked());
    }

    @Test
    void ackDropsEvents() {
        core.onInstructions(list(run(1, "r1"), run(2, "r2"), run(3, "r3")));
        core.onEventsAcked(2);
        assertEquals(List.of("runStateChanged r3 QUEUED"), events(core));
        core.onEventsAcked(1);
        core.onEventsAcked(2);
        assertEquals(1, events(core).size());
        assertEquals(1, core.pendingEvents(1).size());
    }

    @Test
    void localStopStopsCurrentAndCancelsQueued() {
        core.onInstructions(list(run(1, "r1"), run(2, "r2"), run(3, "r3")));
        core.startRun("r1");
        int before = events(core).size();
        core.localStop();
        assertEquals("LOCAL_STOP_REQUESTED", core.stopRequestCode("r1").get());
        List<String> all = events(core);
        assertEquals(List.of("runStateChanged r2 CANCELED LOCAL_STOP_REQUESTED",
                "runStateChanged r3 CANCELED LOCAL_STOP_REQUESTED"), all.subList(before, all.size()));
        core.onInstructions(list(run(4, "r4")));
        assertEquals(List.of("r4"), core.queuedRunIds());
        core.finishRun("r1", RunState.STOPPED, new Reason("LOCAL_STOP_REQUESTED", "m", "load"));
        assertEquals("r4", core.peekNext().get().runId);
    }

    @Test
    void localStopWithNothingRunningIsNoop() throws Exception {
        long size = java.nio.file.Files.size(dir.resolve("journal.ndjson"));
        core.localStop();
        assertTrue(events(core).isEmpty());
        assertEquals(size, java.nio.file.Files.size(dir.resolve("journal.ndjson")));
    }

    @Test
    void sameSeqFromTwoThreadsIsAppliedOnce() throws Exception {
        ArrayNode batch = Json.MAPPER.createArrayNode();
        for (int i = 1; i <= 50; i++) batch.add(run(i, "r" + i));
        CountDownLatch start = new CountDownLatch(1);
        Thread[] threads = new Thread[2];
        for (int t = 0; t < 2; t++) {
            threads[t] = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                core.onInstructions(batch.deepCopy());
            });
            threads[t].start();
        }
        start.countDown();
        for (Thread thread : threads) thread.join();
        assertEquals(50, core.instructionCursor());
        assertEquals(50, events(core).stream().filter(text -> text.endsWith("QUEUED")).count());
        assertEquals(50, events(core).size());
    }

    @Test
    void identityResetClearsCursorAndEventsButKeepsRunIds() {
        core.recordIdentity("agent-1");
        core.onInstructions(list(run(1, "r1")));
        core.resetIdentity(null);
        assertEquals(0, core.instructionCursor());
        assertTrue(events(core).isEmpty());
        assertFalse(core.agentId().isPresent());
        core.onInstructions(list(run(1, "r1")));
        assertEquals(List.of("instructionRejected 1 DUPLICATE_RUN"), events(core));
        assertEquals(1, core.pendingEvents(1).get(0).get("eventSeq").asLong());
    }

    @Test
    void syncAndRestartWorkerInstructionsSetFlags() {
        core.syncDone();
        core.onInstructions(list(instr(1, "syncScenarios"), instr(2, "restartWorker")));
        assertTrue(core.syncRequested());
        assertTrue(core.restartWorkerRequested());
        core.syncDone();
        core.restartWorkerDone();
        assertFalse(core.syncRequested());
        assertFalse(core.restartWorkerRequested());
        assertTrue(events(core).isEmpty());
    }

    @Test
    void workerAndScenarioEvents() {
        core.workerRestarted("CRASH");
        core.scenarioSynced("recipe-load", 3, CoreFixture.SHA);
        assertEquals(List.of("workerRestarted CRASH", "scenarioSynced"), events(core));
    }

    @Test
    void everyEmittedEventIsSchemaValid() throws Exception {
        // Runs a representative mix here so the check does not depend on test order.
        core.onInstructions(list(run(1, "r1"), run(2, "r1"), instr(3, "futureThing"), run(4, "r2")));
        core.startRun("r1");
        core.stepStarted("r1", "a", 0);
        core.dispatched("r1", "a", true);
        core.stepFinished("r1", "a", 0, "UNKNOWN", 5, new Reason("TIMEOUT", "The worker did not answer.", null));
        core.finishRun("r1", RunState.UNKNOWN, new Reason("TIMEOUT", "The worker did not answer.", "a"));
        core.localStop();
        core.workerRestarted("UNRESPONSIVE");
        core.scenarioSynced("s", 1, CoreFixture.SHA);
        List<JsonNode> all = new ArrayList<>(core.pendingEvents(100000));
        synchronized (EMITTED) {
            all.addAll(EMITTED);
        }
        for (JsonNode event : all) {
            ObjectNode body = Json.MAPPER.createObjectNode();
            body.putArray("events").add(event);
            assertTrue(ContractExamplesTest.schemaFor("events.request").validate(body).isEmpty(), event.toString());
        }
    }

    @Test
    void listenerRunsAfterEachCommittedLine() {
        int[] calls = {0};
        core.onChange(() -> calls[0]++);
        core.onInstructions(list(run(1, "r1"), run(2, "r2")));
        assertEquals(2, calls[0]);
        // Nothing is written for an instruction that was already recorded.
        core.onInstructions(list(run(1, "r1")));
        core.onAssignment(ASSIGNED);
        assertEquals(2, calls[0]);
    }

    @Test
    void resetIdentityCancelsQueuedRuns() {
        core.onAssignment(ASSIGNED);
        core.recordIdentity("agent-1");
        core.onInstructions(list(run(1, "r1"), run(2, "r2")));
        core.resetIdentity(null);
        assertTrue(core.queuedRunIds().isEmpty());
        assertFalse(core.agentId().isPresent());
        assertEquals(0, core.instructionCursor());
        // Reports of the old identity are not sent under a new one.
        assertTrue(events(core).isEmpty());
        // The run IDs stay known.
        core.onInstructions(list(run(1, "r1")));
        assertEquals(List.of("instructionRejected 1 DUPLICATE_RUN"), events(core));
    }

    @Test
    void pollStateFollowsTheCore() {
        assertEquals("IDLE", core.pollState());
        core.onAssignment(ASSIGNED);
        core.onInstructions(list(run(1, "r1")));
        assertEquals("IDLE", core.pollState());
        core.startRun("r1");
        assertEquals("RUNNING", core.pollState());
        core.setBlocked(true);
        assertEquals("BLOCKED", core.pollState());
    }

    @Test
    void answersForADroppedIdentityAreIgnored() {
        core.recordIdentity("agent-1");
        long before = core.identityEpoch();
        core.onInstructions(list(run(1, "r1")));
        core.resetIdentity(null);
        core.workerRestarted("CRASH");
        // A late answer to the old agent must not touch the new agent's numbering.
        core.onEventsAcked(before, 5);
        core.onInstructions(before, list(run(1, "r9")));
        assertEquals(1, core.pendingEvents(10).size());
        assertEquals(0, core.instructionCursor());
        core.onEventsAcked(core.identityEpoch(), 1);
        core.onInstructions(core.identityEpoch(), list(run(1, "r9")));
        assertEquals(1, core.instructionCursor());
    }
}
