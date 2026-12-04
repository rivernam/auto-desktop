package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Builders for scenario JSON used by the supervisor tests. */
final class Scenarios {
    private Scenarios() { }

    static ObjectNode scenario(ObjectNode... steps) {
        ObjectNode root = Json.MAPPER.createObjectNode().put("schemaVersion", 1).put("scenarioId", "s")
                .put("version", 1).put("name", "Test").put("equipmentModel", "M").put("pcRole", "MAIN");
        ArrayNode array = root.putArray("steps");
        for (ObjectNode step : steps) array.add(step);
        return root;
    }

    static ObjectNode param(ObjectNode scenario, String name, int maxLength, String... allowed) {
        ObjectNode params = scenario.has("params") ? (ObjectNode) scenario.get("params") : scenario.putObject("params");
        ObjectNode param = params.putObject(name).put("type", "string").put("maxLength", maxLength);
        if (allowed.length > 0) {
            ArrayNode values = param.putArray("enum");
            for (String value : allowed) values.add(value);
        }
        return scenario;
    }

    static ObjectNode target(String process, String title) {
        ObjectNode target = Json.MAPPER.createObjectNode().put("process", process);
        target.putObject("window").put("title", title);
        return target;
    }

    static ObjectNode target(String process, String title, String elementName) {
        ObjectNode target = target(process, title);
        target.putObject("element").put("name", elementName);
        return target;
    }

    static ObjectNode condition(String state, ObjectNode target) {
        ObjectNode condition = Json.MAPPER.createObjectNode().put("state", state);
        condition.set("target", target);
        return condition;
    }

    static ObjectNode check(String id, ObjectNode condition) {
        ObjectNode step = Json.MAPPER.createObjectNode().put("id", id).put("do", "check");
        step.set("condition", condition);
        return step;
    }

    static ObjectNode waitFor(String id, long timeoutMs, ObjectNode condition) {
        ObjectNode step = Json.MAPPER.createObjectNode().put("id", id).put("do", "waitFor").put("timeoutMs", timeoutMs);
        step.set("condition", condition);
        return step;
    }

    static ObjectNode click(String id, String method, ObjectNode target) {
        ObjectNode step = Json.MAPPER.createObjectNode().put("id", id).put("do", "click").put("method", method);
        step.set("target", target);
        return step;
    }

    static ObjectNode setValue(String id, String value, ObjectNode target) {
        ObjectNode step = Json.MAPPER.createObjectNode().put("id", id).put("do", "setValue").put("value", value);
        step.set("target", target);
        return step;
    }

    static ObjectNode pre(ObjectNode step, ObjectNode... conditions) {
        ArrayNode array = step.putArray("pre");
        for (ObjectNode condition : conditions) array.add(condition);
        return step;
    }

    static ObjectNode post(ObjectNode step, long timeoutMs, ObjectNode... conditions) {
        ArrayNode array = step.putObject("post").put("timeoutMs", timeoutMs).putArray("conditions");
        for (ObjectNode condition : conditions) array.add(condition);
        return step;
    }

    static byte[] bytes(ObjectNode scenario) {
        return scenario.toString().getBytes(StandardCharsets.UTF_8);
    }

    static RunPlan plan(ObjectNode scenario, Map<String, String> params) {
        try {
            return ScenarioValidator.plan(bytes(scenario), params);
        } catch (ScenarioValidator.Invalid e) {
            throw new AssertionError(e.code + ": " + e.getMessage(), e);
        }
    }

    static RunPlan plan(ObjectNode... steps) {
        return plan(scenario(steps), Map.of());
    }
}
