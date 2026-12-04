package dev.desktop.supervisor;

import static dev.desktop.supervisor.Scenarios.bytes;
import static dev.desktop.supervisor.Scenarios.click;
import static dev.desktop.supervisor.Scenarios.param;
import static dev.desktop.supervisor.Scenarios.scenario;
import static dev.desktop.supervisor.Scenarios.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PreflightTest {
    @TempDir Path dir;
    private ScenarioStore store;
    private final byte[] good = bytes(param(scenario(click("a", "invoke", target("P.exe", "W", "{{v}}"))), "v", 4));
    private final Optional<Assignment> assigned = Optional.of(new Assignment("E1", "M", "MAIN"));
    private final ScenarioFetcher none = (id, version) -> Optional.empty();

    @BeforeEach
    void store() {
        store = new ScenarioStore(dir);
    }

    private QueuedRun run(byte[] scenario, Map<String, String> params) {
        return new QueuedRun("r1", "s", 1, ScenarioStore.sha256Hex(scenario), params);
    }

    private String code(QueuedRun run, Optional<Assignment> assignment, boolean locked, ScenarioFetcher fetcher) {
        return assertThrows(Preflight.Failed.class,
                () -> Preflight.check(run, assignment, store, () -> locked, fetcher)).reason.code;
    }

    @Test
    void storedScenarioPasses() throws Exception {
        store.save("s", 1, good, ScenarioStore.sha256Hex(good));
        RunPlan plan = Preflight.check(run(good, Map.of("v", "x")), assigned, store, () -> false, none);
        assertEquals("x", plan.steps.get(0).target.element.get("name"));
    }

    @Test
    void lockedScreenFailsFirst() {
        assertEquals("SCREEN_LOCKED", code(run(good, Map.of()), Optional.empty(), true, none));
    }

    @Test
    void missingScenarioIsFetchedAndSaved() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Preflight.check(run(good, Map.of("v", "x")), assigned, store, () -> false, (id, version) -> {
            calls.incrementAndGet();
            assertEquals("s", id);
            assertEquals(1, version);
            return Optional.of(good);
        });
        assertEquals(1, calls.get());
        assertTrue(store.read("s", 1).isPresent());
    }

    @Test
    void missingAndNotFetchable() {
        assertEquals("SCENARIO_UNAVAILABLE", code(run(good, Map.of("v", "x")), assigned, false, none));
        assertEquals("SCENARIO_UNAVAILABLE", code(run(good, Map.of("v", "x")), assigned, false, (id, version) -> {
            throw new IOException("offline");
        }));
    }

    @Test
    void fetchedHashStillWrong() throws Exception {
        byte[] other = bytes(scenario(click("a", "invoke", target("P.exe", "W", "other"))));
        assertEquals("SCENARIO_HASH_MISMATCH",
                code(run(good, Map.of("v", "x")), assigned, false, (id, version) -> Optional.of(other)));
        assertFalse(store.read("s", 1).isPresent());
    }

    @Test
    void storedHashDiffersThenFetchSucceeds() throws Exception {
        byte[] old = bytes(scenario(click("a", "invoke", target("P.exe", "W", "old"))));
        store.save("s", 1, old, ScenarioStore.sha256Hex(old));
        RunPlan plan = Preflight.check(run(good, Map.of("v", "x")), assigned, store, () -> false,
                (id, version) -> Optional.of(good));
        assertEquals("x", plan.steps.get(0).target.element.get("name"));
        assertEquals(ScenarioStore.sha256Hex(good), store.list().get("s@1"));
    }

    @Test
    void invalidScenario() throws Exception {
        byte[] bad = "{}".getBytes();
        store.save("s", 1, bad, ScenarioStore.sha256Hex(bad));
        assertEquals("SCENARIO_INVALID", code(run(bad, Map.of()), assigned, false, none));
    }

    @Test
    void scenarioIdOrVersionInsideTheFileMustMatchTheInstruction() throws Exception {
        ObjectNode other = scenario(click("a", "invoke", target("P.exe", "W", "E"))).put("version", 2);
        byte[] bytes = bytes(other);
        store.save("s", 1, bytes, ScenarioStore.sha256Hex(bytes));
        assertEquals("SCENARIO_INVALID", code(run(bytes, Map.of()), assigned, false, none));
    }

    @Test
    void modelAndRoleMismatch() throws Exception {
        store.save("s", 1, good, ScenarioStore.sha256Hex(good));
        QueuedRun run = run(good, Map.of("v", "x"));
        assertEquals("MODEL_MISMATCH", code(run, Optional.of(new Assignment("E1", "Other", "MAIN")), false, none));
        assertEquals("PC_ROLE_MISMATCH", code(run, Optional.of(new Assignment("E1", "M", "SUB")), false, none));
        assertEquals("MODEL_MISMATCH", code(run, Optional.empty(), false, none));
    }

    @Test
    void paramsInvalid() throws Exception {
        store.save("s", 1, good, ScenarioStore.sha256Hex(good));
        assertEquals("PARAMS_INVALID", code(run(good, Map.of("v", "toolong")), assigned, false, none));
    }

    @Test
    void orderIsLockHashSchemaModelParams() throws Exception {
        ObjectNode broken = param(scenario(click("a", "invoke", target("P.exe", "W", "{{v}}"))), "v", 4);
        broken.put("unexpected", true);
        byte[] bad = bytes(broken);
        Optional<Assignment> wrong = Optional.of(new Assignment("E1", "Other", "MAIN"));
        QueuedRun missing = run(bad, Map.of());
        assertEquals("SCREEN_LOCKED", code(missing, wrong, true, none));
        assertEquals("SCENARIO_UNAVAILABLE", code(missing, wrong, false, none));
        store.save("s", 1, bad, ScenarioStore.sha256Hex(bad));
        assertEquals("SCENARIO_INVALID", code(missing, wrong, false, none));
        store.save("s", 1, good, ScenarioStore.sha256Hex(good));
        QueuedRun fixed = run(good, Map.of());
        assertEquals("MODEL_MISMATCH", code(fixed, wrong, false, none));
        assertEquals("PARAMS_INVALID", code(fixed, assigned, false, none));
    }
}
