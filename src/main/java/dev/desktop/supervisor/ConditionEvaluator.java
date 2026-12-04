package dev.desktop.supervisor;

import java.time.Clock;
import java.util.List;
import java.util.Set;

/** Decides exists, absent, enabled and disabled, once or by polling until a time limit. */
final class ConditionEvaluator {
    static final long POLL_MS = 250;
    /** Errors that can pass by themselves; while waiting they mean "not yet". */
    private static final Set<String> TRANSIENT = Set.of("TIMEOUT", "TARGET_NOT_RESPONDING", "STALE_REFERENCE",
            "WINDOW_NOT_READABLE");

    enum Verdict { TRUE, FALSE }

    /** Neither true nor false: the target is ambiguous or could not be read. */
    static final class ConditionError extends Exception {
        private static final long serialVersionUID = 1L;
        final String code;

        ConditionError(String code) {
            super(code);
            this.code = code;
        }
    }

    private final TargetResolver resolver;
    private final Clock clock;
    private final Sleeper sleeper;

    ConditionEvaluator(TargetResolver resolver, Clock clock, Sleeper sleeper) {
        this.resolver = resolver;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    Verdict check(RunPlan.Condition condition) throws ConditionError {
        boolean wantPresent = !condition.state.equals("absent");
        try {
            TargetResolver.Resolved resolved = resolver.resolve(condition.target);
            boolean holds;
            if (condition.state.equals("exists")) holds = true;
            else if (condition.state.equals("absent")) holds = false;
            else {
                // A window has no enabled flag of its own: a window that is there counts as enabled.
                boolean enabled = resolved.element == null || resolved.element.path("enabled").asBoolean(false);
                holds = condition.state.equals("enabled") == enabled;
            }
            return holds ? Verdict.TRUE : Verdict.FALSE;
        } catch (TargetResolver.NotResolved notResolved) {
            if (!notResolved.absence) throw new ConditionError(notResolved.code);
            return wantPresent ? Verdict.FALSE : Verdict.TRUE;
        } catch (WorkerFailure failure) {
            throw new ConditionError(failure.code);
        }
    }

    /** True once all conditions hold; false when the time limit passes. Checks at least once. */
    boolean waitAll(List<RunPlan.Condition> conditions, long timeoutMs) throws ConditionError, InterruptedException {
        long deadline = clock.millis() + timeoutMs;
        while (true) {
            if (allHold(conditions)) return true;
            long left = deadline - clock.millis();
            if (left <= 0) return false;
            sleeper.sleep(Math.min(POLL_MS, left));
        }
    }

    private boolean allHold(List<RunPlan.Condition> conditions) throws ConditionError {
        for (RunPlan.Condition condition : conditions) {
            try {
                if (check(condition) == Verdict.FALSE) return false;
            } catch (ConditionError error) {
                if (!TRANSIENT.contains(error.code)) throw error;
                return false;
            }
        }
        return true;
    }
}
