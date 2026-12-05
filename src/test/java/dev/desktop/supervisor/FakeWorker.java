package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** A small screen model that answers like the real worker. */
final class FakeWorker implements WorkerPort {
    private final List<Window> windows = new ArrayList<>();
    private final Map<String, List<ObjectNode>> elements = new HashMap<>();
    private final Map<String, String> snapshots = new HashMap<>();
    private final Map<String, ArrayDeque<WorkerFailure>> failures = new HashMap<>();
    private final List<ObjectNode> requests = new ArrayList<>();
    private final List<ObjectNode> acts = new ArrayList<>();
    final List<String> allowedCalls = new ArrayList<>();
    private final List<String> failedBackends = new ArrayList<>();
    private Consumer<ObjectNode> onAct = request -> { };
    private Consumer<ObjectNode> onRead = request -> { };
    private WorkerFailure ensureFailure;
    private long generation = 1;
    private int next = 1;

    @Override
    public String status() {
        return "UP";
    }

    String addWindow(int pid, String title) {
        String id = "w" + next++;
        windows.add(new Window(id, pid, title));
        elements.put(id, new ArrayList<>());
        return id;
    }

    void removeWindow(String windowId) {
        windows.removeIf(window -> window.windowId.equals(windowId));
    }

    /** Adds an element and returns its ref. Props: name, role, automationId, className, enabled, parentRef. */
    String addElement(String windowId, Map<String, Object> props) {
        ObjectNode element = Json.MAPPER.valueToTree(props);
        if (!element.has("enabled")) element.put("enabled", true);
        String ref = "e" + next++;
        element.put("ref", ref);
        elements.get(windowId).add(element);
        return ref;
    }

    void removeElement(String ref) {
        elements.values().forEach(list -> list.removeIf(element -> element.get("ref").asText().equals(ref)));
    }

    void setEnabled(String ref, boolean enabled) {
        elements.values().forEach(list -> list.forEach(element -> {
            if (element.get("ref").asText().equals(ref)) element.put("enabled", enabled);
        }));
    }

    void failNext(String op, String code) {
        failNext(op, code, null);
    }

    void failNext(String op, String code, Boolean inputSent) {
        failures.computeIfAbsent(op, key -> new ArrayDeque<>()).add(new WorkerFailure(code, inputSent));
    }

    void failListWindowsBackend(String code) {
        failedBackends.add(code);
    }

    void failEnsureAllowed(String code) {
        ensureFailure = new WorkerFailure(code);
    }

    void onAct(Consumer<ObjectNode> hook) {
        onAct = hook;
    }

    void onRead(Consumer<ObjectNode> hook) {
        onRead = hook;
    }

    void setGeneration(long value) {
        generation = value;
    }

    List<ObjectNode> requests() {
        return requests;
    }

    List<ObjectNode> acts() {
        return acts;
    }

    private void failIfAsked(String op) throws WorkerFailure {
        ArrayDeque<WorkerFailure> queued = failures.get(op);
        if (queued != null && !queued.isEmpty()) throw queued.poll();
    }

    @Override
    public long generation() {
        return generation;
    }

    @Override
    public WindowList listWindows() throws WorkerFailure {
        requests.add(Json.MAPPER.createObjectNode().put("op", "listWindows"));
        failIfAsked("listWindows");
        return new WindowList(windows, failedBackends);
    }

    @Override
    public JsonNode read(ObjectNode request) throws WorkerFailure {
        requests.add(request.deepCopy());
        onRead.accept(request);
        String op = request.get("op").asText();
        failIfAsked(op);
        if (op.equals("snapshot")) {
            String windowId = request.get("windowId").asText();
            if (!elements.containsKey(windowId) || windows.stream().noneMatch(w -> w.windowId.equals(windowId)))
                throw new WorkerFailure("WINDOW_NOT_FOUND");
            String id = "s" + next++;
            snapshots.put(id, windowId);
            ObjectNode result = Json.MAPPER.createObjectNode().put("snapshotId", id).put("windowId", windowId)
                    .put("truncated", false);
            ArrayNode rows = result.putArray("elements");
            elements.get(windowId).forEach(rows::add);
            return result;
        }
        if (op.equals("findElement")) {
            String windowId = snapshots.get(request.get("snapshotId").asText());
            if (windowId == null) throw new WorkerFailure("STALE_REFERENCE");
            List<ObjectNode> matches = new ArrayList<>();
            for (ObjectNode element : elements.get(windowId)) {
                if (request.has("scopeRef") && !within(windowId, element, request.get("scopeRef").asText())) continue;
                boolean match = true;
                Iterator<Map.Entry<String, JsonNode>> fields = request.get("locator").fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    match &= field.getValue().asText().equals(element.path(field.getKey()).asText(null));
                }
                if (match) matches.add(element);
            }
            if (matches.isEmpty()) throw new WorkerFailure("ELEMENT_NOT_FOUND");
            if (matches.size() > 1) throw new WorkerFailure("AMBIGUOUS_ELEMENT");
            return matches.get(0).deepCopy();
        }
        throw new WorkerFailure("UNKNOWN_OPERATION");
    }

    private boolean within(String windowId, ObjectNode element, String scopeRef) {
        ObjectNode at = element;
        while (at != null) {
            if (at.get("ref").asText().equals(scopeRef)) return true;
            String parent = at.path("parentRef").asText(null);
            at = null;
            if (parent != null)
                for (ObjectNode candidate : elements.get(windowId))
                    if (candidate.get("ref").asText().equals(parent)) at = candidate;
        }
        return false;
    }

    @Override
    public void ensureAllowed(Set<String> processNames, Set<String> actions) throws WorkerFailure {
        allowedCalls.add(new java.util.TreeSet<>(processNames) + " " + new java.util.TreeSet<>(actions));
        if (ensureFailure != null) throw ensureFailure;
    }

    @Override
    public JsonNode act(long expectedGeneration, Runnable beforeSend, ObjectNode request) throws WorkerFailure {
        if (expectedGeneration != generation) throw new WorkerFailure("WORKER_RESTARTED");
        beforeSend.run();
        acts.add(request.deepCopy());
        requests.add(request.deepCopy());
        failIfAsked(request.get("op").asText());
        onAct.accept(request);
        return Json.MAPPER.createObjectNode().put("performed", true).put("effectVerified", false);
    }
}
