package dev.desktop.supervisor;

import static dev.desktop.supervisor.Scenarios.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ConditionEvaluatorTest {
    private final FakeWorker worker = new FakeWorker();
    private final FakeProcessTable processes = new FakeProcessTable().add(10, "P.exe");
    private final ManualClock clock = new ManualClock();
    private final TreeMap<Long, Runnable> schedule = new TreeMap<>();
    private long elapsed;
    private int sleeps;
    private final Sleeper sleeper = ms -> {
        sleeps++;
        clock.advance(ms);
        elapsed += ms;
        while (!schedule.isEmpty() && schedule.firstKey() <= elapsed) schedule.pollFirstEntry().getValue().run();
    };
    private final ConditionEvaluator evaluator =
            new ConditionEvaluator(new TargetResolver(worker, processes), clock, sleeper);
    private String window;

    @BeforeEach
    void screen() {
        window = worker.addWindow(10, "W");
    }

    private static RunPlan.Condition condition(String state, ObjectNode target) {
        return Scenarios.plan(Scenarios.check("a", Scenarios.condition(state, target))).steps.get(0).condition;
    }

    private ConditionEvaluator.Verdict check(String state, ObjectNode target) throws Exception {
        return evaluator.check(condition(state, target));
    }

    @Test
    void existsAndAbsent() throws Exception {
        assertEquals(ConditionEvaluator.Verdict.FALSE, check("exists", target("P.exe", "W", "Go")));
        assertEquals(ConditionEvaluator.Verdict.TRUE, check("absent", target("P.exe", "W", "Go")));
        worker.addElement(window, Map.of("name", "Go"));
        assertEquals(ConditionEvaluator.Verdict.TRUE, check("exists", target("P.exe", "W", "Go")));
        assertEquals(ConditionEvaluator.Verdict.FALSE, check("absent", target("P.exe", "W", "Go")));
    }

    @Test
    void absentIsTrueWhenProcessOrWindowIsGone() throws Exception {
        assertEquals(ConditionEvaluator.Verdict.TRUE, check("absent", target("Gone.exe", "W", "Go")));
        assertEquals(ConditionEvaluator.Verdict.TRUE, check("absent", target("P.exe", "Other")));
        assertEquals(ConditionEvaluator.Verdict.FALSE, check("exists", target("Gone.exe", "W")));
    }

    @Test
    void enabledAndDisabled() throws Exception {
        assertEquals(ConditionEvaluator.Verdict.FALSE, check("enabled", target("P.exe", "W", "Go")));
        assertEquals(ConditionEvaluator.Verdict.FALSE, check("disabled", target("P.exe", "W", "Go")));
        String ref = worker.addElement(window, Map.of("name", "Go"));
        assertEquals(ConditionEvaluator.Verdict.TRUE, check("enabled", target("P.exe", "W", "Go")));
        assertEquals(ConditionEvaluator.Verdict.FALSE, check("disabled", target("P.exe", "W", "Go")));
        worker.setEnabled(ref, false);
        assertEquals(ConditionEvaluator.Verdict.FALSE, check("enabled", target("P.exe", "W", "Go")));
        assertEquals(ConditionEvaluator.Verdict.TRUE, check("disabled", target("P.exe", "W", "Go")));
    }

    @Test
    void windowTargetCountsAsEnabled() throws Exception {
        assertEquals(ConditionEvaluator.Verdict.TRUE, check("enabled", target("P.exe", "W")));
        assertEquals(ConditionEvaluator.Verdict.FALSE, check("disabled", target("P.exe", "W")));
    }

    @Test
    void ambiguityIsAnError() {
        worker.addElement(window, Map.of("name", "Go"));
        worker.addElement(window, Map.of("name", "Go"));
        for (String state : new String[] {"exists", "absent", "enabled", "disabled"})
            assertEquals("AMBIGUOUS_ELEMENT", assertThrows(ConditionEvaluator.ConditionError.class,
                    () -> check(state, target("P.exe", "W", "Go"))).code);
        worker.addWindow(10, "W");
        assertEquals("AMBIGUOUS_WINDOW", assertThrows(ConditionEvaluator.ConditionError.class,
                () -> check("absent", target("P.exe", "W"))).code);
    }

    @Test
    void incompleteSnapshotIsAnError() {
        worker.failNext("findElement", "INCOMPLETE_SNAPSHOT");
        assertEquals("INCOMPLETE_SNAPSHOT", assertThrows(ConditionEvaluator.ConditionError.class,
                () -> check("absent", target("P.exe", "W", "Go"))).code);
    }

    @Test
    void checkDoesNotRetryTransientErrors() {
        worker.failNext("listWindows", "TIMEOUT");
        assertEquals("TIMEOUT", assertThrows(ConditionEvaluator.ConditionError.class,
                () -> check("exists", target("P.exe", "W"))).code);
        assertEquals(0, sleeps);
    }

    @Test
    void waitAllReturnsAsSoonAsTrue() throws Exception {
        schedule.put(600L, () -> worker.addElement(window, Map.of("name", "Go")));
        assertTrue(evaluator.waitAll(List.of(condition("exists", target("P.exe", "W", "Go"))), 10000));
        assertTrue(elapsed >= 600 && elapsed <= 750, "elapsed " + elapsed);
    }

    @Test
    void waitAllNeedsEveryCondition() throws Exception {
        worker.addElement(window, Map.of("name", "Go"));
        List<RunPlan.Condition> both = List.of(condition("exists", target("P.exe", "W", "Go")),
                condition("exists", target("P.exe", "Done")));
        schedule.put(500L, () -> worker.addWindow(10, "Done"));
        assertTrue(evaluator.waitAll(both, 2000));
        assertEquals(500, elapsed);
    }

    @Test
    void waitAllTimesOut() throws Exception {
        assertFalse(evaluator.waitAll(List.of(condition("exists", target("P.exe", "W", "Go"))), 1000));
        assertTrue(elapsed >= 1000, "elapsed " + elapsed);
        assertTrue(elapsed <= 1250, "elapsed " + elapsed);
    }

    @Test
    void waitAllChecksAtLeastOnce() throws Exception {
        worker.addElement(window, Map.of("name", "Go"));
        worker.onRead(request -> clock.advance(50));
        assertTrue(evaluator.waitAll(List.of(condition("exists", target("P.exe", "W", "Go"))), 1));
        assertEquals(0, sleeps);
    }

    @Test
    void waitAllFailsFastOnAmbiguity() {
        worker.addElement(window, Map.of("name", "Go"));
        worker.addElement(window, Map.of("name", "Go"));
        assertEquals("AMBIGUOUS_ELEMENT", assertThrows(ConditionEvaluator.ConditionError.class,
                () -> evaluator.waitAll(List.of(condition("exists", target("P.exe", "W", "Go"))), 5000)).code);
        assertEquals(0, sleeps);
    }

    @Test
    void transientErrorsAreRetried() throws Exception {
        worker.addElement(window, Map.of("name", "Go"));
        worker.failNext("listWindows", "TIMEOUT");
        worker.failNext("snapshot", "TARGET_NOT_RESPONDING");
        worker.failNext("findElement", "STALE_REFERENCE");
        assertTrue(evaluator.waitAll(List.of(condition("exists", target("P.exe", "W", "Go"))), 5000));
        assertEquals(3, sleeps);
    }

    @Test
    void transientErrorUntilTimeoutIsFalse() throws Exception {
        for (int i = 0; i < 100; i++) worker.failNext("listWindows", "TIMEOUT");
        assertFalse(evaluator.waitAll(List.of(condition("exists", target("P.exe", "W"))), 1000));
    }

    @Test
    void unreadableWindowIsNeitherAbsentNorPresent() throws Exception {
        worker.failNext("snapshot", "WINDOW_NOT_FOUND");
        assertEquals("WINDOW_NOT_READABLE", assertThrows(ConditionEvaluator.ConditionError.class,
                () -> check("absent", target("P.exe", "W", "Go"))).code);
        worker.failNext("snapshot", "WINDOW_NOT_FOUND");
        assertTrue(evaluator.waitAll(List.of(condition("absent", target("P.exe", "W", "Go"))), 2000));
        assertEquals(1, sleeps);
    }

    @Test
    void otherWorkerErrorsEndTheWait() {
        worker.failNext("listWindows", "BACKEND_UNAVAILABLE");
        assertEquals("BACKEND_UNAVAILABLE", assertThrows(ConditionEvaluator.ConditionError.class,
                () -> evaluator.waitAll(List.of(condition("exists", target("P.exe", "W"))), 1000)).code);
    }
}
