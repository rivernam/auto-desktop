package dev.desktop.supervisor;

import static dev.desktop.supervisor.Scenarios.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class TargetResolverTest {
    private final FakeWorker worker = new FakeWorker();
    private final FakeProcessTable processes = new FakeProcessTable();
    private final TargetResolver resolver = new TargetResolver(worker, processes);

    private static RunPlan.Target plan(ObjectNode target) {
        return Scenarios.plan(Scenarios.check("a", Scenarios.condition("exists", target))).steps.get(0).condition.target;
    }

    private TargetResolver.NotResolved fail(ObjectNode target) {
        return assertThrows(TargetResolver.NotResolved.class, () -> resolver.resolve(plan(target)));
    }

    private List<String> ops() {
        return worker.requests().stream().map(request -> request.get("op").asText()).collect(Collectors.toList());
    }

    @Test
    void processNameIsCaseInsensitive() throws Exception {
        processes.add(10, "EQMAIN.EXE");
        String window = worker.addWindow(10, "Main");
        assertEquals(window, resolver.resolve(plan(target("EqMain.exe", "Main"))).window.windowId);
    }

    @Test
    void noProcess() {
        TargetResolver.NotResolved failure = fail(target("EqMain.exe", "Main"));
        assertEquals("PROCESS_NOT_FOUND", failure.code);
        assertTrue(failure.absence);
        assertTrue(worker.requests().isEmpty());
    }

    @Test
    void noWindowAndTwoWindowsSameTitle() {
        processes.add(10, "EqMain.exe");
        TargetResolver.NotResolved none = fail(target("EqMain.exe", "Main"));
        assertEquals("WINDOW_NOT_FOUND", none.code);
        assertTrue(none.absence);
        worker.addWindow(10, "Main");
        worker.addWindow(10, "Main");
        TargetResolver.NotResolved two = fail(target("EqMain.exe", "Main"));
        assertEquals("AMBIGUOUS_WINDOW", two.code);
        assertFalse(two.absence);
    }

    @Test
    void twoProcessesSameNameAreDisambiguatedByTitle() throws Exception {
        processes.add(10, "javaw.exe").add(11, "javaw.exe");
        worker.addWindow(10, "Main");
        worker.addWindow(11, "Viewer");
        assertEquals(11, resolver.resolve(plan(target("javaw.exe", "Viewer"))).window.processId);
    }

    @Test
    void windowOfAnotherProcessWithSameTitleIsIgnored() throws Exception {
        processes.add(10, "EqMain.exe").add(20, "Other.exe");
        worker.addWindow(20, "Main");
        assertEquals("WINDOW_NOT_FOUND", fail(target("EqMain.exe", "Main")).code);
        String mine = worker.addWindow(10, "Main");
        assertEquals(mine, resolver.resolve(plan(target("EqMain.exe", "Main"))).window.windowId);
    }

    @Test
    void windowOnlyTargetSendsNoSnapshot() throws Exception {
        processes.add(10, "EqMain.exe");
        worker.addWindow(10, "Main");
        assertNull(resolver.resolve(plan(target("EqMain.exe", "Main"))).element);
        assertEquals(List.of("listWindows"), ops());
    }

    @Test
    void elementIsFoundWithDepth32And2000Elements() throws Exception {
        processes.add(10, "EqMain.exe");
        String window = worker.addWindow(10, "Main");
        String ref = worker.addElement(window, Map.of("name", "Load", "role", "Button"));
        worker.addElement(window, Map.of("name", "Save", "role", "Button"));
        ObjectNode target = target("EqMain.exe", "Main", "Load");
        ((ObjectNode) target.get("element")).put("role", "Button");
        TargetResolver.Resolved resolved = resolver.resolve(plan(target));
        assertEquals(ref, resolved.element.get("ref").asText());
        ObjectNode snapshot = worker.requests().get(1);
        assertEquals(window, snapshot.get("windowId").asText());
        assertEquals(32, snapshot.get("maxDepth").asInt());
        assertEquals(2000, snapshot.get("maxElements").asInt());
        assertFalse(snapshot.has("backend"));
        assertEquals("Button", worker.requests().get(2).get("locator").get("role").asText());
    }

    @Test
    void backendIsPassedOnlyWhenPresent() throws Exception {
        processes.add(10, "EqMain.exe");
        String window = worker.addWindow(10, "Main");
        worker.addElement(window, Map.of("name", "Load"));
        resolver.resolve(plan(target("EqMain.exe", "Main", "Load").put("backend", "MSAA")));
        assertEquals("MSAA", worker.requests().get(1).get("backend").asText());
    }

    @Test
    void scopeUsesScopeRefOnTheSameSnapshot() throws Exception {
        processes.add(10, "EqMain.exe");
        String window = worker.addWindow(10, "Main");
        String panel = worker.addElement(window, Map.of("className", "AlarmPanel"));
        String inside = worker.addElement(window, Map.of("name", "OK", "parentRef", panel));
        worker.addElement(window, Map.of("name", "OK"));
        ObjectNode target = target("EqMain.exe", "Main", "OK");
        target.putObject("scope").put("className", "AlarmPanel");
        assertEquals(inside, resolver.resolve(plan(target)).element.get("ref").asText());
        assertEquals(List.of("listWindows", "snapshot", "findElement", "findElement"), ops());
        assertFalse(worker.requests().get(2).has("scopeRef"));
        assertEquals(panel, worker.requests().get(3).get("scopeRef").asText());
        assertEquals(worker.requests().get(2).get("snapshotId"), worker.requests().get(3).get("snapshotId"));
    }

    @Test
    void elementErrorsKeepWorkerCodes() {
        processes.add(10, "EqMain.exe");
        String window = worker.addWindow(10, "Main");
        TargetResolver.NotResolved none = fail(target("EqMain.exe", "Main", "Load"));
        assertEquals("ELEMENT_NOT_FOUND", none.code);
        assertTrue(none.absence);
        worker.addElement(window, Map.of("name", "Load"));
        worker.addElement(window, Map.of("name", "Load"));
        TargetResolver.NotResolved two = fail(target("EqMain.exe", "Main", "Load"));
        assertEquals("AMBIGUOUS_ELEMENT", two.code);
        assertFalse(two.absence);
        worker.failNext("findElement", "INCOMPLETE_SNAPSHOT");
        assertEquals("INCOMPLETE_SNAPSHOT", fail(target("EqMain.exe", "Main", "Load")).code);
    }

    @Test
    void windowClosedBetweenListAndSnapshotCountsAsAbsent() {
        processes.add(10, "EqMain.exe");
        String window = worker.addWindow(10, "Main");
        worker.onRead(request -> {
            if (request.get("op").asText().equals("snapshot")) worker.removeWindow(window);
        });
        TargetResolver.NotResolved gone = fail(target("EqMain.exe", "Main", "Load"));
        assertEquals("WINDOW_NOT_FOUND", gone.code);
        assertTrue(gone.absence);
    }

    @Test
    void listedWindowThatCannotBeReadIsNotAbsent() {
        processes.add(10, "EqMain.exe");
        worker.addWindow(10, "Main");
        // The worker also answers WINDOW_NOT_FOUND when a backend fails to read a window that is there.
        worker.failNext("snapshot", "WINDOW_NOT_FOUND");
        TargetResolver.NotResolved unreadable = fail(target("EqMain.exe", "Main", "Load"));
        assertEquals("WINDOW_NOT_READABLE", unreadable.code);
        assertFalse(unreadable.absence);
    }

    @Test
    void windowGoneFromAPartialListIsNotAbsent() {
        processes.add(10, "EqMain.exe");
        String window = worker.addWindow(10, "Main");
        worker.onRead(request -> {
            if (request.get("op").asText().equals("snapshot")) {
                worker.removeWindow(window);
                worker.failListWindowsBackend("TIMEOUT");
            }
        });
        TargetResolver.NotResolved unreadable = fail(target("EqMain.exe", "Main", "Load"));
        assertEquals("WINDOW_NOT_READABLE", unreadable.code);
        assertFalse(unreadable.absence);
    }

    @Test
    void otherWorkerFailuresPassThrough() {
        processes.add(10, "EqMain.exe");
        worker.addWindow(10, "Main");
        worker.failNext("snapshot", "TIMEOUT");
        WorkerFailure failure = assertThrows(WorkerFailure.class,
                () -> resolver.resolve(plan(target("EqMain.exe", "Main", "Load"))));
        assertEquals("TIMEOUT", failure.code);
    }

    @Test
    void partialWindowListIsAnErrorNotAbsent() throws Exception {
        processes.add(10, "EqMain.exe");
        worker.failListWindowsBackend("TIMEOUT");
        TargetResolver.NotResolved failure = fail(target("EqMain.exe", "Main"));
        assertEquals("TIMEOUT", failure.code);
        assertFalse(failure.absence);
        String window = worker.addWindow(10, "Main");
        assertEquals(window, resolver.resolve(plan(target("EqMain.exe", "Main"))).window.windowId);
    }
}
