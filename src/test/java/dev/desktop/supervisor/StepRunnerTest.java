package dev.desktop.supervisor;

import static dev.desktop.supervisor.CoreFixture.forRun;
import static dev.desktop.supervisor.CoreFixture.list;
import static dev.desktop.supervisor.Scenarios.check;
import static dev.desktop.supervisor.Scenarios.click;
import static dev.desktop.supervisor.Scenarios.condition;
import static dev.desktop.supervisor.Scenarios.param;
import static dev.desktop.supervisor.Scenarios.post;
import static dev.desktop.supervisor.Scenarios.pre;
import static dev.desktop.supervisor.Scenarios.scenario;
import static dev.desktop.supervisor.Scenarios.setValue;
import static dev.desktop.supervisor.Scenarios.target;
import static dev.desktop.supervisor.Scenarios.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.desktop.contract.ContractExamplesTest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StepRunnerTest {
    @TempDir Path dir;
    private final ManualClock clock = new ManualClock();
    private final FakeWorker worker = new FakeWorker();
    private final FakeProcessTable processes = new FakeProcessTable().add(10, "EqMain.exe");
    private AgentCore core;
    private StepRunner runner;
    private String main;
    private String load;

    @BeforeEach
    void setUp() throws Exception {
        core = AgentCore.open(dir, clock);
        core.onAssignment(CoreFixture.ASSIGNED);
        core.onInstructions(list(CoreFixture.run(1, "r1"), CoreFixture.run(2, "r2")));
        core.startRun("r1");
        runner = new StepRunner(core, worker, processes, clock, clock::advance);
        main = worker.addWindow(10, "Main");
        load = worker.addElement(main, Map.of("name", "Load", "role", "Button"));
    }

    @AfterEach
    void everyEventIsSchemaValidAndClosed() throws Exception {
        for (JsonNode event : core.pendingEvents(100000)) {
            ObjectNode body = Json.MAPPER.createObjectNode();
            body.putArray("events").add(event);
            assertTrue(ContractExamplesTest.schemaFor("events.request").validate(body).isEmpty(), event.toString());
        }
        core.close();
    }

    private static ObjectNode loadButton() {
        return target("EqMain.exe", "Main", "Load");
    }

    private static ObjectNode mainHas(String state, String name) {
        return condition(state, target("EqMain.exe", "Main", name));
    }

    /** Events of r1 after it started running, as short strings. */
    private List<String> log() {
        List<String> all = CoreFixture.events(core);
        return all.subList(all.indexOf("runStateChanged r1 RUNNING") + 1, all.size());
    }

    private JsonNode lastRunEvent() {
        List<JsonNode> events = core.pendingEvents(100000);
        return events.get(events.size() - 1);
    }

    private List<String> actOps() {
        return worker.acts().stream().map(request -> request.get("op").asText()).collect(Collectors.toList());
    }

    private String journal() throws Exception {
        return new String(Files.readAllBytes(dir.resolve("journal.ndjson")), StandardCharsets.UTF_8);
    }

    @Test
    void allStepsOkSucceeds() throws Exception {
        RunState state = runner.run("r1", Scenarios.plan(check("ready", mainHas("exists", "Load")),
                click("go", "invoke", loadButton()),
                waitFor("shown", 1000, mainHas("enabled", "Load"))));
        assertEquals(RunState.SUCCEEDED, state);
        assertEquals(List.of("stepStarted r1 ready", "stepFinished r1 ready OK", "stepStarted r1 go",
                "stepFinished r1 go OK", "stepStarted r1 shown", "stepFinished r1 shown OK",
                "runStateChanged r1 SUCCEEDED"), log());
        List<Integer> indexes = core.pendingEvents(100000).stream().filter(event -> event.has("index"))
                .map(event -> event.get("index").asInt()).collect(Collectors.toList());
        assertEquals(List.of(0, 0, 1, 1, 2, 2), indexes);
        assertEquals("r2", core.peekNext().get().runId);
    }

    @Test
    void checkFalseFails() throws Exception {
        RunState state = runner.run("r1", Scenarios.plan(check("ready", mainHas("exists", "Missing")),
                click("go", "invoke", loadButton())));
        assertEquals(RunState.FAILED, state);
        assertEquals(List.of("stepStarted r1 ready", "stepFinished r1 ready FAILED CHECK_FAILED",
                "runStateChanged r1 FAILED CHECK_FAILED"), log());
        assertEquals("ready", lastRunEvent().get("reason").get("stepId").asText());
        assertTrue(worker.acts().isEmpty());
    }

    @Test
    void waitForTimeoutFails() throws Exception {
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(waitFor("w", 800, mainHas("exists", "Missing")))));
        assertEquals("runStateChanged r1 FAILED WAIT_TIMEOUT", log().get(2));
    }

    @Test
    void conditionErrorEndsStepWithThatCode() throws Exception {
        worker.addElement(main, Map.of("name", "Load"));
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(check("c", mainHas("exists", "Load")))));
        assertEquals("stepFinished r1 c FAILED AMBIGUOUS_ELEMENT", log().get(1));
    }

    @Test
    void preFalseSendsNothing() throws Exception {
        ObjectNode step = pre(click("go", "invoke", loadButton()), mainHas("exists", "Ready"));
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(step)));
        assertEquals("stepFinished r1 go FAILED STEP_PRECONDITION_FALSE", log().get(1));
        assertTrue(worker.acts().isEmpty());
        assertFalse(journal().contains("\"dispatched\""));
    }

    @Test
    void preErrorSendsNothing() throws Exception {
        ObjectNode step = pre(click("go", "invoke", loadButton()), mainHas("exists", "Ready"));
        worker.failNext("listWindows", "TIMEOUT");
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(step)));
        assertEquals("stepFinished r1 go FAILED TIMEOUT", log().get(1));
        assertTrue(worker.acts().isEmpty());
    }

    @Test
    void targetNotFoundSendsNothing() throws Exception {
        assertEquals(RunState.FAILED,
                runner.run("r1", Scenarios.plan(click("go", "invoke", target("EqMain.exe", "Main", "Nope")))));
        assertEquals("stepFinished r1 go FAILED ELEMENT_NOT_FOUND", log().get(1));
        assertTrue(worker.acts().isEmpty());
    }

    @Test
    void targetReadFailureSendsNothing() throws Exception {
        worker.failNext("snapshot", "TARGET_NOT_RESPONDING");
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(click("go", "invoke", loadButton()))));
        assertEquals("stepFinished r1 go FAILED TARGET_NOT_RESPONDING", log().get(1));
        assertTrue(worker.acts().isEmpty());
    }

    @Test
    void invokeSendsExactlyOneActWithStepId() throws Exception {
        runner.run("r1", Scenarios.plan(check("ready", mainHas("exists", "Load")), click("go", "invoke", loadButton())));
        assertEquals(1, worker.acts().size());
        ObjectNode act = worker.acts().get(0);
        assertEquals("r1:1:x", act.get("id").asText());
        assertEquals("invoke", act.get("op").asText());
        assertEquals(load, act.get("ref").asText());
    }

    @Test
    void defaultActionAndSetValueSendTheirOps() throws Exception {
        ObjectNode scenario = param(scenario(click("a", "defaultAction", loadButton()),
                setValue("b", "<{{v}}>", loadButton())), "v", 8);
        core.onInstructions(list());
        assertEquals(RunState.SUCCEEDED, runner.run("r1", Scenarios.plan(scenario, Map.of("v", "X"))));
        assertEquals(List.of("defaultAction", "setValue"), actOps());
        assertEquals("<X>", worker.acts().get(1).get("value").asText());
        assertEquals("r1:1:x", worker.acts().get(1).get("id").asText());
    }

    @Test
    void pointerActivatesThenClicks() throws Exception {
        assertEquals(RunState.SUCCEEDED, runner.run("r1", Scenarios.plan(click("go", "pointer", loadButton()))));
        assertEquals(List.of("activateWindow", "clickElement"), actOps());
        ObjectNode activate = worker.acts().get(0);
        assertEquals("r1:0:a", activate.get("id").asText());
        assertEquals(main, activate.get("windowId").asText());
        assertEquals(10, activate.get("processId").asInt());
        assertEquals("r1:0:x", worker.acts().get(1).get("id").asText());
        assertEquals(load, worker.acts().get(1).get("ref").asText());
        assertTrue(journal().contains("\"pointer\":true"));
    }

    @Test
    void activationFailureFailsWithoutClick() throws Exception {
        worker.failNext("activateWindow", "FOREGROUND_MISMATCH", false);
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(click("go", "pointer", loadButton()))));
        assertEquals("stepFinished r1 go FAILED FOREGROUND_MISMATCH", log().get(1));
        assertEquals(List.of("activateWindow"), actOps());
        assertFalse(journal().contains("\"dispatched\""));
    }

    @Test
    void dispatchedIsJournaledBeforeTheActIsSent() throws Exception {
        List<Boolean> seen = new ArrayList<>();
        worker.onAct(request -> {
            try {
                seen.add(journal().contains("{\"k\":\"dispatched\",\"runId\":\"r1\",\"stepId\":\"go\",\"pointer\":false}"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        runner.run("r1", Scenarios.plan(click("go", "invoke", loadButton())));
        assertEquals(List.of(true), seen);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PERMISSION_DENIED", "PATTERN_UNSUPPORTED", "PRECONDITION_FAILED", "INVALID_REQUEST",
            "DUPLICATE_COMMAND", "UNKNOWN_OPERATION", "SESSION_LIMIT", "STALE_REFERENCE"})
    void refusedActFails(String code) throws Exception {
        worker.failNext("invoke", code);
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(click("go", "invoke", loadButton()))));
        assertEquals(List.of("stepStarted r1 go", "stepFinished r1 go FAILED " + code,
                "runStateChanged r1 FAILED " + code), log());
    }

    @Test
    void pointerRefusedBeforeInputFails() throws Exception {
        worker.failNext("clickElement", "WINDOW_OBSCURED", false);
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(click("go", "pointer", loadButton()))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTION_OUTCOME_UNKNOWN", "TIMEOUT", "WORKER_TIMEOUT", "WORKER_EXITED", "INTERNAL_ERROR",
            "SOMETHING_NEW"})
    void otherActErrorsAreUnknown(String code) throws Exception {
        worker.failNext("invoke", code);
        ObjectNode step = post(click("go", "invoke", loadButton()), 1000, mainHas("exists", "Load"));
        assertEquals(RunState.UNKNOWN, runner.run("r1", Scenarios.plan(step, click("next", "invoke", loadButton()))));
        assertEquals(List.of("stepStarted r1 go", "stepFinished r1 go UNKNOWN " + code,
                "runStateChanged r1 UNKNOWN " + code), log());
        assertEquals(1, worker.acts().size());
    }

    @Test
    void pointerErrorAfterInputIsUnknown() throws Exception {
        worker.failNext("clickElement", "USER_INPUT_CONFLICT", true);
        assertEquals(RunState.UNKNOWN, runner.run("r1", Scenarios.plan(click("go", "pointer", loadButton()))));
        assertEquals(2, worker.acts().size());
    }

    @Test
    void refusalCodeAfterInputIsUnknown() throws Exception {
        // On Windows a click can be refused with PRECONDITION_FAILED after the pointer already moved.
        worker.failNext("clickElement", "PRECONDITION_FAILED", true);
        assertEquals(RunState.UNKNOWN, runner.run("r1", Scenarios.plan(click("go", "pointer", loadButton()))));
    }

    @Test
    void lastStepAndRunEndShareAJournalLine() throws Exception {
        runner.run("r1", Scenarios.plan(click("go", "invoke", loadButton())));
        String[] lines = journal().split("\n");
        String last = lines[lines.length - 1];
        assertTrue(last.contains("stepFinished") && last.contains("SUCCEEDED"), last);
    }

    @Test
    void postConfirmed() throws Exception {
        worker.onAct(request -> worker.addWindow(10, "Done"));
        ObjectNode step = post(click("go", "invoke", loadButton()), 5000,
                condition("exists", target("EqMain.exe", "Done")));
        assertEquals(RunState.SUCCEEDED, runner.run("r1", Scenarios.plan(step)));
    }

    @Test
    void postUnconfirmedIsUnknown() throws Exception {
        ObjectNode step = post(click("load", "invoke", loadButton()), 1500,
                condition("exists", target("EqMain.exe", "Done")));
        assertEquals(RunState.UNKNOWN, runner.run("r1", Scenarios.plan(step, click("next", "invoke", loadButton()))));
        assertEquals(List.of("stepStarted r1 load", "stepFinished r1 load UNKNOWN POSTCONDITION_UNCONFIRMED",
                "runStateChanged r1 UNKNOWN POSTCONDITION_UNCONFIRMED"), log());
        JsonNode example = Json.MAPPER.readTree(ContractExamplesTest.contractRoot()
                .resolve("examples/valid/events.request/step-unknown.json").toFile()).get("events");
        List<JsonNode> mine = core.pendingEvents(100000);
        for (int i = 0; i < 2; i++) {
            JsonNode event = mine.get(mine.size() - 2 + i);
            assertEquals(names(example.get(i)), names(event));
            assertEquals(names(example.get(i).path("error")), names(event.path("error")));
            assertEquals(names(example.get(i).path("reason")), names(event.path("reason")));
        }
        assertEquals(1500, mine.get(mine.size() - 2).get("elapsedMs").asLong());
        assertEquals(1, worker.acts().size());
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names.stream().sorted().collect(Collectors.toList());
    }

    @Test
    void postConditionErrorIsUnknown() throws Exception {
        worker.onAct(request -> {
            worker.addWindow(10, "Done");
            worker.addWindow(10, "Done");
        });
        ObjectNode step = post(click("go", "invoke", loadButton()), 1000,
                condition("exists", target("EqMain.exe", "Done")));
        assertEquals(RunState.UNKNOWN, runner.run("r1", Scenarios.plan(step)));
        assertEquals("stepFinished r1 go UNKNOWN AMBIGUOUS_WINDOW", log().get(1));
    }

    @Test
    void ensureAllowedIsCalledForTheRunAndBeforeEachActionStep() throws Exception {
        processes.add(20, "Recipe.exe");
        String editor = worker.addWindow(20, "Editor");
        worker.addElement(editor, Map.of("name", "Save"));
        runner.run("r1", Scenarios.plan(click("a", "invoke", loadButton()), check("c", mainHas("exists", "Load")),
                click("b", "pointer", target("Recipe.exe", "Editor", "Save"))));
        assertEquals(List.of("[eqmain.exe, recipe.exe] [activate, invoke, pointer]", "[eqmain.exe] [invoke]",
                "[recipe.exe] [activate, pointer]"), worker.allowedCalls);
    }

    @Test
    void conditionOnlyRunNeverAsksForPermissions() throws Exception {
        runner.run("r1", Scenarios.plan(check("c", mainHas("exists", "Load"))));
        assertTrue(worker.allowedCalls.isEmpty());
    }

    @Test
    void ensureAllowedFailureFailsWithoutAnyStep() throws Exception {
        worker.failEnsureAllowed("WORKER_UNAVAILABLE");
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(click("go", "invoke", loadButton()))));
        assertEquals(List.of("runStateChanged r1 FAILED WORKER_UNAVAILABLE"), log());
        assertTrue(worker.acts().isEmpty());
    }

    @Test
    void generationChangeBeforeActSendsNothing() throws Exception {
        worker.onRead(request -> {
            if (request.get("op").asText().equals("findElement")) worker.setGeneration(2);
        });
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(click("go", "invoke", loadButton()))));
        assertEquals("stepFinished r1 go FAILED WORKER_RESTARTED", log().get(1));
        assertTrue(worker.acts().isEmpty());
        assertFalse(journal().contains("\"dispatched\""));
    }

    @Test
    void stopIsHonoredBetweenSteps() throws Exception {
        worker.onAct(request -> {
            core.onInstructions(list(forRun(3, "stopRun", "r1")));
            worker.addWindow(10, "Done");
        });
        ObjectNode first = post(click("one", "invoke", loadButton()), 1000,
                condition("exists", target("EqMain.exe", "Done")));
        assertEquals(RunState.STOPPED, runner.run("r1", Scenarios.plan(first, click("two", "invoke", loadButton()))));
        assertEquals(List.of("stepStarted r1 one", "stepFinished r1 one OK", "runStateChanged r1 STOPPED STOP_REQUESTED"),
                log());
        assertEquals("two", lastRunEvent().get("reason").get("stepId").asText());
        assertEquals(1, worker.acts().size());
    }

    @Test
    void localStopUsesItsOwnCode() throws Exception {
        worker.onAct(request -> core.localStop());
        assertEquals(RunState.STOPPED, runner.run("r1",
                Scenarios.plan(click("one", "invoke", loadButton()), click("two", "invoke", loadButton()))));
        List<String> log = log();
        assertTrue(log.contains("runStateChanged r1 STOPPED LOCAL_STOP_REQUESTED"), log.toString());
        assertTrue(log.contains("runStateChanged r2 CANCELED LOCAL_STOP_REQUESTED"), log.toString());
    }

    @Test
    void stopBeforeFirstStep() throws Exception {
        core.onInstructions(list(forRun(3, "stopRun", "r1")));
        assertEquals(RunState.STOPPED, runner.run("r1", Scenarios.plan(click("one", "invoke", loadButton()))));
        assertEquals(List.of("runStateChanged r1 STOPPED STOP_REQUESTED"), log());
        assertTrue(worker.requests().isEmpty());
    }

    @Test
    void elapsedMsComesFromTheClock() throws Exception {
        worker.onAct(request -> clock.advance(300));
        runner.run("r1", Scenarios.plan(click("go", "invoke", loadButton())));
        JsonNode finished = core.pendingEvents(100000).stream()
                .filter(event -> event.get("type").asText().equals("stepFinished")).findFirst().get();
        assertEquals(300, finished.get("elapsedMs").asLong());
    }

    @Test
    void paramValuesNeverAppearInEvents() throws Exception {
        ObjectNode scenario = param(scenario(setValue("a", "{{v}}", loadButton()),
                click("b", "invoke", target("EqMain.exe", "Main", "{{v}}"))), "v", 32);
        assertEquals(RunState.FAILED, runner.run("r1", Scenarios.plan(scenario, Map.of("v", "SECRET-VALUE"))));
        assertEquals("SECRET-VALUE", worker.acts().get(0).get("value").asText());
        for (JsonNode event : core.pendingEvents(100000)) assertFalse(event.toString().contains("SECRET-VALUE"));
        for (String line : journal().split("\n"))
            for (JsonNode record : Json.MAPPER.readTree(line).get("records"))
                if (!record.get("k").asText().equals("instruction"))
                    assertFalse(record.toString().contains("SECRET-VALUE"), record.toString());
    }
}
