package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IdentityStoreTest {
    @TempDir
    Path dir;

    @Test
    void roundTrip() throws Exception {
        IdentityStore store = new IdentityStore(dir);
        store.write(new Identity("agent-1", "tok_0123456789abcdef0123456789abcdef", "guid-1"));
        Identity read = new IdentityStore(dir).read().orElseThrow();
        assertEquals("agent-1", read.agentId);
        assertEquals("tok_0123456789abcdef0123456789abcdef", read.token);
        assertEquals("guid-1", read.machineGuid);
        assertFalse(read.toString().contains("tok_"));
    }

    @Test
    void missingFileIsEmpty() {
        assertFalse(new IdentityStore(dir).read().isPresent());
    }

    @Test
    void unreadableFileIsEmpty() throws Exception {
        Files.write(dir.resolve("identity.json"), "{\"agentId\":".getBytes(StandardCharsets.UTF_8));
        assertFalse(new IdentityStore(dir).read().isPresent());
        Files.write(dir.resolve("identity.json"), "{\"agentId\":\"a\"}".getBytes(StandardCharsets.UTF_8));
        assertFalse(new IdentityStore(dir).read().isPresent());
    }

    @Test
    void writeReplacesAtomically() throws Exception {
        IdentityStore store = new IdentityStore(dir);
        store.write(new Identity("agent-1", "t1", "g"));
        store.write(new Identity("agent-2", "t2", "g"));
        assertEquals("agent-2", store.read().orElseThrow().agentId);
        assertFalse(Files.exists(dir.resolve("identity.json.tmp")));
    }

    @Test
    void fileIsOwnerOnlyOnPosix() throws Exception {
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        new IdentityStore(dir).write(new Identity("agent-1", "t1", "g"));
        assertEquals("rw-------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("identity.json"))));
    }

    @Test
    void deleteIsIdempotent() throws Exception {
        IdentityStore store = new IdentityStore(dir);
        store.write(new Identity("agent-1", "t1", "g"));
        store.delete();
        store.delete();
        assertTrue(store.read().isEmpty());
    }
}
