package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Finds the window, and the element when the target names one. Every request it sends is a read. */
final class TargetResolver {
    private static final Set<String> ABSENCE = Set.of("PROCESS_NOT_FOUND", "WINDOW_NOT_FOUND", "ELEMENT_NOT_FOUND");
    private static final Set<String> NOT_RESOLVED = Set.of("WINDOW_NOT_FOUND", "ELEMENT_NOT_FOUND",
            "AMBIGUOUS_ELEMENT", "INCOMPLETE_SNAPSHOT");

    private final WorkerPort worker;
    private final ProcessTable processes;

    TargetResolver(WorkerPort worker, ProcessTable processes) {
        this.worker = worker;
        this.processes = processes;
    }

    static final class NotResolved extends Exception {
        private static final long serialVersionUID = 1L;
        final String code;
        /** True when the target is simply not there, which an "absent" condition counts as true. */
        final boolean absence;

        NotResolved(String code, boolean absence) {
            super(code);
            this.code = code;
            this.absence = absence;
        }
    }

    static final class Resolved {
        final Window window;
        /** Null when the window itself is the target. */
        final JsonNode element;

        Resolved(Window window, JsonNode element) {
            this.window = window;
            this.element = element;
        }
    }

    Resolved resolve(RunPlan.Target target) throws NotResolved, WorkerFailure {
        Set<Integer> pids = processes.pidsOf(target.process);
        if (pids.isEmpty()) throw new NotResolved("PROCESS_NOT_FOUND", true);
        WindowList list = worker.listWindows();
        List<Window> matches = new ArrayList<>();
        for (Window window : list.windows)
            if (pids.contains(window.processId) && window.name.equals(target.windowTitle)) matches.add(window);
        if (matches.size() > 1) throw new NotResolved("AMBIGUOUS_WINDOW", false);
        if (matches.isEmpty()) {
            // "No such window" is only known when every backend listed its windows.
            if (!list.failedBackendCodes.isEmpty()) throw new NotResolved(list.failedBackendCodes.get(0), false);
            throw new NotResolved("WINDOW_NOT_FOUND", true);
        }
        Window window = matches.get(0);
        if (target.element == null) return new Resolved(window, null);
        try {
            ObjectNode snapshot = Json.MAPPER.createObjectNode().put("op", "snapshot")
                    .put("windowId", window.windowId).put("maxDepth", 32).put("maxElements", 2000);
            if (target.backend != null) snapshot.put("backend", target.backend);
            String snapshotId = worker.read(snapshot).get("snapshotId").asText();
            String scopeRef = null;
            // The scope is searched in the same snapshot: elements of a scoped re-snapshot cannot be
            // pointer-clicked with verified coordinates.
            if (target.scope != null) scopeRef = worker.read(find(snapshotId, target.scope, null)).get("ref").asText();
            return new Resolved(window, worker.read(find(snapshotId, target.element, scopeRef)));
        } catch (WorkerFailure failure) {
            if (failure.code.equals("WINDOW_NOT_FOUND")) {
                boolean gone = closed(window);
                throw new NotResolved(gone ? "WINDOW_NOT_FOUND" : "WINDOW_NOT_READABLE", gone);
            }
            if (NOT_RESOLVED.contains(failure.code)) throw new NotResolved(failure.code, ABSENCE.contains(failure.code));
            throw failure;
        }
    }

    /**
     * The worker answers WINDOW_NOT_FOUND both for a window that closed and for one it failed to
     * read. Only a complete window list without the window proves that it closed.
     */
    private boolean closed(Window window) throws WorkerFailure {
        WindowList list = worker.listWindows();
        if (!list.failedBackendCodes.isEmpty()) return false;
        for (Window listed : list.windows) if (listed.windowId.equals(window.windowId)) return false;
        return true;
    }

    private static ObjectNode find(String snapshotId, Map<String, String> locator, String scopeRef) {
        ObjectNode request = Json.MAPPER.createObjectNode().put("op", "findElement").put("snapshotId", snapshotId);
        ObjectNode fields = request.putObject("locator");
        locator.forEach(fields::put);
        if (scopeRef != null) request.put("scopeRef", scopeRef);
        return request;
    }
}
