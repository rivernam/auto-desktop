package dev.desktop.supervisor;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** A validated scenario with the run values already put in. Kept in memory only. */
final class RunPlan {
    final String scenarioId;
    final int version;
    final String name;
    final List<Step> steps;
    /** Lower-case process names of the action steps. Condition-only processes are not here. */
    final Set<String> actionProcesses;
    /** Worker action permissions the action steps need. */
    final Set<String> requiredActions;

    RunPlan(String scenarioId, int version, String name, List<Step> steps, Set<String> actionProcesses,
            Set<String> requiredActions) {
        this.scenarioId = scenarioId;
        this.version = version;
        this.name = name;
        this.steps = List.copyOf(steps);
        this.actionProcesses = Set.copyOf(actionProcesses);
        this.requiredActions = Set.copyOf(requiredActions);
    }

    static final class Step {
        final String id;
        /** click, setValue, waitFor or check. */
        final String kind;
        /** For click: invoke, defaultAction or pointer. */
        final String method;
        final Target target;
        final String value;
        final boolean critical;
        final List<Condition> pre;
        final List<Condition> post;
        final long postTimeoutMs;
        final Condition condition;
        final long timeoutMs;

        Step(String id, String kind, String method, Target target, String value, boolean critical,
                List<Condition> pre, List<Condition> post, long postTimeoutMs, Condition condition, long timeoutMs) {
            this.id = id;
            this.kind = kind;
            this.method = method;
            this.target = target;
            this.value = value;
            this.critical = critical;
            this.pre = List.copyOf(pre);
            this.post = List.copyOf(post);
            this.postTimeoutMs = postTimeoutMs;
            this.condition = condition;
            this.timeoutMs = timeoutMs;
        }

        boolean action() {
            return kind.equals("click") || kind.equals("setValue");
        }

        boolean pointer() {
            return "pointer".equals(method);
        }

        /** The worker action permissions this step needs. */
        Set<String> actions() {
            if (kind.equals("setValue")) return Set.of("setValue");
            if (!kind.equals("click")) return Set.of();
            return pointer() ? Set.of("pointer", "activate") : Set.of(method);
        }
    }

    static final class Target {
        final String process;
        final String windowTitle;
        final String backend;
        final Map<String, String> scope;
        final Map<String, String> element;

        Target(String process, String windowTitle, String backend, Map<String, String> scope,
                Map<String, String> element) {
            this.process = process;
            this.windowTitle = windowTitle;
            this.backend = backend;
            this.scope = scope;
            this.element = element;
        }
    }

    static final class Condition {
        final String state;
        final Target target;

        Condition(String state, Target target) {
            this.state = state;
            this.target = target;
        }
    }
}
