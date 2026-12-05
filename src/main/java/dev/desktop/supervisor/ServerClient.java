package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import javax.net.ssl.SSLContext;

/**
 * The five requests of the server-agent contract. Responses are checked against the contract
 * schemas; one that does not match counts as a failed request.
 */
final class ServerClient {
    static final String AGENT_VERSION = "0.1.0";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final int ERROR_BODY_LIMIT = 16 * 1024;
    private static final int JSON_BODY_LIMIT = 4 * 1024 * 1024;

    private final String base;
    /** The long poll has a connection of its own so that reports never wait behind it. */
    private final HttpClient pollHttp;
    private final HttpClient http;

    ServerClient(URI serverUrl, SSLContext tls) {
        this.base = serverUrl.toString() + "/api/v1";
        this.pollHttp = client(tls);
        this.http = client(tls);
    }

    private static HttpClient client(SSLContext tls) {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(tls)
                .connectTimeout(REQUEST_TIMEOUT).build();
    }

    Identity register(String enrollmentKey, MachineInfo machine, String claimedEquipmentIdOrNull)
            throws ServerException, InterruptedException {
        ObjectNode body = Json.MAPPER.createObjectNode().put("enrollmentKey", enrollmentKey);
        body.set("machine", machine.registerNode());
        body.put("agentVersion", AGENT_VERSION);
        if (claimedEquipmentIdOrNull != null) body.put("claimedEquipmentId", claimedEquipmentIdOrNull);
        JsonNode response = json(http, post("/agents/register", null, body, REQUEST_TIMEOUT), "register.response");
        return new Identity(response.get("agentId").asText(), response.get("token").asText(), machine.machineGuid);
    }

    /** Returns when the server has instructions or after waitSeconds. */
    JsonNode poll(Identity identity, ObjectNode request, int waitSeconds) throws ServerException, InterruptedException {
        request.put("waitSeconds", waitSeconds);
        return json(pollHttp, post("/agents/" + identity.agentId + "/poll", identity, request,
                Duration.ofSeconds(waitSeconds + 10L)), "poll.response");
    }

    JsonNode events(Identity identity, List<JsonNode> events) throws ServerException, InterruptedException {
        ObjectNode body = Json.MAPPER.createObjectNode();
        ArrayNode list = body.putArray("events");
        events.forEach(list::add);
        return json(http, post("/agents/" + identity.agentId + "/events", identity, body, REQUEST_TIMEOUT),
                "events.response");
    }

    JsonNode scenarioList(Identity identity) throws ServerException, InterruptedException {
        return json(http, get("/agents/" + identity.agentId + "/scenarios", identity), "scenario-list");
    }

    /** The file's bytes as the server sent them. Empty when the server has no such version. */
    Optional<byte[]> scenario(Identity identity, String scenarioId, int version)
            throws ServerException, InterruptedException {
        HttpResponse<InputStream> response = send(http, get("/scenarios/" + scenarioId + "/versions/" + version, identity));
        try (InputStream in = response.body()) {
            if (response.statusCode() == 404) return Optional.empty();
            if (response.statusCode() != 200) throw failure(response.statusCode(), read(in, ERROR_BODY_LIMIT));
            // Reading stops one byte past the limit; the rest of an oversize file is never fetched.
            byte[] bytes = read(in, ScenarioStore.MAX_BYTES + 1);
            if (bytes.length > ScenarioStore.MAX_BYTES)
                throw new ServerException(200, "TOO_LARGE", "The scenario file is larger than the limit.");
            return Optional.of(bytes);
        } catch (IOException e) {
            throw new ServerException(0, null, "The response could not be read: " + e.getClass().getSimpleName());
        }
    }

    // ---- plumbing --------------------------------------------------------------------------

    private HttpRequest post(String path, Identity identity, JsonNode body, Duration timeout) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes(body)));
        if (identity != null) request.header("Authorization", "Bearer " + identity.token);
        return request.build();
    }

    private HttpRequest get(String path, Identity identity) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + identity.token).GET().build();
    }

    private static byte[] bytes(JsonNode body) {
        try {
            return Json.MAPPER.writeValueAsBytes(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpResponse<InputStream> send(HttpClient client, HttpRequest request)
            throws ServerException, InterruptedException {
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            // The exception's own text can quote request details; only its kind is kept.
            throw new ServerException(0, null, "The server could not be reached: " + e.getClass().getSimpleName());
        }
    }

    private static JsonNode json(HttpClient client, HttpRequest request, String schema)
            throws ServerException, InterruptedException {
        HttpResponse<InputStream> response = send(client, request);
        byte[] body;
        try (InputStream in = response.body()) {
            body = read(in, response.statusCode() == 200 ? JSON_BODY_LIMIT : ERROR_BODY_LIMIT);
        } catch (IOException e) {
            throw new ServerException(0, null, "The response could not be read: " + e.getClass().getSimpleName());
        }
        if (response.statusCode() != 200) throw failure(response.statusCode(), body);
        JsonNode node = parse(body);
        if (node == null || !ContractSchemas.valid(schema, node))
            throw new ServerException(200, "MALFORMED_RESPONSE", "The response does not match its format.");
        return node;
    }

    private static ServerException failure(int status, byte[] body) {
        JsonNode node = parse(body);
        String code = node != null && ContractSchemas.valid("error", node) ? node.get("error").get("code").asText() : null;
        return new ServerException(status, code, "The server refused the request.");
    }

    private static JsonNode parse(byte[] body) {
        try {
            return Json.MAPPER.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] read(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (out.size() < limit) {
            int count = in.read(buffer, 0, Math.min(buffer.length, limit - out.size()));
            if (count < 0) break;
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }
}
