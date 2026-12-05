package dev.desktop.supervisor;

import static dev.desktop.supervisor.CoreFixture.forRun;
import static dev.desktop.supervisor.CoreFixture.instr;
import static dev.desktop.supervisor.CoreFixture.list;
import static dev.desktop.supervisor.LoopFixture.await;
import static dev.desktop.supervisor.Scenarios.click;
import static dev.desktop.supervisor.Scenarios.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunLoopTest {
    @TempDir
    Path dir;
    private final FakeWorker worker = new FakeWorker();
    private final FakeProcessTable processes = new FakeProcessTable().add(10, "EqMain.exe");
    private final byte[] scenario = Scenarios.bytes(Scenarios.scenario(click("go", "invoke",
            target("EqMain.exe", "Main", "Load"))));
    private final String sha = ScenarioStore.sha256Hex(scenario);
    private final List<Boolean> syncsDuringARun = new ArrayList<>();
    private AgentCore core;
    private ScenarioStore store;
    private ScenarioFetcher fetcher = (id, version) -> Optional.empty();
    private Thread thread;

    @BeforeEach
    void setUp() throws Exception {
        core = AgentCore.open(dir.resolve("state"), Clock.systemUTC());
        core.onAssignment(CoreFixture.ASSIGNED);
        store = new ScenarioStore(dir.resolve("state").resolve("scenarios"));
        store.save("s", 1, scenario, sha);
        String main = worker.addWindow(10, "Main");
        worker.addElement(main, Map.of("name", "Load", "role", "Button"));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (thread != null) {
            thread.interrupt();
            thread.join(5000);
        }
        core.close();
    }

    private void startLoop() {
        RunLoop loop = new RunLoop(core, store, (id, version) -> fetcher.fetch(id, version), () -> {
            synchronized (syncsDuringARun) {
                syncsDuringARun.add(core.currentRunId().isPresent());
            }
            return true;
        }, worker, processes, () -> false, Clock.systemUTC(), Thread::sleep);
        core.onChange(loop::wake);
        thread = new Thread(loop, "run");
        thread.setDaemon(true);
        thread.start();
    }

    private ObjectNode run(long seq, String runId, int version) {
        ObjectNode node = instr(seq, "runScenario").put("runId", runId).put("scenarioId", "s").put("version", version)
                .put("sha256", sha);
        node.putObject("params");
        return node;
    }

    private List<String> events(String runId) {
        return CoreFixture.events(core).stream().filter(e -> e.contains(" " + runId + " ")).collect(Collectors.toList());
    }

    private boolean ended(String runId, String state) throws InterruptedException {
        return await(() -> events(runId).stream().anyMatch(e -> e.startsWith("runStateChanged " + runId + " " + state)), 5000);
    }

    @Test
    void runsQueuedRunsInOrder() throws Exception {
        core.onInstructions(list(run(1, "r1", 1), run(2, "r2", 1)));
        startLoop();
        assertTrue(ended("r2", "SUCCEEDED"));
        assertTrue(ended("r1", "SUCCEEDED"));
        assertEquals(List.of("r1:0:x", "r2:0:x"),
                worker.acts().stream().map(act -> act.get("id").asText()).collect(Collectors.toList()));
    }

    @Test
    void preflightFailureFailsWithoutSteps() throws Exception {
        core.onInstructions(list(run(1, "r1", 2), run(2, "r2", 1)));
        startLoop();
        assertTrue(ended("r2", "SUCCEEDED"));
        assertEquals(List.of("runStateChanged r1 QUEUED", "runStateChanged r1 FAILED SCENARIO_UNAVAILABLE"), events("r1"));
        assertEquals(1, worker.acts().size());
    }

    @Test
    void canceledWhileCheckingIsNotStarted() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        byte[] second = Scenarios.bytes(((ObjectNode) Json.MAPPER.readTree(scenario)).put("version", 2));
        fetcher = (id, version) -> {
            asked.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return Optional.of(second);
        };
        ObjectNode instruction = run(1, "r1", 2).put("sha256", ScenarioStore.sha256Hex(second));
        core.onInstructions(list(instruction));
        startLoop();
        assertTrue(asked.await(5, TimeUnit.SECONDS));
        core.onInstructions(list(forRun(2, "cancelRun", "r1")));
        release.countDown();
        core.onInstructions(list(run(3, "r3", 1)));
        assertTrue(ended("r3", "SUCCEEDED"));
        assertEquals(List.of("runStateChanged r1 QUEUED", "runStateChanged r1 CANCELED CANCEL_REQUESTED"), events("r1"));
        assertEquals(1, worker.acts().size());
    }

    @Test
    void syncRunsBetweenRunsNotDuringOne() throws Exception {
        worker.onAct(act -> {
            // A sync request that arrives in the middle of a run.
            core.onInstructions(list(instr(2, "syncScenarios")));
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        core.onInstructions(list(run(1, "r1", 1)));
        startLoop();
        assertTrue(ended("r1", "SUCCEEDED"));
        assertTrue(await(() -> {
            synchronized (syncsDuringARun) {
                return syncsDuringARun.size() == 2;
            }
        }, 5000));
        assertEquals(List.of(false, false), syncsDuringARun);
    }

    @Test
    void unexpectedFailureClosesTheRunAsUnknown() throws Exception {
        boolean[] thrown = {false};
        worker.onRead(request -> {
            if (!thrown[0]) {
                thrown[0] = true;
                throw new IllegalStateException("boom");
            }
        });
        core.onInstructions(list(run(1, "r1", 1), run(2, "r2", 1)));
        startLoop();
        assertTrue(ended("r2", "SUCCEEDED"));
        List<String> first = events("r1");
        assertEquals("runStateChanged r1 UNKNOWN INTERNAL_ERROR", first.get(first.size() - 1));
        assertTrue(thread.isAlive());
    }

    @Test
    void journalFailureStopsRunning() throws Exception {
        core.onInstructions(list(run(1, "r1", 1)));
        core.failJournalForTest();
        startLoop();
        Thread.sleep(700);
        assertTrue(worker.acts().isEmpty());
        assertTrue(thread.isAlive());
        assertFalse(core.currentRunId().isPresent());
    }

    @Test
    void shutdownDuringTheCheckLeavesTheRunQueued() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        fetcher = (id, version) -> {
            asked.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                // What ScenarioSync.fetch does when the supervisor shuts down.
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException();
            }
            return Optional.empty();
        };
        core.onInstructions(list(run(1, "r1", 2)));
        startLoop();
        assertTrue(asked.await(5, TimeUnit.SECONDS));
        thread.interrupt();
        thread.join(5000);
        assertFalse(thread.isAlive());
        assertEquals(List.of("r1"), core.queuedRunIds());
        assertEquals(List.of("runStateChanged r1 QUEUED"), events("r1"));
    }
}
