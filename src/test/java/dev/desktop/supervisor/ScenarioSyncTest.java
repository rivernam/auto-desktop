package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.desktop.contract.ContractExamplesTest;
import dev.desktop.mockserver.MockServer;
import dev.desktop.mockserver.TestCertificate;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScenarioSyncTest {
    @TempDir
    Path dir;
    private MockServer server;
    private AgentCore core;
    private ScenarioStore store;
    private ScenarioSync sync;
    private Identity identity;
    private String recipeSha;
    private String alarmSha;

    private static byte[] example(String name) throws IOException {
        return Files.readAllBytes(ContractExamplesTest.contractRoot().resolve("examples/valid/scenario/" + name));
    }

    @BeforeEach
    void start() throws Exception {
        server = MockServer.start(TestCertificate.shared());
        ServerClient client = new ServerClient(server.url(), TrustedCertificates.fromPem(TestCertificate.shared().pem()));
        identity = client.register("enroll-0123456789abcdef", ServerClientTest.MACHINE, null);
        core = AgentCore.open(dir.resolve("state"), Clock.systemUTC());
        store = new ScenarioStore(dir.resolve("state").resolve("scenarios"));
        sync = new ScenarioSync(client, () -> identity, store, core);
        recipeSha = server.addRawScenario("recipe-load", 3, example("recipe-load.json"));
        alarmSha = server.addRawScenario("alarm-ack", 1, example("alarm-ack.json"));
    }

    @AfterEach
    void stop() throws Exception {
        core.close();
        server.close();
    }

    @Test
    void downloadsMissingAndReportsThem() throws Exception {
        assertTrue(sync.sync());
        assertEquals(Set.of("recipe-load@3", "alarm-ack@1"), store.list().keySet());
        assertEquals(recipeSha, store.list().get("recipe-load@3"));
        assertEquals(2, CoreFixture.events(core).stream().filter(e -> e.startsWith("scenarioSynced")).count());
    }

    @Test
    void skipsWhatIsAlreadyStored() throws Exception {
        assertTrue(sync.sync());
        assertTrue(sync.sync());
        assertEquals(2, CoreFixture.events(core).size());
    }

    @Test
    void removesWhatTheServerNoLongerLists() throws Exception {
        assertTrue(sync.sync());
        server.removeScenario("alarm-ack", 1);
        assertTrue(sync.sync());
        assertEquals(Set.of("recipe-load@3"), store.list().keySet());
    }

    @Test
    void hashMismatchIsNotStored() throws Exception {
        server.corruptDownloads(true);
        assertFalse(sync.sync());
        assertTrue(store.list().isEmpty());
        assertTrue(CoreFixture.events(core).isEmpty());
    }

    @Test
    void serverDownReturnsFalseAndKeepsTheStore() throws Exception {
        assertTrue(sync.sync());
        server.dropConnections(true);
        assertFalse(sync.sync());
        assertEquals(2, store.list().size());
    }

    @Test
    void fetchReturnsBytesOrEmpty() throws Exception {
        assertEquals(alarmSha, ScenarioStore.sha256Hex(sync.fetch("alarm-ack", 1).orElseThrow()));
        assertFalse(sync.fetch("alarm-ack", 9).isPresent());
        server.dropConnections(true);
        assertThrows(IOException.class, () -> sync.fetch("alarm-ack", 1));
    }

    @Test
    void withoutIdentityNothingIsFetched() {
        identity = null;
        assertFalse(sync.sync());
        assertThrows(IOException.class, () -> sync.fetch("alarm-ack", 1));
    }
}
