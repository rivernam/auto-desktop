package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Queue, run states, instruction cursor and the events waiting for the server. Every change is one
 * journal line; memory changes only after that line is on disk, and replaying the journal applies
 * the same records through the same code. It does no network or worker I/O.
 */
final class AgentCore implements Closeable {
    static final int QUEUE_LIMIT = 64;

    private static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern SCENARIO_ID = Pattern.compile("[a-z0-9-]{1,64}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("DUPLICATE_RUN", "This run was already received."),
            Map.entry("NOT_ASSIGNED", "This agent is not assigned to an equipment PC."),
            Map.entry("AGENT_BLOCKED", "This agent is blocked and accepts no runs."),
            Map.entry("QUEUE_FULL", "The run queue is full."),
            Map.entry("UNSUPPORTED_INSTRUCTION", "This agent does not support the instruction type."),
            Map.entry("INVALID_INSTRUCTION", "The instruction does not match its format."),
            Map.entry("CANCEL_REQUESTED", "The server canceled the run before it started."),
            Map.entry("STOP_REQUESTED", "The server asked to stop the run."),
            Map.entry("LOCAL_STOP_REQUESTED", "An operator stopped the run at the equipment PC."),
            Map.entry("ASSIGNMENT_CHANGED", "The equipment assignment changed before the run started."),
            Map.entry("AGENT_RESTARTED", "The agent restarted while the run was in progress."));

    private final Clock clock;
    private final Path journalFile;
    private Journal journal;
    private boolean corrupt;
    /** Set when a journal write fails: nothing more is accepted, started or handed over. */
    private boolean journalFailed;

    private long cursor;
    private long nextEventSeq = 1;
    private final ArrayDeque<ObjectNode> pending = new ArrayDeque<>();
    private final Map<String, RunState> runs = new HashMap<>();
    private final LinkedHashMap<String, QueuedRun> queue = new LinkedHashMap<>();
    private String current;
    private String stopCode;
    private String openStep;
    private boolean openStepDispatched;
    private boolean openStepPointer;
    private Assignment assignment;
    private boolean blocked;
    private String agentId;
    private boolean releaseInput;
    private boolean syncRequested = true;
    private boolean restartWorkerRequested;
    private boolean replaying;
    private final List<Runnable> listeners = new ArrayList<>();
    /** Goes up each time the server identity is dropped. Not stored: it only orders events within one process. */
    private long identityEpoch;

    private AgentCore(Path stateDir, Clock clock) {
        this.clock = clock;
        this.journalFile = stateDir.resolve("journal.ndjson");
    }

    static AgentCore open(Path stateDir, Clock clock) throws IOException {
        Files.createDirectories(stateDir);
        AgentCore core = new AgentCore(stateDir, clock);
        core.replaying = true;
        try {
            core.journal = Journal.open(core.journalFile, clock, line -> line.forEach(core::apply));
            core.replaying = false;
        } catch (JournalCorruptException | RuntimeException e) {
            // The readable prefix stays in memory for reporting; nothing is written or executed any more.
            // A line that parses but does not have the expected fields is damage too.
            core.corrupt = true;
            return core;
        }
        core.closeInterruptedRun();
        return core;
    }

    /** A run left RUNNING by a dead supervisor: FAILED if nothing was handed to the worker, else UNKNOWN. */
    private void closeInterruptedRun() {
        if (current == null) return;
        ArrayNode records = records();
        boolean dispatched = openStep != null && openStepDispatched;
        if (dispatched && openStepPointer) records.addObject().put("k", "releaseInput").put("pending", true);
        addRun(records, current, dispatched ? RunState.UNKNOWN : RunState.FAILED,
                reason("AGENT_RESTARTED", openStep), null);
        commit(records);
    }

    // ---- from the server -------------------------------------------------------------------

    /** The number to pass back with a server answer, read before the request is sent. */
    synchronized long identityEpoch() {
        return identityEpoch;
    }

    /** As {@link #onInstructions(JsonNode)}, ignored when the identity was dropped since the epoch was read. */
    synchronized void onInstructions(long epoch, JsonNode instructions) {
        if (epoch == identityEpoch) onInstructions(instructions);
    }

