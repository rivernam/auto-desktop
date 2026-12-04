package dev.desktop.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Validates every file under contract/examples against the schemas in contract/schemas. */
public class ContractExamplesTest {
    static final List<String> TARGETS = List.of("scenario", "instruction", "register.request",
            "register.response", "poll.request", "poll.response", "events.request",
            "events.response", "scenario-list", "error");
    private static final String ID_PREFIX = "https://auto-desktop.invalid/contract/";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static JsonSchemaFactory factory;

    public static Path contractRoot() {
        return Path.of("contract").toAbsolutePath();
    }

    public static synchronized JsonSchema schemaFor(String target) {
        if (!TARGETS.contains(target)) throw new IllegalArgumentException("Unknown contract target: " + target);
        if (factory == null) {
            String directory = contractRoot().resolve("schemas").toUri().toString();
            factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012,
                    builder -> builder.schemaMappers(mappers -> mappers.mapPrefix(ID_PREFIX, directory)));
        }
        int dot = target.indexOf('.');
        String location = dot < 0 ? ID_PREFIX + target + ".schema.json"
                : ID_PREFIX + target.substring(0, dot) + ".schema.json#/$defs/" + target.substring(dot + 1);
        return factory.getSchema(SchemaLocation.of(location));
    }

    @TestFactory
    Stream<DynamicTest> validExamplesPass() {
        return examples("valid").map(file -> DynamicTest.dynamicTest(name(file), () -> {
            Set<ValidationMessage> errors = validate(file);
            assertTrue(errors.isEmpty(), () -> "Expected no errors but got " + describe(errors));
        }));
    }

    @TestFactory
    Stream<DynamicTest> invalidExamplesFailForTheListedReason() {
        Map<String, List<String>> rows = readme(contractRoot().resolve("examples/invalid/README.md"));
        return examples("invalid").map(file -> DynamicTest.dynamicTest(name(file), () -> {
            String key = file.getParent().getFileName() + "/" + file.getFileName();
            List<String> row = rows.get(key);
            if (row == null) fail("README에 없는 무효 예시: " + key);
            Set<ValidationMessage> errors = validate(file);
            assertTrue(!errors.isEmpty(), "The schema accepted an invalid example.");
            boolean listed = errors.stream().anyMatch(error -> row.get(1).equals(error.getInstanceLocation().toString())
                    && row.get(2).equals(error.getType()));
            assertTrue(listed, () -> "Expected (" + row.get(1) + ", " + row.get(2) + ") but got " + describe(errors));
        }));
    }

    @TestFactory
    Stream<DynamicTest> semanticExamplesPassTheSchema() {
        return examples("invalid-semantic").map(file -> DynamicTest.dynamicTest(name(file), () -> {
            Set<ValidationMessage> errors = validate(file);
            assertTrue(errors.isEmpty(), () -> "Expected no schema errors but got " + describe(errors));
        }));
    }

    @Test
    void exampleDirectoriesUseKnownTargets() {
        for (String group : List.of("valid", "invalid"))
            for (Path directory : directories(group))
                assertTrue(TARGETS.contains(directory.getFileName().toString()),
                        () -> "Unknown example directory: " + name(directory));
        for (Path directory : directories("invalid-semantic"))
            assertEquals("scenario", directory.getFileName().toString(),
                    () -> "Unknown example directory: " + name(directory));
    }

    @Test
    void everyReadmeRowNamesAnExistingFile() {
        for (String group : List.of("invalid", "invalid-semantic")) {
            Path base = contractRoot().resolve("examples").resolve(group);
            for (String file : readme(base.resolve("README.md")).keySet())
                assertTrue(Files.isRegularFile(base.resolve(file)), () -> group + "/README.md names a missing file: " + file);
        }
    }

    @Test
    void everySemanticExampleHasAReadmeRow() {
        Path base = contractRoot().resolve("examples/invalid-semantic");
        Set<String> rows = readme(base.resolve("README.md")).keySet();
        examples("invalid-semantic").forEach(file -> {
            String key = file.getParent().getFileName() + "/" + file.getFileName();
            assertTrue(rows.contains(key), () -> "README에 없는 의미 검사 예시: " + key);
        });
    }

    @Test
    void everyTargetHasAValidExample() {
        for (String target : TARGETS) {
            Path directory = contractRoot().resolve("examples/valid").resolve(target);
            assertTrue(Files.isDirectory(directory) && !jsonFiles(directory).isEmpty(),
                    () -> "No valid example for " + target);
        }
    }

    @Test
    void runScenarioExampleCarriesTheScenarioFileHash() throws Exception {
        Path valid = contractRoot().resolve("examples/valid");
        byte[] scenario = Files.readAllBytes(valid.resolve("scenario/recipe-load.json"));
        StringBuilder hex = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(scenario)) hex.append(String.format("%02x", value));
        JsonNode instruction = JSON.readTree(valid.resolve("instruction/run-scenario.json").toFile());
        assertEquals(hex.toString(), instruction.path("sha256").asText());
    }

    private static Set<ValidationMessage> validate(Path file) throws IOException {
        JsonNode node = JSON.readTree(Files.readAllBytes(file));
        return schemaFor(file.getParent().getFileName().toString()).validate(node);
    }

    private static String describe(Set<ValidationMessage> errors) {
        return errors.stream().map(error -> "(" + error.getInstanceLocation() + ", " + error.getType() + ")")
                .collect(Collectors.joining(" "));
    }

    private static String name(Path path) {
        return contractRoot().relativize(path).toString().replace('\\', '/');
    }

    private static Stream<Path> examples(String group) {
        List<Path> files = new ArrayList<>();
        for (Path directory : directories(group)) files.addAll(jsonFiles(directory));
        return files.stream();
    }

    private static List<Path> directories(String group) {
        try (Stream<Path> entries = Files.list(contractRoot().resolve("examples").resolve(group))) {
            return entries.filter(Files::isDirectory).sorted().collect(Collectors.toList());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static List<Path> jsonFiles(Path directory) {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.filter(file -> file.getFileName().toString().endsWith(".json")).sorted()
                    .collect(Collectors.toList());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** Reads the rows of the pipe table in a README, keyed by the file column. */
    private static Map<String, List<String>> readme(Path file) {
        Map<String, List<String>> rows = new LinkedHashMap<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!line.startsWith("|") || line.startsWith("|---")) continue;
                List<String> cells = new ArrayList<>();
                for (String cell : line.substring(1).split("\\|")) cells.add(cell.trim().replace("`", ""));
                if (cells.isEmpty() || "파일".equals(cells.get(0))) continue;
                rows.put(cells.get(0), cells);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        return rows;
    }
}
