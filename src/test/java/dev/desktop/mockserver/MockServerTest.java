package dev.desktop.mockserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.concurrent.CompletableFuture;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MockServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private MockServer server;
    private HttpClient http;

    @BeforeEach
    void start() throws Exception {
        TestCertificate certificate = TestCertificate.shared();
        server = MockServer.start(certificate);
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        try (var in = Files.newInputStream(certificate.pem())) {
            trust.setCertificateEntry("mock", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(context).build();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private HttpResponse<String> post(String path, String token, JsonNode body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(server.url() + "/api/v1" + path))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static ObjectNode machine() {
        ObjectNode machine = JSON.createObjectNode().put("machineGuid", "guid-1");
        machine.putArray("macAddresses").add("00-1B-44-11-3A-B7");
        machine.putArray("ipAddresses").add("10.20.30.41");
        return machine.put("hostname", "WIN-EQ");
    }

    private JsonNode register() throws Exception {
        ObjectNode body = JSON.createObjectNode().put("enrollmentKey", "enroll-0123456789abcdef");
        body.set("machine", machine().put("os", "Windows 10"));
        body.put("agentVersion", "0.1.0");
        HttpResponse<String> response = post("/agents/register", null, body);
        assertEquals(200, response.statusCode());
        return JSON.readTree(response.body());
    }

    private static ObjectNode pollBody(long cursor, int waitSeconds) {
        ObjectNode body = JSON.createObjectNode();
        body.set("machine", machine());
        body.put("agentVersion", "0.1.0").put("state", "IDLE").put("worker", "STOPPED").putNull("currentRunId");
        body.putArray("queuedRunIds");
        return body.put("instructionCursor", cursor).put("waitSeconds", waitSeconds);
    }

    private static ObjectNode event(long seq) {
        return JSON.createObjectNode().put("eventSeq", seq).put("time", "2026-12-05T00:00:00Z")
                .put("type", "workerRestarted").put("cause", "CRASH");
    }

    private static ObjectNode eventsBody(long... seqs) {
        ObjectNode body = JSON.createObjectNode();
        for (long seq : seqs) body.withArray("events").add(event(seq));
        return body;
    }

    @Test
    void registerIssuesIdAndToken() throws Exception {
        JsonNode first = register();
        JsonNode second = register();
        assertEquals("agent-1", first.get("agentId").asText());
        assertEquals("agent-2", second.get("agentId").asText());
        assertTrue(first.get("token").asText().length() >= 32);
        assertEquals("agent-2", server.lastAgentId());
        assertTrue(server.contractViolations().isEmpty(), server.contractViolations().toString());
    }

    @Test
    void wrongEnrollmentKeyIs403() throws Exception {
        ObjectNode body = JSON.createObjectNode().put("enrollmentKey", "another-0123456789abcdef");
        body.set("machine", machine().put("os", "Windows 10"));
        body.put("agentVersion", "0.1.0");
        HttpResponse<String> response = post("/agents/register", null, body);
        assertEquals(403, response.statusCode());
        assertEquals("ENROLLMENT_REJECTED", JSON.readTree(response.body()).get("error").get("code").asText());
    }

    @Test
    void pollHoldsUntilInstructionArrives() throws Exception {
        JsonNode id = register();
        String agent = id.get("agentId").asText();
        long started = System.nanoTime();
        CompletableFuture.runAsync(() -> {
            server.awaitPoll(agent, poll -> true, 2000);
            sleep(200);
            server.cancelRun(agent, "run-x");
        });
        HttpResponse<String> response = post("/agents/" + agent + "/poll", id.get("token").asText(), pollBody(0, 5));
        long elapsed = (System.nanoTime() - started) / 1_000_000;
        assertEquals(200, response.statusCode());
        JsonNode body = JSON.readTree(response.body());
        assertEquals(1, body.get("instructions").size());
        assertEquals(1, body.get("instructions").get(0).get("seq").asLong());
        assertTrue(body.get("assignment").isNull());
        assertTrue(elapsed >= 150 && elapsed < 3000, "elapsed " + elapsed);
    }

    @Test
    void emptyPollReturnsAfterWaitSeconds() throws Exception {
        JsonNode id = register();
        long started = System.nanoTime();
        HttpResponse<String> response = post("/agents/agent-1/poll", id.get("token").asText(), pollBody(0, 1));
        long elapsed = (System.nanoTime() - started) / 1_000_000;
        assertEquals(0, JSON.readTree(response.body()).get("instructions").size());
        assertTrue(elapsed >= 900 && elapsed < 3000, "elapsed " + elapsed);
    }

    @Test
    void newPollEndsThePreviousOne() throws Exception {
        JsonNode id = register();
        String token = id.get("token").asText();
        CompletableFuture<HttpResponse<String>> first = CompletableFuture.supplyAsync(() -> {
            try {
                return post("/agents/agent-1/poll", token, pollBody(0, 30));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(server.awaitPoll("agent-1", poll -> true, 2000));
        CompletableFuture<HttpResponse<String>> second = CompletableFuture.supplyAsync(() -> {
            try {
                return post("/agents/agent-1/poll", token, pollBody(0, 1));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertEquals(200, first.get(900, java.util.concurrent.TimeUnit.MILLISECONDS).statusCode());
        assertEquals(200, second.get(3, java.util.concurrent.TimeUnit.SECONDS).statusCode());
    }

    @Test
    void pollResendsUntilCursorMoves() throws Exception {
        JsonNode id = register();
        String token = id.get("token").asText();
        server.assign("agent-1", "CVD-03", "ModelX", "MAIN");
        server.cancelRun("agent-1", "a");
        server.cancelRun("agent-1", "b");
        assertEquals(2, JSON.readTree(post("/agents/agent-1/poll", token, pollBody(0, 0)).body()).get("instructions").size());
        assertEquals(2, JSON.readTree(post("/agents/agent-1/poll", token, pollBody(0, 0)).body()).get("instructions").size());
        JsonNode third = JSON.readTree(post("/agents/agent-1/poll", token, pollBody(1, 0)).body());
        assertEquals(1, third.get("instructions").size());
        assertEquals("ModelX", third.get("assignment").get("equipmentModel").asText());
        assertEquals(0, JSON.readTree(post("/agents/agent-1/poll", token, pollBody(2, 0)).body()).get("instructions").size());
        assertTrue(server.deliveryMillis("agent-1", 2) >= 0);
    }

    @Test
    void eventsAreDeduplicatedAndAcked() throws Exception {
        JsonNode id = register();
        String token = id.get("token").asText();
        assertEquals(2, JSON.readTree(post("/agents/agent-1/events", token, eventsBody(1, 2)).body()).get("ackedEventSeq").asLong());
        assertEquals(3, JSON.readTree(post("/agents/agent-1/events", token, eventsBody(2, 3)).body()).get("ackedEventSeq").asLong());
        // A gap is not taken.
        assertEquals(3, JSON.readTree(post("/agents/agent-1/events", token, eventsBody(5)).body()).get("ackedEventSeq").asLong());
        assertEquals(3, server.events("agent-1").size());
        server.skipAcks(true);
        assertEquals(3, JSON.readTree(post("/agents/agent-1/events", token, eventsBody(4)).body()).get("ackedEventSeq").asLong());
        assertEquals(4, server.events("agent-1").size());
    }

    @Test
    void invalidRequestIsRecordedAsViolation() throws Exception {
        JsonNode id = register();
        HttpResponse<String> response = post("/agents/agent-1/poll", id.get("token").asText(),
                pollBody(0, 0).put("worker", "BROKEN"));
        assertEquals(400, response.statusCode());
        assertEquals(1, server.contractViolations().size());
    }

    @Test
    void wrongTokenIs401() throws Exception {
        register();
        assertEquals(401, post("/agents/agent-1/poll", "nope", pollBody(0, 0)).statusCode());
        assertEquals(404, post("/agents/agent-9/poll", "nope", pollBody(0, 0)).statusCode());
    }

    @Test
    void pauseAndResumeKeepState() throws Exception {
        JsonNode id = register();
        server.pause();
        server.resume();
        int status = 0;
        // The first request may go out on a kept-alive connection that the pause closed.
        for (int attempt = 0; attempt < 3 && status != 200; attempt++) {
            try {
                status = post("/agents/agent-1/poll", id.get("token").asText(), pollBody(0, 0)).statusCode();
            } catch (java.io.IOException e) {
                status = 0;
            }
        }
        assertEquals(200, status);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