    /** As {@link #onEventsAcked(long)}, ignored when the identity was dropped since the epoch was read. */
    synchronized void onEventsAcked(long epoch, long ackedEventSeq) {
        if (epoch == identityEpoch) onEventsAcked(ackedEventSeq);
    }

    /** As {@link #onAssignment(Assignment)} and unblocking, for a successful poll under a live identity. */
    synchronized void onPollAnswer(long epoch, Assignment assignmentOrNull, JsonNode instructions) {
        if (epoch != identityEpoch || halted()) return;
        setBlocked(false);
        onAssignment(assignmentOrNull);
        onInstructions(instructions);
    }

    synchronized void onInstructions(JsonNode instructions) {
        if (halted() || instructions == null) return;
        for (JsonNode instruction : instructions) {
            long seq = instruction.path("seq").asLong(-1);
            if (seq <= cursor) continue;
            if (seq != cursor + 1) return;
            commit(handle((ObjectNode) instruction, seq));
        }
    }

    private ArrayNode handle(ObjectNode instruction, long seq) {
        ArrayNode records = records();
        records.addObject().put("k", "instruction").set("instruction", instruction);
        String type = instruction.path("type").asText("");
        switch (type) {
            case "runScenario":
                runScenario(records, instruction, seq);
                break;
            case "stopRun":
            case "cancelRun": {
                String runId = text(instruction, "runId", RUN_ID);
                if (runId == null) {
                    addRejected(records, seq, "INVALID_INSTRUCTION");
                } else if (queue.containsKey(runId)) {
                    String code = type.equals("stopRun") ? "STOP_REQUESTED" : "CANCEL_REQUESTED";
                    addRun(records, runId, RunState.CANCELED, reason(code, null), null);
                } else if (type.equals("stopRun") && runId.equals(current) && stopCode == null) {
                    records.addObject().put("k", "stop").put("runId", runId).put("code", "STOP_REQUESTED");
                }
                break;
            }
            case "syncScenarios":
                records.addObject().put("k", "flag").put("name", "sync");
                break;
            case "restartWorker":
                records.addObject().put("k", "flag").put("name", "restartWorker");
                break;
            default:
                addRejected(records, seq, "UNSUPPORTED_INSTRUCTION");
        }
        return records;
    }

    private void runScenario(ArrayNode records, ObjectNode instruction, long seq) {
        String runId = text(instruction, "runId", RUN_ID);
        if (runId == null) {
            addRejected(records, seq, "INVALID_INSTRUCTION");
            return;
        }
        if (runs.containsKey(runId)) {
            addRejected(records, seq, "DUPLICATE_RUN");
            return;
        }
        String code = null;
        JsonNode params = instruction.path("params");
        boolean wellFormed = text(instruction, "scenarioId", SCENARIO_ID) != null
                && text(instruction, "sha256", SHA256) != null && instruction.path("version").isIntegralNumber()
                && instruction.get("version").asLong() >= 1 && instruction.get("version").asLong() <= Integer.MAX_VALUE
                && params.isObject();
        if (wellFormed) for (JsonNode value : params) wellFormed &= value.isTextual();
        if (!wellFormed) code = "INVALID_INSTRUCTION";
        else if (assignment == null) code = "NOT_ASSIGNED";
        else if (blocked) code = "AGENT_BLOCKED";
        else if (queue.size() >= QUEUE_LIMIT) code = "QUEUE_FULL";
        if (code != null) {
            addRun(records, runId, RunState.REJECTED, reason(code, null), null);
            addRejected(records, seq, code);
            return;
        }
        ObjectNode run = Json.MAPPER.createObjectNode().put("scenarioId", instruction.get("scenarioId").asText())
                .put("version", instruction.get("version").asInt()).put("sha256", instruction.get("sha256").asText());
        run.set("params", params);
        addRun(records, runId, RunState.QUEUED, null, run);
    }

