package dev.desktop.supervisor;

import static dev.desktop.supervisor.LoopFixture.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import dev.desktop.mockserver.TestCertificate;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SupervisorTest {
    @TempDir
    Path dir;
    private SupervisorFixture fixture;

    @BeforeEach
    void setUp() throws Exception {
        fixture = new SupervisorFixture(dir);
    }

    @AfterEach
    void tearDown() {
        fixture.close();
    }

    private List<String> of(List<String> events, String runId) {
        return events.stream().filter(e -> e.contains(" " + runId + " ")).collect(Collectors.toList());
    }

    @Test
    void runsAScenarioEndToEnd() throws Exception {
        String agent = fixture.start();
        fixture.run(agent, "r1");
        assertTrue(fixture.awaitState(agent, "r1", "SUCCEEDED"));
        assertEquals(List.of("runStateChanged r1 QUEUED", "runStateChanged r1 RUNNING", "stepStarted r1 first",
                "stepFinished r1 first OK", "stepStarted r1 second", "stepFinished r1 second OK",
                "runStateChanged r1 SUCCEEDED"), of(fixture.received(agent), "r1"));
        assertEquals(2, fixture.worker.acts().size());
        assertEquals(List.of(), fixture.server.contractViolations());
        assertTrue(await(() -> fixture.supervisor.core().pendingEvents(10).isEmpty(), 5000));
        // The scenario was stored by the start-up sync and reported.
        assertTrue(fixture.received(agent).stream().anyMatch(e -> e.startsWith("scenarioSynced")));
    }

    @Test
    void stopRunStopsBetweenSteps() throws Exception {
        String agent = fixture.start();
        fixture.worker.onAct(act -> {
            fixture.server.stopRun(agent, "r1");
            try {
                await(() -> fixture.supervisor.core().stopRequested("r1"), 5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        fixture.run(agent, "r1");
        assertTrue(fixture.awaitState(agent, "r1", "STOPPED"));
        List<String> events = of(fixture.received(agent), "r1");
        assertEquals("runStateChanged r1 STOPPED STOP_REQUESTED", events.get(events.size() - 1));
        assertEquals(1, fixture.worker.acts().size());
    }

    /** Acceptance 5: reports of runs that ended while the server was away arrive in order, once. */
    @Test
    void reportsSurviveAServerOutage() throws Exception {
        String agent = fixture.start();
        boolean[] paused = {false};
        fixture.worker.onAct(act -> {
            if (!paused[0]) {
                paused[0] = true;
                fixture.server.pause();
            }
        });
        fixture.run(agent, "r1");
        fixture.run(agent, "r2");
        AgentCore core = fixture.supervisor.core();
        assertTrue(await(() -> CoreFixture.events(core).contains("runStateChanged r2 SUCCEEDED"), 10000));
        int before = fixture.server.events(agent).size();
        fixture.server.resume();
        assertTrue(fixture.awaitState(agent, "r2", "SUCCEEDED"));
        assertTrue(await(() -> core.pendingEvents(10).isEmpty(), 10000));
        List<Long> seqs = new ArrayList<>();
        for (JsonNode event : fixture.server.events(agent)) seqs.add(event.get("eventSeq").asLong());
        for (int i = 0; i < seqs.size(); i++) assertEquals(i + 1, seqs.get(i));
        assertTrue(seqs.size() > before);
        for (String run : List.of("r1", "r2")) {
            List<String> events = of(fixture.received(agent), run);
            assertEquals(7, events.size(), events.toString());
            assertEquals("runStateChanged " + run + " SUCCEEDED", events.get(6));
        }
        assertEquals(List.of(), fixture.server.contractViolations());
    }

    /** Acceptance 6: an instruction the server keeps sending is carried out once. */
    @Test
    void repeatedInstructionRunsOnce() throws Exception {
        String agent = fixture.start();
        fixture.server.skipCursor(true);
        fixture.run(agent, "r1");
        assertTrue(fixture.awaitState(agent, "r1", "SUCCEEDED"));
        int polls = fixture.server.pollCount(agent);
        assertTrue(await(() -> fixture.server.pollCount(agent) > polls + 5, 5000));
        fixture.server.skipCursor(false);
        assertEquals(2, fixture.worker.acts().size());
        assertEquals(1, fixture.received(agent).stream().filter(e -> e.equals("runStateChanged r1 RUNNING")).count());
        assertFalse(fixture.received(agent).stream().anyMatch(e -> e.startsWith("instructionRejected")));
    }

    /** Acceptance 4: a killed supervisor reports the interrupted run once and goes on with the queue. */
    @Test
    void killedSupervisorReportsOnce() throws Exception {
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), SupervisorChild.class.getName(),
                fixture.server.url().toString(), TestCertificate.shared().pem().toString(),
                fixture.keyFile.toString(), fixture.stateDir.toString()).redirectErrorStream(true).start();
        String agent;
        try {
            assertTrue(fixture.server.awaitAgents(1, 20000));
            agent = fixture.server.lastAgentId();
            fixture.server.assign(agent, "E1", "M", "MAIN");
            for (String run : List.of("r1", "r2", "r3")) fixture.run(agent, run);
            BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
            String line;
            boolean acting = false;
            while ((line = out.readLine()) != null) {
                if (line.startsWith("ACT r1:0:x")) {
                    acting = true;
                    break;
                }
            }
            assertTrue(acting, "the child never handed an action to its worker");
            // The hand-over was recorded before the worker was called; reports may still be on their way.
            assertTrue(fixture.server.awaitEvent(agent, e -> e.path("type").asText().equals("stepStarted"), 10000));
        } finally {
            child.destroyForcibly();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
        }

        assertEquals(agent, fixture.start());
        assertTrue(fixture.awaitState(agent, "r3", "SUCCEEDED"));
        List<String> events = fixture.received(agent);
        assertEquals(List.of("runStateChanged r1 QUEUED", "runStateChanged r1 RUNNING", "stepStarted r1 first",
                "runStateChanged r1 UNKNOWN AGENT_RESTARTED"), of(events, "r1"));
        for (String run : List.of("r2", "r3")) {
            List<String> own = of(events, run);
            assertEquals("runStateChanged " + run + " SUCCEEDED", own.get(own.size() - 1));
            assertEquals(1, own.stream().filter(e -> e.endsWith("RUNNING")).count());
        }
        // The new worker received nothing for the interrupted run.
        assertFalse(fixture.worker.acts().stream().anyMatch(act -> act.get("id").asText().startsWith("r1:")));
        assertEquals(List.of(), fixture.server.contractViolations());
    }

    /** Acceptance 8: from the server having an instruction to the agent having it on disk. */
    @Test
    void deliveryIsUnderOneSecond() throws Exception {
        String agent = fixture.start();
        long slowest = 0;
        long total = 0;
        for (int i = 0; i < 100; i++) {
            long seq = fixture.server.cancelRun(agent, "none-" + i);
            assertTrue(await(() -> fixture.server.deliveryMillis(agent, seq) >= 0, 5000), "instruction " + seq);
            long took = fixture.server.deliveryMillis(agent, seq);
            slowest = Math.max(slowest, took);
            total += took;
        }
        System.out.println("delivery of 100 instructions: slowest " + slowest + " ms, mean " + total / 100 + " ms");
        assertTrue(slowest < 1000, "slowest delivery " + slowest + " ms");
    }

    @Test
    void revokedTokenWaitsForTheRunningRun() throws Exception {
        String agent = fixture.start();
        boolean[] revoked = {false};
        fixture.worker.onAct(act -> {
            if (revoked[0]) return;
            revoked[0] = true;
            try {
                await(() -> fixture.supervisor.core().queuedRunIds().contains("r2"), 10000);
                fixture.server.revoke(agent);
                // The agent has seen the revocation while this run is still in its first step.
                await(() -> fixture.supervisor.core().blocked(), 10000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        fixture.run(agent, "r1");
        fixture.run(agent, "r2");
        assertTrue(fixture.server.awaitAgents(2, 20000));
        String journal = new String(java.nio.file.Files.readAllBytes(fixture.stateDir.resolve("journal.ndjson")),
                StandardCharsets.UTF_8);
        assertTrue(journal.contains("\"runId\":\"r1\",\"state\":\"SUCCEEDED\""), "r1 ran to its end");
        assertTrue(journal.contains("\"runId\":\"r2\",\"state\":\"CANCELED\""), "r2 was canceled");
        assertTrue(journal.contains("AGENT_BLOCKED"));
        assertTrue(journal.indexOf("\"state\":\"SUCCEEDED\"") < journal.indexOf("identityReset"));
        assertEquals(2, fixture.worker.acts().size());
        String renewed = fixture.server.lastAgentId();
        assertTrue(fixture.server.awaitPoll(renewed, poll -> poll.get("state").asText().equals("IDLE"), 10000));
        assertEquals(0, fixture.server.lastPoll(renewed).get("instructionCursor").asLong());
        Thread.sleep(500);
        // Reports that the old agent could not send are not sent under the new identity.
        assertFalse(fixture.received(renewed).stream().anyMatch(e -> e.contains(" r1 ") || e.contains(" r2 ")));
    }

    @Test
    void corruptJournalOnlyPolls() throws Exception {
        String agent = fixture.start();
        fixture.run(agent, "r1");
        assertTrue(fixture.awaitState(agent, "r1", "SUCCEEDED"));
        assertTrue(await(() -> fixture.supervisor.core().pendingEvents(10).isEmpty(), 5000));
        fixture.supervisor.close();
        Path journal = fixture.stateDir.resolve("journal.ndjson");
        List<String> lines = new ArrayList<>(java.nio.file.Files.readAllLines(journal));
        lines.set(2, "{\"damaged");
        java.nio.file.Files.write(journal, (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
        long size = java.nio.file.Files.size(journal);

        fixture.worker = SupervisorFixture.newWorker();
        assertEquals(agent, fixture.start());
        assertTrue(fixture.server.awaitPoll(agent, poll -> poll.get("state").asText().equals("BLOCKED"), 10000));
        long cursor = fixture.server.lastPoll(agent).get("instructionCursor").asLong();
        int reportRequests = fixture.server.eventRequestCount(agent);
        int polls = fixture.server.pollCount(agent);
        fixture.run(agent, "r2");
        assertTrue(await(() -> fixture.server.pollCount(agent) >= polls + 2, 15000));
        // A halted agent must not hammer a server that answers at once.
        int counted = fixture.server.pollCount(agent);
        Thread.sleep(2500);
        assertTrue(fixture.server.pollCount(agent) - counted <= 3, "polls in 2.5 s: " + (fixture.server.pollCount(agent) - counted));
        assertEquals(cursor, fixture.server.lastPoll(agent).get("instructionCursor").asLong());
        assertEquals(reportRequests, fixture.server.eventRequestCount(agent));
        assertTrue(fixture.worker.acts().isEmpty());
        assertEquals(size, java.nio.file.Files.size(journal));
    }

    @Test
    void assignmentChangeCancelsQueuedAndResyncs() throws Exception {
        String agent = fixture.start();
        assertTrue(fixture.server.awaitEvent(agent, e -> e.path("type").asText().equals("scenarioSynced"), 10000));
        com.fasterxml.jackson.databind.node.ObjectNode other = (com.fasterxml.jackson.databind.node.ObjectNode)
                Json.MAPPER.readTree(SupervisorFixture.TWO_CLICKS);
        fixture.server.addScenario(Scenarios.bytes(other.put("scenarioId", "other").put("equipmentModel", "M2")));
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        boolean[] held = {false};
        fixture.worker.onAct(act -> {
            if (held[0]) return;
            held[0] = true;
            fixture.server.assign(agent, "E2", "M2", "MAIN");
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        fixture.run(agent, "r1");
        fixture.run(agent, "r2");
        assertTrue(fixture.awaitState(agent, "r2", "CANCELED"));
        release.countDown();
        // The run that was in progress goes on to its end.
        assertTrue(fixture.awaitState(agent, "r1", "SUCCEEDED"));
        assertTrue(fixture.received(agent).contains("runStateChanged r2 CANCELED ASSIGNMENT_CHANGED"));
        assertTrue(fixture.server.awaitEvent(agent, e -> e.path("scenarioId").asText().equals("other"), 10000));
        assertTrue(await(() -> !java.nio.file.Files.exists(fixture.stateDir.resolve("scenarios/s/1.json")), 5000));
        assertEquals(List.of(), fixture.server.contractViolations());
    }
}
