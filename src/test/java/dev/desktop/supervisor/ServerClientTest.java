package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.desktop.contract.ContractExamplesTest;
import dev.desktop.mockserver.MockServer;
import dev.desktop.mockserver.TestCertificate;
import java.nio.file.Files;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ServerClientTest {
    static final MachineInfo MACHINE = new MachineInfo("guid-1", List.of("00-1B-44-11-3A-B7"),
            List.of("10.20.30.41"), "WIN-EQ", "Windows 10 Pro 22H2 x64");
    private static final String KEY = "enroll-0123456789abcdef";

    private MockServer server;
    private ServerClient client;

    @BeforeEach
    void start() throws Exception {
        server = MockServer.start(TestCertificate.shared());
        client = new ServerClient(server.url(), TrustedCertificates.fromPem(TestCertificate.shared().pem()));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    static ObjectNode pollBody(long cursor) {
        ObjectNode body = Json.MAPPER.createObjectNode();
        body.set("machine", MACHINE.pollNode());
        body.put("agentVersion", ServerClient.AGENT_VERSION).put("state", "IDLE").put("worker", "STOPPED")
                .putNull("currentRunId");
        body.putArray("queuedRunIds");
        return body.put("instructionCursor", cursor);
    }

    private static JsonNode event(long seq) {
        return Json.MAPPER.createObjectNode().put("eventSeq", seq).put("time", "2026-12-05T00:00:00Z")
                .put("type", "workerRestarted").put("cause", "CRASH");
    }

    @Test
    void registerReturnsIdentity() throws Exception {
        Identity identity = client.register(KEY, MACHINE, "CVD-03");
        assertEquals("agent-1", identity.agentId);
        assertEquals("guid-1", identity.machineGuid);
        assertTrue(identity.token.length() >= 32);
        assertTrue(server.contractViolations().isEmpty(), server.contractViolations().toString());
    }

    @Test
    void wrongEnrollmentKeyIsReported() {
        ServerException error = assertThrows(ServerException.class,
                () -> client.register("another-0123456789abcdef", MACHINE, null));
        assertEquals(403, error.status);
        assertEquals("ENROLLMENT_REJECTED", error.code);
    }

    @Test
    void pollSendsBearerTokenAndReturnsInstructions() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        server.assign("agent-1", "CVD-03", "ModelX", "MAIN");
        server.cancelRun("agent-1", "run-x");
        JsonNode response = client.poll(identity, pollBody(0), 0);
        assertEquals("CVD-03", response.get("assignment").get("equipmentId").asText());
        assertEquals("cancelRun", response.get("instructions").get(0).get("type").asText());
        assertEquals(0, server.lastPoll("agent-1").get("waitSeconds").asInt());
        assertTrue(server.contractViolations().isEmpty(), server.contractViolations().toString());
    }

    @Test
    void eventsReturnsAck() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        JsonNode response = client.events(identity, List.of(event(1), event(2)));
        assertEquals(2, response.get("ackedEventSeq").asLong());
        assertEquals(2, server.events("agent-1").size());
        assertEquals(2, client.events(identity, List.of()).get("ackedEventSeq").asLong());
        assertTrue(server.contractViolations().isEmpty(), server.contractViolations().toString());
    }

    @Test
    void scenarioListAndFetchRoundTrip() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        server.assign("agent-1", "CVD-03", "ModelX", "MAIN");
        byte[] bytes = Files.readAllBytes(ContractExamplesTest.contractRoot().resolve("examples/valid/scenario/recipe-load.json"));
        String sha = server.addScenario(bytes);
        JsonNode list = client.scenarioList(identity);
        assertEquals(1, list.get("scenarios").size());
        assertEquals(sha, list.get("scenarios").get(0).get("sha256").asText());
        Optional<byte[]> fetched = client.scenario(identity, "recipe-load", 3);
        assertEquals(sha, ScenarioStore.sha256Hex(fetched.orElseThrow()));
    }

    @Test
    void missingScenarioIsEmpty() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        assertFalse(client.scenario(identity, "nothing", 1).isPresent());
    }

    @Test
    void oversizeScenarioIsRejectedWithoutReadingAll() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        server.addRawScenario("big", 1, new byte[300 * 1024]);
        ServerException error = assertThrows(ServerException.class, () -> client.scenario(identity, "big", 1));
        assertEquals("TOO_LARGE", error.code);
        server.addRawScenario("edge", 1, new byte[ScenarioStore.MAX_BYTES]);
        assertEquals(ScenarioStore.MAX_BYTES, client.scenario(identity, "edge", 1).orElseThrow().length);
    }

    @Test
    void revokedTokenIsReported() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        server.revoke("agent-1");
        ServerException error = assertThrows(ServerException.class, () -> client.poll(identity, pollBody(0), 0));
        assertEquals(401, error.status);
        assertTrue(error.tokenRevoked());
        assertFalse(error.machineMismatch());
    }

    @Test
    void machineMismatchIsReported() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        server.mismatch("agent-1", true);
        ServerException error = assertThrows(ServerException.class, () -> client.poll(identity, pollBody(0), 0));
        assertEquals(409, error.status);
        assertTrue(error.machineMismatch());
    }

    @Test
    void malformedResponseIsAFailedRequest() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        server.malformedResponses(true);
        ServerException error = assertThrows(ServerException.class, () -> client.poll(identity, pollBody(0), 0));
        assertEquals(200, error.status);
        assertThrows(ServerException.class, () -> client.events(identity, List.of(event(1))));
        assertThrows(ServerException.class, () -> client.scenarioList(identity));
        assertThrows(ServerException.class, () -> client.register(KEY, MACHINE, null));
    }

    @Test
    void droppedConnectionIsStatusZero() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        server.dropConnections(true);
        ServerException error = assertThrows(ServerException.class, () -> client.poll(identity, pollBody(0), 0));
        assertEquals(0, error.status);
    }

    @Test
    void untrustedCertificateFails() throws Exception {
        ServerClient distrusting = new ServerClient(server.url(), TrustedCertificates.fromPem(null));
        ServerException error = assertThrows(ServerException.class, () -> distrusting.register(KEY, MACHINE, null));
        assertEquals(0, error.status);
        assertTrue(server.agentIds().isEmpty());
    }

    @Test
    void exceptionTextHasNoToken() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        server.revoke("agent-1");
        ServerException error = assertThrows(ServerException.class, () -> client.poll(identity, pollBody(0), 0));
        assertFalse(error.toString().contains(identity.token));
        ServerException rejected = assertThrows(ServerException.class,
                () -> client.register("another-0123456789abcdef", MACHINE, null));
        assertFalse(rejected.toString().contains("another-0123456789abcdef"));
    }

    @Test
    void anInstructionThatBreaksItsFormatDoesNotVoidTheResponse() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        server.enqueueRaw("agent-1", Json.MAPPER.createObjectNode().put("type", "stopRun")
                .put("issuedAt", "2026-12-05T00:00:00Z"));
        server.cancelRun("agent-1", "run-x");
        // Instructions are judged one by one by the core, never by discarding the whole response.
        assertEquals(2, client.poll(identity, pollBody(0), 0).get("instructions").size());
        assertEquals(2, client.events(identity, List.of()).get("instructions").size());
    }

    @Test
    void responseWithoutARequiredFieldIsAFailedRequest() throws Exception {
        Identity identity = client.register(KEY, MACHINE, null);
        assertTrue(ServerClient.envelopeValid("poll.response", Json.MAPPER.readTree(
                "{\"assignment\":null,\"instructions\":[{\"seq\":1,\"type\":\"stopRun\"}],\"serverTime\":\"2026-12-05T00:00:00Z\"}")));
        assertFalse(ServerClient.envelopeValid("poll.response", Json.MAPPER.readTree(
                "{\"instructions\":[],\"serverTime\":\"2026-12-05T00:00:00Z\"}")));
        assertFalse(ServerClient.envelopeValid("poll.response", Json.MAPPER.readTree(
                "{\"assignment\":null,\"instructions\":{},\"serverTime\":\"2026-12-05T00:00:00Z\"}")));
        assertFalse(ServerClient.envelopeValid("events.response", Json.MAPPER.readTree("{\"instructions\":[]}")));
        assertFalse(ServerClient.envelopeValid("poll.response", Json.MAPPER.readTree("")));
        assertTrue(identity.agentId.length() > 0);
    }

    @Test
    void stalledResponseBodyTimesOut() throws Exception {
        ServerClient quick = new ServerClient(server.url(), TrustedCertificates.fromPem(TestCertificate.shared().pem()),
                java.time.Duration.ofSeconds(1));
        Identity identity = quick.register(KEY, MACHINE, null);
        server.addRawScenario("x", 1, new byte[100]);
        server.stallBodies(true);
        long started = System.nanoTime();
        assertEquals(0, assertThrows(ServerException.class, () -> quick.events(identity, List.of())).status);
        assertEquals(0, assertThrows(ServerException.class, () -> quick.scenario(identity, "x", 1)).status);
        assertEquals(0, assertThrows(ServerException.class, () -> quick.poll(identity, pollBody(0), 0)).status);
        assertTrue((System.nanoTime() - started) / 1_000_000 < 40_000);
    }
}