    synchronized void onAssignment(Assignment next) {
        if (halted() || java.util.Objects.equals(assignment, next)) return;
        ArrayNode records = records();
        ObjectNode record = records.addObject().put("k", "assignment");
        if (next == null) record.putNull("assignment");
        else record.putObject("assignment").put("equipmentId", next.equipmentId)
                .put("equipmentModel", next.equipmentModel).put("pcRole", next.pcRole);
        cancelQueued(records, "ASSIGNMENT_CHANGED");
        commit(records);
    }

    synchronized void onEventsAcked(long ackedEventSeq) {
        if (halted() || pending.isEmpty() || ackedEventSeq < pending.peekFirst().get("eventSeq").asLong()) return;
        ArrayNode records = records();
        records.addObject().put("k", "ack").put("ackedEventSeq", ackedEventSeq);
        commit(records);
    }

    synchronized void setBlocked(boolean on) {
        if (halted() || blocked == on) return;
        ArrayNode records = records();
        records.addObject().put("k", "blocked").put("on", on);
        if (on) cancelQueued(records, "AGENT_BLOCKED");
        commit(records);
    }

    synchronized void recordIdentity(String id) {
        if (halted()) return;
        ArrayNode records = records();
        records.addObject().put("k", "identity").put("agentId", id);
        commit(records);
    }

    /**
     * Forgets the server identity: cursor, report numbering and unsent reports start over. Runs
     * still waiting were ordered under the old identity and are canceled, not carried over.
     */
    synchronized void resetIdentity(String newAgentIdOrNull) {
        if (halted()) return;
        ArrayNode records = records();
        cancelQueued(records, "AGENT_BLOCKED");
        ObjectNode record = records.addObject().put("k", "identityReset");
        if (newAgentIdOrNull != null) record.put("agentId", newAgentIdOrNull);
        commit(records);
    }

    // ---- at the equipment PC ---------------------------------------------------------------

    synchronized void localStop() {
        if (halted() || (current == null && queue.isEmpty())) return;
        ArrayNode records = records();
        if (current != null && stopCode == null)
            records.addObject().put("k", "stop").put("runId", current).put("code", "LOCAL_STOP_REQUESTED");
        cancelQueued(records, "LOCAL_STOP_REQUESTED");
        if (!records.isEmpty()) commit(records);
    }

    // ---- run loop and step runner ----------------------------------------------------------

    synchronized Optional<QueuedRun> peekNext() {
        if (halted() || current != null || queue.isEmpty()) return Optional.empty();
        return Optional.of(queue.values().iterator().next());
    }

    synchronized boolean startRun(String runId) {
        return transition(runId, RunState.QUEUED, RunState.RUNNING, null);
    }

    synchronized boolean failBeforeStart(String runId, Reason reason) {
        return transition(runId, RunState.QUEUED, RunState.FAILED, reason);
    }

    synchronized void finishRun(String runId, RunState terminal, Reason reasonOrNull) {
        transition(runId, RunState.RUNNING, terminal, reasonOrNull);
    }

    /** Changes the state only when the run is in the expected state now. */
    private boolean transition(String runId, RunState expected, RunState next, Reason reason) {
        if (halted() || runs.get(runId) != expected || !RunState.allowed(expected, next)) return false;
        if (next == RunState.RUNNING && current != null) return false;
        ArrayNode records = records();
        addRun(records, runId, next, reason, null);
        commit(records);
        return true;
    }

    synchronized void stepStarted(String runId, String stepId, int index) {
        if (halted() || !runId.equals(current)) return;
        ArrayNode records = records();
        addEvent(records, "stepStarted").put("runId", runId).put("stepId", stepId).put("index", index);
        commit(records);
    }

    /** Throws when the hand-over cannot be recorded: the caller must then not send the action. */
    synchronized void dispatched(String runId, String stepId, boolean pointer) {
        if (halted()) throw new IllegalStateException("The journal cannot be written.");
        if (!runId.equals(current)) return;
        ArrayNode records = records();
        records.addObject().put("k", "dispatched").put("runId", runId).put("stepId", stepId).put("pointer", pointer);
        commit(records);
    }

    synchronized void stepFinished(String runId, String stepId, int index, String outcome, long elapsedMs,
            Reason errorOrNull) {
        stepFinished(runId, stepId, index, outcome, elapsedMs, errorOrNull, null, null);
    }

