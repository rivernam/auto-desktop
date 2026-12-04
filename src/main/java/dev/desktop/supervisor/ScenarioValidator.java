package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Checks a scenario file (schema, then the rules a schema cannot express), checks the run values
 * against the declarations, and builds the run plan. Messages never contain run values.
 */
final class ScenarioValidator {
    private static final Pattern PARAM_NAME = Pattern.compile("[A-Za-z0-9_]{1,32}");

    private ScenarioValidator() { }

    static final class Invalid extends Exception {
        private static final long serialVersionUID = 1L;
        /** SCENARIO_INVALID or PARAMS_INVALID. */
        final String code;

        Invalid(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    static RunPlan plan(byte[] scenarioBytes, Map<String, String> params) throws Invalid {
        JsonNode scenario = parseAndValidate(scenarioBytes);
        checkParams(scenario.path("params"), params);
        List<RunPlan.Step> steps = new ArrayList<>();
        Set<String> processes = new TreeSet<>();
        Set<String> actions = new TreeSet<>();
        for (JsonNode node : scenario.get("steps")) {
            RunPlan.Step step = step(node, params);
            steps.add(step);
            if (step.action()) {
                processes.add(step.target.process.toLowerCase(Locale.ROOT));
                actions.addAll(step.actions());
            }
        }
        return new RunPlan(scenario.get("scenarioId").asText(), scenario.get("version").asInt(),
                scenario.get("name").asText(), steps, processes, actions);
    }

    /** Schema and semantic checks only. The authoring tool can use this without run values. */
    static JsonNode parseAndValidate(byte[] scenarioBytes) throws Invalid {
        JsonNode scenario;
        try {
            scenario = Json.MAPPER.readTree(scenarioBytes);
        } catch (IOException e) {
            throw invalid("The scenario is not valid JSON.");
        }
        if (scenario == null || scenario.isMissingNode()) throw invalid("The scenario is empty.");
        Set<ValidationMessage> errors = ContractSchemas.schemaFor("scenario").validate(scenario);
        if (!errors.isEmpty()) {
            ValidationMessage first = errors.iterator().next();
            throw invalid("The scenario does not match the format at " + first.getInstanceLocation()
                    + " (" + first.getType() + ").");
        }
        Set<String> declared = new HashSet<>();
        scenario.path("params").fields().forEachRemaining(entry -> declared.add(entry.getKey()));
        for (Map.Entry<String, JsonNode> entry : iterable(scenario.path("params"))) {
            int maxLength = entry.getValue().get("maxLength").asInt();
            for (JsonNode value : entry.getValue().path("enum"))
                if (codePoints(value.asText()) > maxLength)
                    throw invalid("An allowed value of run value '" + entry.getKey() + "' is longer than maxLength.");
        }
        Set<String> ids = new HashSet<>();
        for (JsonNode step : scenario.get("steps"))
            if (!ids.add(step.get("id").asText()))
                throw invalid("Step id '" + step.get("id").asText() + "' is used more than once.");
        checkPlaceholders(scenario, "", false, declared);
        return scenario;
    }

    private static Iterable<Map.Entry<String, JsonNode>> iterable(JsonNode object) {
        return object::fields;
    }

    private static Invalid invalid(String message) {
        return new Invalid("SCENARIO_INVALID", message);
    }

    /** Placeholders may appear only in window titles, locator values and setValue values. */
    private static void checkPlaceholders(JsonNode node, String path, boolean allowed, Set<String> declared)
            throws Invalid {
        if (node.isTextual()) {
            String text = node.asText();
            if (!text.contains("{{")) return;
            if (!allowed) throw invalid("A placeholder is not allowed at " + path + ".");
            for (String name : placeholderNames(text, path))
                if (!declared.contains(name)) throw invalid("Run value '" + name + "' at " + path + " is not declared.");
        } else if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : iterable(node)) {
                String key = entry.getKey();
                if (path.isEmpty() && key.equals("params")) continue;
                String child = path + "/" + key;
                boolean childAllowed = child.endsWith("/window/title") || path.endsWith("/scope")
                        || path.endsWith("/element") || (key.equals("value") && path.matches("/steps/\\d+"));
                checkPlaceholders(entry.getValue(), child, childAllowed, declared);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) checkPlaceholders(node.get(i), path + "/" + i, false, declared);
        }
    }

