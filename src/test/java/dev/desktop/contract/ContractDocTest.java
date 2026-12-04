package dev.desktop.contract;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Keeps the contract document in step with the example files it quotes. */
class ContractDocTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path DOCUMENT = Path.of("docs", "SERVER-AGENT-CONTRACT.md");

    @Test
    void everyJsonBlockEqualsAValidExample() throws IOException {
        List<JsonNode> examples = new ArrayList<>();
        try (Stream<Path> files = Files.walk(ContractExamplesTest.contractRoot().resolve("examples/valid"))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".json")).collect(Collectors.toList()))
                examples.add(JSON.readTree(Files.readAllBytes(file)));
        }
        List<String> lines = Files.readAllLines(DOCUMENT, StandardCharsets.UTF_8);
        int blocks = 0;
        for (int index = 0; index < lines.size(); index++) {
            if (!lines.get(index).equals("```json")) continue;
            int first = index + 1;
            StringBuilder block = new StringBuilder();
            for (index++; !lines.get(index).equals("```"); index++) block.append(lines.get(index)).append('\n');
            JsonNode node = JSON.readTree(block.toString());
            assertTrue(examples.contains(node), "The JSON block at line " + first + " matches no valid example file.");
            blocks++;
        }
        assertTrue(blocks > 0, "The contract document quotes no example.");
    }

    @Test
    void everyReferencedExamplePathExists() throws IOException {
        String text = Files.readString(DOCUMENT, StandardCharsets.UTF_8);
        Matcher paths = Pattern.compile("`(contract/[^`\\s]+\\.(?:json|md))`").matcher(text);
        boolean found = false;
        while (paths.find()) {
            found = true;
            String path = paths.group(1);
            assertTrue(Files.isRegularFile(Path.of(path)), "The contract document names a missing file: " + path);
        }
        assertTrue(found, "The contract document names no contract file.");
    }

    @Test
    void readmeAndArchitectureLinkTheContract() throws IOException {
        for (Path file : List.of(Path.of("README.md"), Path.of("docs", "ARCHITECTURE.md")))
            assertFalse(!Files.readString(file, StandardCharsets.UTF_8).contains("SERVER-AGENT-CONTRACT.md"),
                    file + " does not link the contract document.");
    }
}
