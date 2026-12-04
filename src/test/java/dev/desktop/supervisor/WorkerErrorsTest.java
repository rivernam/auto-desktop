package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkerErrorsTest {
    @ParameterizedTest
    @ValueSource(strings = {"PERMISSION_DENIED", "PATTERN_UNSUPPORTED", "PRECONDITION_FAILED", "STALE_REFERENCE",
            "INVALID_REQUEST", "DUPLICATE_COMMAND", "UNKNOWN_OPERATION", "SESSION_LIMIT", "WORKER_RESTARTED"})
    void refusedCodes(String code) {
        assertTrue(WorkerErrors.refusedBeforeDispatch(new WorkerFailure(code, null)));
        assertTrue(WorkerErrors.refusedBeforeDispatch(new WorkerFailure(code, false)));
        assertFalse(WorkerErrors.refusedBeforeDispatch(new WorkerFailure(code, true)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"INPUT_UNAVAILABLE", "INPUT_DESKTOP_UNAVAILABLE", "INTEGRITY_MISMATCH",
            "FOREGROUND_MISMATCH", "WINDOW_OBSCURED", "USER_INPUT_CONFLICT", "BOUNDS_UNVERIFIED", "INPUT_BLOCKED"})
    void inputCodesNeedInputSentFalse(String code) {
        assertTrue(WorkerErrors.refusedBeforeDispatch(new WorkerFailure(code, false)));
        assertFalse(WorkerErrors.refusedBeforeDispatch(new WorkerFailure(code, true)));
        assertFalse(WorkerErrors.refusedBeforeDispatch(new WorkerFailure(code, null)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTION_OUTCOME_UNKNOWN", "ACTION_FAILED", "TIMEOUT", "TARGET_NOT_RESPONDING",
            "INTERNAL_ERROR", "WORKER_TIMEOUT", "WORKER_EXITED", "SOMETHING_NEW"})
    void everythingElseIsUnknown(String code) {
        assertFalse(WorkerErrors.refusedBeforeDispatch(new WorkerFailure(code, null)));
        assertFalse(WorkerErrors.refusedBeforeDispatch(new WorkerFailure(code, false)));
        assertFalse(WorkerErrors.refusedBeforeDispatch(new WorkerFailure(code, true)));
    }
}
