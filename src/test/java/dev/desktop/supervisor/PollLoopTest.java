package dev.desktop.supervisor;

import static dev.desktop.supervisor.LoopFixture.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PollLoopTest {
    @TempDir
    Path dir;
    private LoopFixture fixture;

    @BeforeEach
    void start() throws Exception {
        fixture = new LoopFixture(dir);
    }

    @AfterEach
    void stop() throws Exception {
        fixture.close();
    }

    private void go() throws Exception {
        fixture.open();
        fixture.startPolling();
        assertTrue(fixture.server.awaitAgents(1, 5000));
        assertTrue(fixture.server.awaitPoll(fixture.server.lastAgentId(), poll -> true, 5000));
    }

    private List<String> events() {
        return CoreFixture.events(fixture.core);
    }

    @Test
    void registersThenPolls() throws Exception {
        go();
        assertEquals("agent-1", fixture.identities.read().orElseThrow().agentId);
        assertTrue(await(() -> fixture.core.agentId().isPresent(), 2000));
        assertEquals("agent-1", fixture.core.agentId().orElseThrow());
        JsonNode poll = fixture.server.lastPoll("agent-1");
        assertEquals("IDLE", poll.get("state").asText());
        assertEquals("UP", poll.get("worker").asText());
        assertTrue(poll.get("currentRunId").isNull());
        assertEquals(1, poll.get("waitSeconds").asInt());
    }

    @Test
    void deliversInstructionsAndAdvancesCursor() throws Exception {
        go();
        for (String run : List.of("a", "b", "c")) fixture.server.cancelRun("agent-1", run);
        assertTrue(fixture.server.awaitPoll("agent-1", poll -> poll.get("instructionCursor").asLong() == 3, 5000));
        assertEquals(3, fixture.core.instructionCursor());
    }

    @Test
    void duplicateDeliveryRunsOnce() throws Exception {
        go();
        fixture.server.assign("agent-1", "CVD-03", "ModelX", "MAIN");
        fixture.server.skipCursor(true);
        fixture.server.runScenario("agent-1", "r1", "recipe-load", 3, Map.of());
        int before = fixture.server.pollCount("agent-1");
        assertTrue(await(() -> fixture.server.pollCount("agent-1") > before + 5, 5000));
        fixture.server.skipCursor(false);
        assertEquals(List.of("runStateChanged r1 QUEUED"), events());
        assertEquals(List.of("r1"), fixture.core.queuedRunIds());
    }

    @Test
    void assignmentChangeIsApplied() throws Exception {
        go();
        fixture.server.assign("agent-1", "CVD-03", "ModelX", "MAIN");
        assertTrue(await(() -> fixture.core.assignment().isPresent(), 5000));
        assertEquals("ModelX", fixture.core.assignment().orElseThrow().equipmentModel);
        fixture.server.unassign("agent-1");
        assertTrue(await(() -> !fixture.core.assignment().isPresent(), 5000));
    }

    @Test
    void machineMismatchBlocksAndRecovers() throws Exception {
        go();
        fixture.server.assign("agent-1", "CVD-03", "ModelX", "MAIN");
        fixture.server.runScenario("agent-1", "r1", "recipe-load", 3, Map.of());
        assertTrue(await(() -> fixture.core.queuedRunIds().contains("r1"), 5000));
        fixture.server.mismatch("agent-1", true);
        assertTrue(fixture.server.awaitPoll("agent-1", poll -> poll.get("state").asText().equals("BLOCKED"), 8000));
        assertEquals("runStateChanged r1 CANCELED AGENT_BLOCKED", events().get(events().size() - 1));
        fixture.server.mismatch("agent-1", false);
        assertTrue(fixture.server.awaitPoll("agent-1", poll -> poll.get("state").asText().equals("IDLE"), 8000));
    }

    @Test
    void revokedTokenReRegisters() throws Exception {
        go();
        fixture.server.cancelRun("agent-1", "a");
        assertTrue(fixture.server.awaitPoll("agent-1", poll -> poll.get("instructionCursor").asLong() == 1, 5000));
        fixture.server.revoke("agent-1");
        assertTrue(fixture.server.awaitAgents(2, 8000));
        assertTrue(fixture.server.awaitPoll("agent-2", poll -> true, 5000));
        assertEquals(0, fixture.server.lastPoll("agent-2").get("instructionCursor").asLong());
        assertEquals("agent-2", fixture.identities.read().orElseThrow().agentId);
        assertTrue(await(() -> "agent-2".equals(fixture.core.agentId().orElse(null)), 2000));
        assertTrue(fixture.server.awaitPoll("agent-2", poll -> poll.get("state").asText().equals("IDLE"), 8000));
    }

    @Test
    void identityFileWithoutJournalIdentityReRegisters() throws Exception {
        fixture.identities.write(new Identity("agent-old", "tok_0123456789abcdef0123456789abcdef", "guid-1"));
        go();
        assertEquals("agent-1", fixture.identities.read().orElseThrow().agentId);
        assertEquals(List.of("agent-1"), fixture.server.agentIds());
    }

    @Test
    void journalIdentityWithoutFileReRegisters() throws Exception {
        go();
        fixture.server.cancelRun("agent-1", "a");
        assertTrue(await(() -> fixture.core.instructionCursor() == 1, 5000));
        fixture.stopThreads();
        fixture.core.close();
        fixture.identities.delete();
        fixture.open();
        // The old cursor must not be shown to a server that will number instructions from 1 again.
        assertEquals(0, fixture.core.instructionCursor());
        fixture.startPolling();
        assertTrue(fixture.server.awaitAgents(2, 5000));
    }

    @Test
    void pollRequestIsSchemaValid() throws Exception {
        go();
        fixture.server.assign("agent-1", "CVD-03", "ModelX", "MAIN");
        for (int i = 0; i < 3; i++) fixture.server.runScenario("agent-1", "r" + i, "recipe-load", 3, Map.of());
        assertTrue(fixture.server.awaitPoll("agent-1", poll -> poll.get("queuedRunIds").size() == 3, 5000));
        assertEquals(List.of(), fixture.server.contractViolations());
        assertEquals(List.of("r0", "r1", "r2"), fixture.core.queuedRunIds().stream().collect(Collectors.toList()));
    }

    @Test
    void retriesAfterServerPause() throws Exception {
        go();
        fixture.server.pause();
        Thread.sleep(1500);
        fixture.server.resume();
        int before = fixture.server.pollCount("agent-1");
        assertTrue(await(() -> fixture.server.pollCount("agent-1") > before, 8000));
        assertEquals(List.of("agent-1"), fixture.server.agentIds());
    }

    @Test
    void malformedInstructionIsRejectedAndTheNextOneIsHandled() throws Exception {
        go();
        fixture.server.enqueueRaw("agent-1", Json.MAPPER.createObjectNode().put("type", "stopRun")
                .put("issuedAt", "2026-12-05T00:00:00Z"));
        fixture.server.cancelRun("agent-1", "a");
        assertTrue(fixture.server.awaitPoll("agent-1", poll -> poll.get("instructionCursor").asLong() == 2, 5000));
        assertEquals(List.of("instructionRejected 1 INVALID_INSTRUCTION"), events());
    }

    @Test
    void journalFailureWhileBlockingKeepsThePollLoopAlive() throws Exception {
        go();
        fixture.core.failJournalForTest();
        fixture.server.mismatch("agent-1", true);
        assertTrue(await(() -> fixture.core.journalFailed(), 10000));
        fixture.server.mismatch("agent-1", false);
        // The write of "blocked" failed; the loop must go on polling and say BLOCKED.
        assertTrue(fixture.server.awaitPoll("agent-1", poll -> poll.get("state").asText().equals("BLOCKED"), 10000));
        int polls = fixture.server.pollCount("agent-1");
        assertTrue(await(() -> fixture.server.pollCount("agent-1") > polls, 10000));
    }

    @Test
    void identityFromAnotherMachineIsNotUsed() throws Exception {
        go();
        fixture.server.cancelRun("agent-1", "a");
        assertTrue(await(() -> fixture.core.instructionCursor() == 1, 5000));
        fixture.stopThreads();
        fixture.core.close();
        Identity own = fixture.identities.read().orElseThrow();
        // A disk image copied to another PC carries a consistent identity file and journal.
        fixture.identities.write(new Identity(own.agentId, own.token, "another-machine"));
        fixture.open();
        assertEquals(0, fixture.core.instructionCursor());
        fixture.startPolling();
        assertTrue(fixture.server.awaitAgents(2, 5000));
    }
}
