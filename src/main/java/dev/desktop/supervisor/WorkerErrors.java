package dev.desktop.supervisor;

import java.util.Set;

/**
 * Sorts a failed action request into "refused before anything was sent" and "may have taken effect".
 * The lists were checked against every throw site of the Java worker (design section 9.4); a code
 * that is not listed, including one added later, counts as "may have taken effect".
 */
final class WorkerErrors {
    /** Thrown only before the native action call or the first input event. */
    private static final Set<String> BEFORE_DISPATCH = Set.of("PERMISSION_DENIED", "PATTERN_UNSUPPORTED",
            "PRECONDITION_FAILED", "STALE_REFERENCE", "INVALID_REQUEST", "DUPLICATE_COMMAND", "UNKNOWN_OPERATION",
            "SESSION_LIMIT", "WORKER_RESTARTED");
    /** Physical-input refusals; before any input only when the error says inputSent is false. */
    private static final Set<String> INPUT_REFUSALS = Set.of("INPUT_UNAVAILABLE", "INPUT_DESKTOP_UNAVAILABLE",
            "INTEGRITY_MISMATCH", "FOREGROUND_MISMATCH", "WINDOW_OBSCURED", "USER_INPUT_CONFLICT",
            "BOUNDS_UNVERIFIED", "INPUT_BLOCKED");

    private WorkerErrors() { }

    static boolean refusedBeforeDispatch(WorkerFailure failure) {
        // inputSent true overrides every code: a click can be refused after the pointer has moved.
        if (Boolean.TRUE.equals(failure.inputSent)) return false;
        if (BEFORE_DISPATCH.contains(failure.code)) return true;
        return INPUT_REFUSALS.contains(failure.code) && Boolean.FALSE.equals(failure.inputSent);
    }
}
