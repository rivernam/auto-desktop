package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Runs one scenario step by step. An action is handed to the worker once; before that hand-over a
 * failure is FAILED, after it every failure is UNKNOWN and nothing is sent again.
 */
final class StepRunner {
    private static final Map<String, String> MESSAGES = Map.ofEntries(
            Map.entry("CHECK_FAILED", "The checked condition does not hold."),
            Map.entry("WAIT_TIMEOUT", "The condition did not hold within the time limit."),
            Map.entry("STEP_PRECONDITION_FALSE", "A condition required before the action does not hold."),
            Map.entry("POSTCONDITION_UNCONFIRMED", "The post conditions were not confirmed within the time limit."),
            Map.entry("PROCESS_NOT_FOUND", "The target process is not running."),
            Map.entry("WINDOW_NOT_FOUND", "The target window was not found."),
            Map.entry("AMBIGUOUS_WINDOW", "More than one window matches the target."),
            Map.entry("ELEMENT_NOT_FOUND", "The target element was not found."),
            Map.entry("AMBIGUOUS_ELEMENT", "More than one element matches the target."),
            Map.entry("WORKER_RESTARTED", "The execution worker was restarted during the step."),
            Map.entry("WORKER_UNAVAILABLE", "The execution worker could not be started."),
            Map.entry("WORKER_TIMEOUT", "The execution worker did not answer in time."),
            Map.entry("WORKER_EXITED", "The execution worker exited during the request."),
            Map.entry("STOP_REQUESTED", "The server asked to stop the run."),
            Map.entry("LOCAL_STOP_REQUESTED", "An operator stopped the run at the equipment PC."));

    private final AgentCore core;
    private final WorkerPort worker;
    private final Clock clock;
    private final TargetResolver resolver;
    private final ConditionEvaluator conditions;

    StepRunner(AgentCore core, WorkerPort worker, ProcessTable processes, Clock clock, Sleeper sleeper) {
        this.core = core;
        this.worker = worker;
        this.clock = clock;
        this.resolver = new TargetResolver(worker, processes);
        this.conditions = new ConditionEvaluator(resolver, clock, sleeper);
    }

    /** How one step ended. */
    private static final class Outcome {
        static final Outcome OK = new Outcome("OK", null);
        final String outcome;
        final String code;

        private Outcome(String outcome, String code) {
            this.outcome = outcome;
            this.code = code;
        }

        static Outcome failed(String code) {
            return new Outcome("FAILED", code);
        }

        static Outcome unknown(String code) {
            return new Outcome("UNKNOWN", code);
        }
    }

    /** Runs a RUNNING run to its end, reports it finished, and returns the final state. */
    RunState run(String runId, RunPlan plan) throws InterruptedException {
        if (!plan.actionProcesses.isEmpty()) {
            try {
                worker.ensureAllowed(plan.actionProcesses, plan.requiredActions);
            } catch (WorkerFailure failure) {
                return finish(runId, RunState.FAILED, failure.code, null);
            }
        }
        for (int index = 0; index < plan.steps.size(); index++) {
            RunPlan.Step step = plan.steps.get(index);
            // A stop is honored only here, between steps: a started step runs through its post check.
            Optional<String> stop = core.stopRequestCode(runId);
            if (stop.isPresent()) return finish(runId, RunState.STOPPED, stop.get(), step.id);
            core.stepStarted(runId, step.id, index);
            long started = clock.millis();
            Outcome outcome = execute(runId, index, step);
            long elapsed = clock.millis() - started;
            if (outcome != Outcome.OK) {
                RunState state = outcome.outcome.equals("FAILED") ? RunState.FAILED : RunState.UNKNOWN;
                core.stepFinished(runId, step.id, index, outcome.outcome, elapsed, reason(outcome.code, null),
                        state, reason(outcome.code, step.id));
                return state;
            }
            // The last step and the run end together, in one journal line.
            boolean last = index == plan.steps.size() - 1;
            core.stepFinished(runId, step.id, index, "OK", elapsed, null, last ? RunState.SUCCEEDED : null, null);
        }
        if (plan.steps.isEmpty()) core.finishRun(runId, RunState.SUCCEEDED, null);
        return RunState.SUCCEEDED;
    }

    private RunState finish(String runId, RunState state, String code, String stepId) {
        core.finishRun(runId, state, reason(code, stepId));
        return state;
    }

    private static Reason reason(String code, String stepId) {
        // Worker codes pass through as they are; the text never carries run values or screen content.
        return new Reason(code, MESSAGES.getOrDefault(code, "The execution worker reported " + code + "."), stepId);
    }

    private Outcome execute(String runId, int index, RunPlan.Step step) throws InterruptedException {
        try {
            if (step.kind.equals("check"))
                return conditions.check(step.condition) == ConditionEvaluator.Verdict.TRUE ? Outcome.OK
                        : Outcome.failed("CHECK_FAILED");
            if (step.kind.equals("waitFor"))
                return conditions.waitAll(java.util.List.of(step.condition), step.timeoutMs) ? Outcome.OK
                        : Outcome.failed("WAIT_TIMEOUT");
        } catch (ConditionEvaluator.ConditionError error) {
            return Outcome.failed(error.code);
        }
        return act(runId, index, step);
    }

    private Outcome act(String runId, int index, RunPlan.Step step) throws InterruptedException {
        long generation;
        TargetResolver.Resolved target;
        try {
            worker.ensureAllowed(Set.of(step.target.process.toLowerCase(Locale.ROOT)), step.actions());
            // From here on a restarted worker must not receive this step's action.
            generation = worker.generation();
            for (RunPlan.Condition condition : step.pre)
                if (conditions.check(condition) == ConditionEvaluator.Verdict.FALSE)
                    return Outcome.failed("STEP_PRECONDITION_FALSE");
            target = resolver.resolve(step.target);
            if (step.pointer())
                worker.act(generation, () -> { }, request(runId, index, "a", "activateWindow")
                        .put("windowId", target.window.windowId).put("processId", target.window.processId));
        } catch (ConditionEvaluator.ConditionError error) {
            return Outcome.failed(error.code);
        } catch (TargetResolver.NotResolved notResolved) {
            return Outcome.failed(notResolved.code);
        } catch (WorkerFailure failure) {
            // Nothing that touches the equipment has been sent yet, whatever the code.
            return Outcome.failed(failure.code);
        }

        String op = step.kind.equals("setValue") ? "setValue" : step.pointer() ? "clickElement" : step.method;
        ObjectNode request = request(runId, index, "x", op).put("ref", target.element.get("ref").asText());
        if (step.kind.equals("setValue")) request.put("value", step.value);
        try {
            worker.act(generation, () -> core.dispatched(runId, step.id, step.pointer()), request);
        } catch (WorkerFailure failure) {
            return WorkerErrors.refusedBeforeDispatch(failure) ? Outcome.failed(failure.code)
                    : Outcome.unknown(failure.code);
        }

        if (step.post.isEmpty()) return Outcome.OK;
        try {
            return conditions.waitAll(step.post, step.postTimeoutMs) ? Outcome.OK
                    : Outcome.unknown("POSTCONDITION_UNCONFIRMED");
        } catch (ConditionEvaluator.ConditionError error) {
            return Outcome.unknown(error.code);
        }
    }

    private static ObjectNode request(String runId, int index, String suffix, String op) {
        return Json.MAPPER.createObjectNode().put("id", runId + ":" + index + ":" + suffix).put("op", op);
    }
}