    /**
     * Step end and, when the step ends the run, the run's final state in one journal line. Written
     * apart, a power cut between the two would close an UNKNOWN run as FAILED at the next start.
     */
    synchronized void stepFinished(String runId, String stepId, int index, String outcome, long elapsedMs,
            Reason errorOrNull, RunState terminalOrNull, Reason runReasonOrNull) {
        if (halted() || !runId.equals(current)) return;
        ArrayNode records = records();
        ObjectNode event = addEvent(records, "stepFinished").put("runId", runId).put("stepId", stepId)
                .put("index", index).put("outcome", outcome).put("elapsedMs", Math.max(0, elapsedMs));
        if (errorOrNull != null)
            event.putObject("error").put("code", errorOrNull.code).put("message", errorOrNull.message);
        if (terminalOrNull != null && RunState.allowed(RunState.RUNNING, terminalOrNull))
            addRun(records, runId, terminalOrNull, runReasonOrNull, null);
        commit(records);
    }

    synchronized boolean stopRequested(String runId) {
        return runId.equals(current) && stopCode != null;
    }

    /** STOP_REQUESTED or LOCAL_STOP_REQUESTED when a stop is pending for the running run. */
    synchronized Optional<String> stopRequestCode(String runId) {
        return stopRequested(runId) ? Optional.of(stopCode) : Optional.empty();
    }

    synchronized void workerRestarted(String cause) {
        if (halted()) return;
        ArrayNode records = records();
        addEvent(records, "workerRestarted").put("cause", cause);
        commit(records);
    }

    synchronized void scenarioSynced(String scenarioId, int version, String sha256) {
        if (halted()) return;
        ArrayNode records = records();
        addEvent(records, "scenarioSynced").put("scenarioId", scenarioId).put("version", version).put("sha256", sha256);
        commit(records);
    }

    // ---- reads ------------------------------------------------------------------------------

    /**
     * Called after every journal line, while the core's lock is held: a listener only signals
     * another thread and returns.
     */
    synchronized void onChange(Runnable listener) {
        listeners.add(listener);
    }

    /** The state field of a poll request. */
    synchronized String pollState() {
        return blocked() ? "BLOCKED" : current != null ? "RUNNING" : "IDLE";
    }

    synchronized boolean corrupt() {
        return corrupt;
    }

    synchronized boolean journalFailed() {
        return journalFailed;
    }

    synchronized boolean blocked() {
        return halted() || blocked;
    }

    /** True when the journal cannot be trusted or written: nothing is recorded any more. */
    synchronized boolean halted() {
        return corrupt || journalFailed;
    }

    /** Makes the next journal write fail. */
    synchronized void failJournalForTest() throws IOException {
        journal.close();
    }

    synchronized long instructionCursor() {
        return cursor;
    }

    synchronized Optional<String> currentRunId() {
        return Optional.ofNullable(current);
    }

    synchronized List<String> queuedRunIds() {
        return new ArrayList<>(queue.keySet());
    }

    synchronized Optional<Assignment> assignment() {
        return Optional.ofNullable(assignment);
    }

    synchronized Optional<String> agentId() {
        return Optional.ofNullable(agentId);
    }

    synchronized List<JsonNode> pendingEvents(int max) {
        List<JsonNode> out = new ArrayList<>();
        for (ObjectNode event : pending) {
            if (out.size() >= max) break;
            out.add(event.deepCopy());
        }
        return out;
    }

    synchronized boolean syncRequested() {
        return syncRequested;
    }

    synchronized void syncDone() {
        syncRequested = false;
    }

    synchronized boolean restartWorkerRequested() {
        return restartWorkerRequested;
    }

    synchronized void restartWorkerDone() {
        restartWorkerRequested = false;
    }

    synchronized boolean releaseInputPending() {
        return releaseInput;
    }

    synchronized void releaseInputDone() {
        if (halted() || !releaseInput) return;
        ArrayNode records = records();
        records.addObject().put("k", "releaseInput").put("pending", false);
        commit(records);
    }

