package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;
import org.junit.jupiter.api.Test;

class RunStateTest {
    @Test
    void allowedTransitionsMatchTheContract() {
        Set<String> allowed = Set.of("null>QUEUED", "null>REJECTED", "QUEUED>CANCELED", "QUEUED>FAILED",
                "QUEUED>RUNNING", "RUNNING>SUCCEEDED", "RUNNING>FAILED", "RUNNING>STOPPED", "RUNNING>UNKNOWN");
        RunState[] from = new RunState[RunState.values().length + 1];
        System.arraycopy(RunState.values(), 0, from, 1, RunState.values().length);
        for (RunState before : from)
            for (RunState after : RunState.values())
                assertEquals(allowed.contains(before + ">" + after), RunState.allowed(before, after),
                        before + ">" + after);
    }

    @Test
    void terminalStates() {
        for (RunState state : RunState.values())
            assertEquals(state != RunState.QUEUED && state != RunState.RUNNING, state.terminal(), state.name());
    }
}
