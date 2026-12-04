package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.desktop.contract.ContractExamplesTest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScenarioStoreTest {
    @TempDir Path dir;

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private boolean save(ScenarioStore store, String id, int version, String text) throws Exception {
        return store.save(id, version, bytes(text), ScenarioStore.sha256Hex(bytes(text)));
    }

    @Test
    void savedBytesAreReadBackUnchanged() throws Exception {
        ScenarioStore store = new ScenarioStore(dir);
        byte[] original = bytes("{\n  \"name\": \"레시피\"\r\n}\n");
        assertTrue(store.save("recipe-load", 3, original, ScenarioStore.sha256Hex(original)));
        assertArrayEquals(original, store.read("recipe-load", 3).get());
        assertFalse(store.read("recipe-load", 4).isPresent());
    }

    @Test
    void hashMismatchIsNotSaved() throws Exception {
        ScenarioStore store = new ScenarioStore(dir);
        assertFalse(store.save("a", 1, bytes("x"), "0".repeat(64)));
        assertFalse(store.read("a", 1).isPresent());
    }

    @Test
    void oversizeIsNotSaved() throws Exception {
        ScenarioStore store = new ScenarioStore(dir);
        byte[] big = new byte[ScenarioStore.MAX_BYTES + 1];
        assertFalse(store.save("a", 1, big, ScenarioStore.sha256Hex(big)));
        byte[] limit = new byte[ScenarioStore.MAX_BYTES];
        assertTrue(store.save("a", 2, limit, ScenarioStore.sha256Hex(limit)));
    }

    @Test
    void sha256MatchesTheContractExample() throws Exception {
        Path root = ContractExamplesTest.contractRoot().resolve("examples/valid");
        String expected = Json.MAPPER.readTree(root.resolve("instruction/run-scenario.json").toFile())
                .get("sha256").asText();
        assertEquals(expected, ScenarioStore.sha256Hex(Files.readAllBytes(root.resolve("scenario/recipe-load.json"))));
    }

    @Test
    void listAndRetainOnly() throws Exception {
        ScenarioStore store = new ScenarioStore(dir);
        save(store, "a", 1, "one");
        save(store, "a", 2, "two");
        save(store, "b", 1, "three");
        assertEquals(Map.of("a@1", ScenarioStore.sha256Hex(bytes("one")), "a@2", ScenarioStore.sha256Hex(bytes("two")),
                "b@1", ScenarioStore.sha256Hex(bytes("three"))), store.list());
        store.retainOnly(Set.of("a@2"));
        assertEquals(Set.of("a@2"), store.list().keySet());
        assertFalse(Files.exists(dir.resolve("b")));
    }

    @Test
    void pathTraversalIdIsRejected() {
        ScenarioStore store = new ScenarioStore(dir);
        for (String id : new String[] {"../x", "a/b", "", "A", "a.b"}) {
            assertThrows(IllegalArgumentException.class, () -> store.read(id, 1), id);
            assertThrows(IllegalArgumentException.class, () -> store.save(id, 1, bytes("x"), "0".repeat(64)), id);
        }
        assertThrows(IllegalArgumentException.class, () -> store.read("a", 0));
    }

    @Test
    void leftoverTempFileIsIgnored() throws Exception {
        ScenarioStore store = new ScenarioStore(dir);
        Files.createDirectories(dir.resolve("a"));
        Files.write(dir.resolve("a/1.json.tmp"), bytes("partial"));
        assertFalse(store.read("a", 1).isPresent());
        assertTrue(store.list().isEmpty());
    }

    @Test
    void emptyStoreDirectoryDoesNotExistYet() throws Exception {
        ScenarioStore store = new ScenarioStore(dir.resolve("missing"));
        assertTrue(store.list().isEmpty());
        assertFalse(store.read("a", 1).isPresent());
        store.retainOnly(Set.of());
    }
}