    synchronized void compactIfLarge() throws IOException {
        if (!halted() && journal.sizeBytes() > Journal.COMPACT_BYTES) compactNow();
    }

    /** Rewrites the journal as one snapshot line. Skipped while a run is running. */
    synchronized void compactNow() throws IOException {
        if (halted() || current != null) return;
        ObjectNode snapshot = Json.MAPPER.createObjectNode().put("k", "snapshot").put("cursor", cursor)
                .put("nextEventSeq", nextEventSeq).put("blocked", blocked).put("releaseInput", releaseInput);
        if (agentId != null) snapshot.put("agentId", agentId);
        if (assignment != null) snapshot.putObject("assignment").put("equipmentId", assignment.equipmentId)
                .put("equipmentModel", assignment.equipmentModel).put("pcRole", assignment.pcRole);
        ObjectNode states = snapshot.putObject("runs");
        runs.forEach((runId, state) -> states.put(runId, state.name()));
        ArrayNode queued = snapshot.putArray("queue");
        for (QueuedRun run : queue.values()) queued.add(runNode(run).put("runId", run.runId));
        ArrayNode events = snapshot.putArray("pending");
        pending.forEach(events::add);
        ArrayNode records = records();
        records.add(snapshot);
        journal.compact(records);
    }

    @Override
    public synchronized void close() throws IOException {
        if (journal != null) journal.close();
    }

    // ---- records ----------------------------------------------------------------------------

    private static ArrayNode records() {
        return Json.MAPPER.createArrayNode();
    }

    private void commit(ArrayNode records) {
        try {
            journal.append(records);
        } catch (IOException e) {
            // Memory keeps the last state that is on disk; going on would let the two drift apart.
            journalFailed = true;
            throw new UncheckedIOException(e);
        }
        for (JsonNode record : records) apply(record);
        for (Runnable listener : listeners) listener.run();
    }

    private Reason reason(String code, String stepId) {
        return new Reason(code, MESSAGES.get(code), stepId);
    }

    private void cancelQueued(ArrayNode records, String code) {
        for (String runId : queue.keySet()) addRun(records, runId, RunState.CANCELED, reason(code, null), null);
    }

    /** Sequence numbers are taken while the line is built, so they count events already in it. */
    private ObjectNode addEvent(ArrayNode records, String type) {
        long seq = nextEventSeq;
        for (JsonNode record : records) if ("event".equals(record.get("k").asText())) seq++;
        ObjectNode event = Json.MAPPER.createObjectNode().put("eventSeq", seq)
                .put("time", Json.utc(clock.instant())).put("type", type);
        records.addObject().put("k", "event").set("event", event);
        return event;
    }

    private void addRejected(ArrayNode records, long seq, String code) {
        addEvent(records, "instructionRejected").put("seq", seq).put("code", code).put("message", MESSAGES.get(code));
    }

    private void addRun(ArrayNode records, String runId, RunState state, Reason reason, ObjectNode run) {
        ObjectNode record = records.addObject().put("k", "run").put("runId", runId).put("state", state.name());
        if (run != null) record.set("run", run);
        ObjectNode event = addEvent(records, "runStateChanged").put("runId", runId).put("state", state.name());
        if (reason != null) {
            ObjectNode node = event.putObject("reason").put("code", reason.code).put("message", reason.message);
            if (reason.stepId != null) node.put("stepId", reason.stepId);
        }
    }

    private static ObjectNode runNode(QueuedRun run) {
        ObjectNode node = Json.MAPPER.createObjectNode().put("scenarioId", run.scenarioId)
                .put("version", run.version).put("sha256", run.sha256);
        ObjectNode params = node.putObject("params");
        run.params.forEach(params::put);
        return node;
    }

    private static QueuedRun queuedRun(String runId, JsonNode node) {
        Map<String, String> params = new LinkedHashMap<>();
        node.get("params").fields().forEachRemaining(entry -> params.put(entry.getKey(), entry.getValue().asText()));
        return new QueuedRun(runId, node.get("scenarioId").asText(), node.get("version").asInt(),
                node.get("sha256").asText(), params);
    }