    private static List<String> placeholderNames(String text, String path) throws Invalid {
        List<String> names = new ArrayList<>();
        int from = 0;
        while (true) {
            int open = text.indexOf("{{", from);
            if (open < 0) return names;
            int close = text.indexOf("}}", open + 2);
            String name = close < 0 ? null : text.substring(open + 2, close);
            if (name == null || !PARAM_NAME.matcher(name).matches())
                throw invalid("A placeholder at " + path + " is malformed.");
            names.add(name);
            from = close + 2;
        }
    }

    private static void checkParams(JsonNode declarations, Map<String, String> params) throws Invalid {
        Set<String> declared = new HashSet<>();
        declarations.fieldNames().forEachRemaining(declared::add);
        if (!declared.equals(params.keySet()))
            throw new Invalid("PARAMS_INVALID", "The run values do not match the declared names.");
        for (Map.Entry<String, JsonNode> entry : iterable(declarations)) {
            String name = entry.getKey();
            String value = params.get(name);
            boolean ok = value != null && !value.isEmpty()
                    && codePoints(value) <= entry.getValue().get("maxLength").asInt()
                    && value.chars().noneMatch(c -> c <= 0x1f || c == 0x7f);
            if (ok && entry.getValue().has("enum")) {
                ok = false;
                for (JsonNode allowed : entry.getValue().get("enum")) ok |= allowed.asText().equals(value);
            }
            if (!ok) throw new Invalid("PARAMS_INVALID", "Run value '" + name + "' does not satisfy its declaration.");
        }
    }

    private static int codePoints(String text) {
        return text.codePointCount(0, text.length());
    }

    /** One left-to-right pass; the inserted text is not scanned again. */
    private static String substitute(String text, Map<String, String> params) {
        StringBuilder out = new StringBuilder();
        int from = 0;
        while (true) {
            int open = text.indexOf("{{", from);
            if (open < 0) return out.append(text, from, text.length()).toString();
            int close = text.indexOf("}}", open + 2);
            out.append(text, from, open).append(params.get(text.substring(open + 2, close)));
            from = close + 2;
        }
    }

    private static RunPlan.Step step(JsonNode node, Map<String, String> params) {
        String kind = node.get("do").asText();
        List<RunPlan.Condition> pre = new ArrayList<>();
        for (JsonNode condition : node.path("pre")) pre.add(condition(condition, params));
        List<RunPlan.Condition> post = new ArrayList<>();
        for (JsonNode condition : node.path("post").path("conditions")) post.add(condition(condition, params));
        return new RunPlan.Step(node.get("id").asText(), kind,
                node.has("method") ? node.get("method").asText() : null,
                node.has("target") ? target(node.get("target"), params) : null,
                node.has("value") ? substitute(node.get("value").asText(), params) : null,
                node.path("critical").asBoolean(false), pre, post, node.path("post").path("timeoutMs").asLong(0),
                node.has("condition") ? condition(node.get("condition"), params) : null,
                node.path("timeoutMs").asLong(0));
    }

    private static RunPlan.Condition condition(JsonNode node, Map<String, String> params) {
        return new RunPlan.Condition(node.get("state").asText(), target(node.get("target"), params));
    }

    private static RunPlan.Target target(JsonNode node, Map<String, String> params) {
        return new RunPlan.Target(node.get("process").asText(),
                substitute(node.get("window").get("title").asText(), params),
                node.has("backend") ? node.get("backend").asText() : null,
                locator(node.get("scope"), params), locator(node.get("element"), params));
    }

    private static Map<String, String> locator(JsonNode node, Map<String, String> params) {
        if (node == null) return null;
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : iterable(node))
            out.put(entry.getKey(), substitute(entry.getValue().asText(), params));
        return java.util.Collections.unmodifiableMap(out);
    }
}
