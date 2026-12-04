package dev.desktop.supervisor;

import static dev.desktop.supervisor.Scenarios.bytes;
import static dev.desktop.supervisor.Scenarios.check;
import static dev.desktop.supervisor.Scenarios.click;
import static dev.desktop.supervisor.Scenarios.condition;
import static dev.desktop.supervisor.Scenarios.param;
import static dev.desktop.supervisor.Scenarios.scenario;
import static dev.desktop.supervisor.Scenarios.setValue;
import static dev.desktop.supervisor.Scenarios.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.desktop.contract.ContractExamplesTest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class ScenarioValidatorTest {
    private static List<Path> examples(String group) {
        try (Stream<Path> files = Files.list(ContractExamplesTest.contractRoot().resolve("examples").resolve(group)
                .resolve("scenario"))) {
            return files.filter(file -> file.toString().endsWith(".json")).sorted().collect(Collectors.toList());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String codeOf(byte[] scenario, Map<String, String> params) {
        return assertThrows(ScenarioValidator.Invalid.class, () -> ScenarioValidator.plan(scenario, params)).code;
    }

    @TestFactory
    Stream<DynamicTest> validExamplesPlan() {
        return examples("valid").stream().map(file -> DynamicTest.dynamicTest(file.getFileName().toString(), () -> {
            byte[] bytes = Files.readAllBytes(file);
            Map<String, String> params = new HashMap<>();
            JsonNode declared = Json.MAPPER.readTree(bytes).path("params");
            declared.fields().forEachRemaining(entry -> params.put(entry.getKey(),
                    entry.getValue().has("enum") ? entry.getValue().get("enum").get(0).asText() : "x"));
            assertFalse(ScenarioValidator.plan(bytes, params).steps.isEmpty());
        }));
    }

    @TestFactory
    Stream<DynamicTest> schemaInvalidExamplesAreRejected() {
        return examples("invalid").stream().map(file -> DynamicTest.dynamicTest(file.getFileName().toString(),
                () -> assertEquals("SCENARIO_INVALID", codeOf(Files.readAllBytes(file), Map.of()))));
    }

    @TestFactory
    Stream<DynamicTest> semanticExamplesAreRejected() {
        return examples("invalid-semantic").stream().map(file -> DynamicTest.dynamicTest(
                file.getFileName().toString(), () -> {
                    byte[] bytes = Files.readAllBytes(file);
                    Map<String, String> params = new HashMap<>();
                    Json.MAPPER.readTree(bytes).path("params").fieldNames()
                            .forEachRemaining(name -> params.put(name, "x"));
                    assertEquals("SCENARIO_INVALID", codeOf(bytes, params));
                }));
    }

    @Test
    void notJsonIsRejected() {
        assertEquals("SCENARIO_INVALID", codeOf("not json".getBytes(StandardCharsets.UTF_8), Map.of()));
        assertEquals("SCENARIO_INVALID", codeOf(new byte[0], Map.of()));
        assertEquals("SCENARIO_INVALID", codeOf("{} {}".getBytes(StandardCharsets.UTF_8), Map.of()));
    }

    @Test
    void unknownSchemaVersionIsRejected() {
        ObjectNode scenario = scenario(check("a", condition("exists", target("P.exe", "W"))));
        scenario.put("schemaVersion", 2);
        assertEquals("SCENARIO_INVALID", codeOf(bytes(scenario), Map.of()));
    }

    private static ObjectNode withRecipe(String elementName) {
        return param(scenario(click("a", "invoke", target("P.exe", "W", elementName))), "recipe", 64);
    }

    @Test
    void unclosedPlaceholderIsRejected() {
        assertEquals("SCENARIO_INVALID", codeOf(bytes(withRecipe("{{recipe")), Map.of("recipe", "x")));
        assertEquals("SCENARIO_INVALID", codeOf(bytes(withRecipe("{{re cipe}}")), Map.of("recipe", "x")));
        assertEquals("SCENARIO_INVALID", codeOf(bytes(withRecipe("{{}}")), Map.of("recipe", "x")));
    }

    @Test
    void placeholderInScenarioNameIsRejected() {
        ObjectNode scenario = withRecipe("{{recipe}}");
        scenario.put("name", "Load {{recipe}}");
        assertEquals("SCENARIO_INVALID", codeOf(bytes(scenario), Map.of("recipe", "x")));
    }

    @Test
    void paramProblemsArePARAMS_INVALID() {
        byte[] scenario = bytes(withRecipe("{{recipe}}"));
        assertEquals("PARAMS_INVALID", codeOf(scenario, Map.of()));
        assertEquals("PARAMS_INVALID", codeOf(scenario, Map.of("recipe", "x", "extra", "y")));
        assertEquals("PARAMS_INVALID", codeOf(scenario, Map.of("recipe", "")));
        assertEquals("PARAMS_INVALID", codeOf(scenario, Map.of("recipe", "x".repeat(65))));
        assertEquals("PARAMS_INVALID", codeOf(scenario, Map.of("recipe", "a\tb")));
        assertEquals("PARAMS_INVALID", codeOf(scenario, Map.of("recipe", "a\u007fb")));
        byte[] limited = bytes(param(scenario(click("a", "invoke", target("P.exe", "W", "{{mode}}"))), "mode", 8,
                "AUTO", "MANUAL"));
        assertEquals("PARAMS_INVALID", codeOf(limited, Map.of("mode", "OTHER")));
    }

    @Test
    void maxLengthCountsCodePoints() throws Exception {
        byte[] scenario = bytes(param(scenario(click("a", "invoke", target("P.exe", "W", "{{v}}"))), "v", 2));
        assertNotNull(ScenarioValidator.plan(scenario, Map.of("v", "😀😀")));
        assertEquals("PARAMS_INVALID", codeOf(scenario, Map.of("v", "😀😀😀")));
    }

    @Test
    void placeholdersAreSubstituted() throws Exception {
        byte[] bytes = Files.readAllBytes(ContractExamplesTest.contractRoot()
                .resolve("examples/valid/scenario/recipe-load.json"));
        RunPlan plan = ScenarioValidator.plan(bytes, Map.of("recipe", "RCP-A12"));
        RunPlan.Step pick = plan.steps.stream().filter(step -> step.id.equals("pick")).findFirst().get();
        assertEquals("RCP-A12", pick.target.element.get("name"));
        assertEquals("recipe-load", plan.scenarioId);
        assertEquals(3, plan.version);
    }

    @Test
    void substitutionCoversTitleScopeElementAndValue() {
        ObjectNode target = target("P.exe", "Win {{v}}", "El {{v}}");
        target.putObject("scope").put("className", "Sc{{v}}{{v}}");
        RunPlan plan = Scenarios.plan(param(scenario(setValue("a", "<{{v}}>", target)), "v", 8), Map.of("v", "X"));
        RunPlan.Step step = plan.steps.get(0);
        assertEquals("Win X", step.target.windowTitle);
        assertEquals("El X", step.target.element.get("name"));
        assertEquals("ScXX", step.target.scope.get("className"));
        assertEquals("<X>", step.value);
    }

    @Test
    void substitutedValueIsNotExpandedAgain() {
        RunPlan plan = Scenarios.plan(withRecipe("{{recipe}}"), Map.of("recipe", "{{recipe}}"));
        assertEquals("{{recipe}}", plan.steps.get(0).target.element.get("name"));
    }

    @Test
    void invalidMessageDoesNotContainParamValues() {
        byte[] scenario = bytes(param(scenario(click("a", "invoke", target("P.exe", "W", "{{mode}}"))), "mode", 32,
                "AUTO"));
        ScenarioValidator.Invalid invalid = assertThrows(ScenarioValidator.Invalid.class,
                () -> ScenarioValidator.plan(scenario, Map.of("mode", "SECRET-VALUE")));
        assertFalse(invalid.getMessage().contains("SECRET-VALUE"));
    }

    @Test
    void planCollectsActionProcessesAndActions() {
        RunPlan plan = Scenarios.plan(click("a", "invoke", target("EqMain.exe", "Main", "Go")),
                click("b", "pointer", target("Recipe.exe", "Editor", "Save")),
                check("c", condition("exists", target("Viewer.exe", "View"))));
        assertEquals(Set.of("eqmain.exe", "recipe.exe"), plan.actionProcesses);
        assertEquals(Set.of("invoke", "pointer", "activate"), plan.requiredActions);
        RunPlan other = Scenarios.plan(setValue("a", "v", target("A.exe", "W", "E")),
                click("b", "defaultAction", target("A.exe", "W", "E")));
        assertEquals(Set.of("setValue", "defaultAction"), other.requiredActions);
    }

    @Test
    void planCarriesPrePostAndDefaults() {
        ObjectNode step = click("a", "invoke", target("P.exe", "W", "E")).put("critical", true);
        Scenarios.pre(step, condition("enabled", target("P.exe", "W", "E")));
        Scenarios.post(step, 5000, condition("absent", target("P.exe", "W")));
        ObjectNode backend = target("P.exe", "W", "E").put("backend", "MSAA");
        RunPlan plan = Scenarios.plan(step, click("b", "invoke", backend),
                Scenarios.waitFor("c", 700, condition("exists", target("P.exe", "W"))));
        RunPlan.Step first = plan.steps.get(0);
        assertEquals(true, first.critical);
        assertEquals("enabled", first.pre.get(0).state);
        assertEquals(5000, first.postTimeoutMs);
        assertEquals("absent", first.post.get(0).state);
        assertEquals(null, first.post.get(0).target.element);
        assertEquals(null, first.target.backend);
        assertEquals("MSAA", plan.steps.get(1).target.backend);
        assertEquals(List.of(), plan.steps.get(1).pre);
        assertEquals(List.of(), plan.steps.get(1).post);
        assertEquals(700, plan.steps.get(2).timeoutMs);
        assertEquals("waitFor", plan.steps.get(2).kind);
    }

    @Test
    void scenarioSchemaIsReadFromClasspath() {
        assertNotNull(ContractSchemas.class.getResource("/contract/schemas/scenario.schema.json"));
    }
}