    private static String text(JsonNode node, String field, Pattern pattern) {
        JsonNode value = node.path(field);
        return value.isTextual() && pattern.matcher(value.asText()).matches() ? value.asText() : null;
    }

    /** The only place that changes memory. Live changes and replay both come through here. */
    private void apply(JsonNode record) {
        switch (record.get("k").asText()) {
            case "instruction":
                cursor = record.get("instruction").get("seq").asLong();
                break;
            case "flag":
                // A request from before a restart is void: startup syncs anyway and starts a fresh worker.
                if (replaying) break;
                if ("sync".equals(record.get("name").asText())) syncRequested = true;
                else restartWorkerRequested = true;
                break;
            case "run":
                applyRun(record);
                break;
            case "stop":
                if (record.get("runId").asText().equals(current)) stopCode = record.get("code").asText();
                break;
            case "event": {
                ObjectNode event = (ObjectNode) record.get("event");
                pending.addLast(event);
                nextEventSeq = event.get("eventSeq").asLong() + 1;
                String type = event.get("type").asText();
                if ("stepStarted".equals(type)) {
                    openStep = event.get("stepId").asText();
                    openStepDispatched = false;
                    openStepPointer = false;
                } else if ("stepFinished".equals(type)) {
                    openStep = null;
                }
                break;
            }
            case "dispatched":
                openStepDispatched = true;
                openStepPointer = record.get("pointer").asBoolean();
                break;
            case "ack": {
                long acked = record.get("ackedEventSeq").asLong();
                while (!pending.isEmpty() && pending.peekFirst().get("eventSeq").asLong() <= acked) pending.removeFirst();
                break;
            }
            case "assignment": {
                JsonNode value = record.get("assignment");
                assignment = value.isNull() ? null : new Assignment(value.get("equipmentId").asText(),
                        value.get("equipmentModel").asText(), value.get("pcRole").asText());
                syncRequested = true;
                break;
            }
            case "blocked":
                blocked = record.get("on").asBoolean();
                break;
            case "identity":
                agentId = record.get("agentId").asText();
                break;
            case "identityReset":
                identityEpoch++;
                cursor = 0;
                nextEventSeq = 1;
                pending.clear();
                agentId = record.has("agentId") ? record.get("agentId").asText() : null;
                break;
            case "releaseInput":
                releaseInput = record.get("pending").asBoolean();
                break;
            case "snapshot":
                applySnapshot(record);
                break;
            default:
                // A record kind from a newer version is ignored rather than guessed at.
        }
    }

    private void applyRun(JsonNode record) {
        String runId = record.get("runId").asText();
        RunState state = RunState.valueOf(record.get("state").asText());
        runs.put(runId, state);
        if (state == RunState.QUEUED) {
            queue.put(runId, queuedRun(runId, record.get("run")));
        } else if (state == RunState.RUNNING) {
            queue.remove(runId);
            current = runId;
            stopCode = null;
            openStep = null;
            openStepDispatched = false;
        } else {
            queue.remove(runId);
            if (runId.equals(current)) {
                current = null;
                stopCode = null;
                openStep = null;
            }
        }
    }

    private void applySnapshot(JsonNode snapshot) {
        cursor = snapshot.get("cursor").asLong();
        nextEventSeq = snapshot.get("nextEventSeq").asLong();
        blocked = snapshot.get("blocked").asBoolean();
        releaseInput = snapshot.get("releaseInput").asBoolean();
        agentId = snapshot.has("agentId") ? snapshot.get("agentId").asText() : null;
        JsonNode value = snapshot.get("assignment");
        assignment = value == null ? null : new Assignment(value.get("equipmentId").asText(),
                value.get("equipmentModel").asText(), value.get("pcRole").asText());
        snapshot.get("runs").fields().forEachRemaining(
                entry -> runs.put(entry.getKey(), RunState.valueOf(entry.getValue().asText())));
        for (JsonNode run : snapshot.get("queue")) queue.put(run.get("runId").asText(), queuedRun(run.get("runId").asText(), run));
        for (JsonNode event : snapshot.get("pending")) pending.addLast((ObjectNode) event);
    }
}
