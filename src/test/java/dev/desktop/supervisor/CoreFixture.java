package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;

/** Shared helpers for the tests that drive an AgentCore. */
final class CoreFixture {
    static final String SHA = "a".repeat(64);
    static final Assignment ASSIGNED = new Assignment("E1", "M", "MAIN");

    private CoreFixture() { }

    static ObjectNode instr(long seq, String type) {
        return Json.MAPPER.createObjectNode().put("seq", seq).put("type", type).put("issuedAt", "2026-12-04T00:00:00Z");
    }

    static ObjectNode run(long seq, String runId) {
        ObjectNode node = instr(seq, "runScenario").put("runId", runId).put("scenarioId", "s").put("version", 1)
                .put("sha256", SHA);
        node.putObject("params");
        return node;
    }

    static ObjectNode forRun(long seq, String type, String runId) {
        return instr(seq, type).put("runId", runId);
    }

    static ArrayNode list(JsonNode... instructions) {
        ArrayNode array = Json.MAPPER.createArrayNode();
        for (JsonNode instruction : instructions) array.add(instruction);
        return array;
    }

    /** One short string per pending event: type, then run or seq, state or outcome, and code. */
    static List<String> events(AgentCore core) {
        List<String> out = new ArrayList<>();
        for (JsonNode event : core.pendingEvents(100000)) out.add(summary(event));
        return out;
    }

    static String summary(JsonNode event) {
        StringBuilder text = new StringBuilder(event.get("type").asText());
        for (String field : new String[] {"runId", "seq", "stepId", "state", "outcome", "cause"})
            if (event.has(field)) text.append(' ').append(event.get(field).asText());
        if (event.has("code")) text.append(' ').append(event.get("code").asText());
        if (event.has("reason")) text.append(' ').append(event.get("reason").get("code").asText());
        if (event.has("error")) text.append(' ').append(event.get("error").get("code").asText());
        return text.toString();
    }
}
