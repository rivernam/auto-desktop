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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;

/**
 * The five requests of the server-agent contract. Responses are checked against the contract
 * schemas; one that does not match counts as a failed request.
 */
final class ServerClient {
    static final String AGENT_VERSION = "0.1.0";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);
    private static final int ERROR_BODY_LIMIT = 16 * 1024;
    private static final int JSON_BODY_LIMIT = 4 * 1024 * 1024;

    private final String base;
    /** The long poll has a connection of its own so that reports never wait behind it. */
    private final HttpClient pollHttp;
    private final HttpClient http;
    /** Time allowed for a whole exchange, headers and body, on top of any time the server holds a poll. */
    private final Duration requestTimeout;
    private final ExecutorService readers = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "server-read");
        thread.setDaemon(true);
        return thread;
    });

    ServerClient(URI serverUrl, SSLContext tls) {
        this(serverUrl, tls, DEFAULT_TIMEOUT);
    }

    ServerClient(URI serverUrl, SSLContext tls, Duration requestTimeout) {
        this.base = serverUrl.toString() + "/api/v1";
        this.requestTimeout = requestTimeout;
        this.pollHttp = client(tls);
        this.http = client(tls);
    }

    private HttpClient client(SSLContext tls) {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(tls)
                .connectTimeout(requestTimeout).build();
    }

    Identity register(String enrollmentKey, MachineInfo machine, String claimedEquipmentIdOrNull)
            throws ServerException, InterruptedException {
        ObjectNode body = Json.MAPPER.createObjectNode().put("enrollmentKey", enrollmentKey);
        body.set("machine", machine.registerNode());
        body.put("agentVersion", AGENT_VERSION);
        if (claimedEquipmentIdOrNull != null) body.put("claimedEquipmentId", claimedEquipmentIdOrNull);
        JsonNode response = json(http, post("/agents/register", null, body, requestTimeout), "register.response");
        return new Identity(response.get("agentId").asText(), response.get("token").asText(), machine.machineGuid);
    }

    /** Returns when the server has instructions or after waitSeconds. */
    JsonNode poll(Identity identity, ObjectNode request, int waitSeconds) throws ServerException, InterruptedException {
        request.put("waitSeconds", waitSeconds);
        return json(pollHttp, post("/agents/" + identity.agentId + "/poll", identity, request,
                requestTimeout.plusSeconds(waitSeconds)), "poll.response");
    }

    JsonNode events(Identity identity, List<JsonNode> events) throws ServerException, InterruptedException {
        ObjectNode body = Json.MAPPER.createObjectNode();
        ArrayNode list = body.putArray("events");
        events.forEach(list::add);
        return json(http, post("/agents/" + identity.agentId + "/events", identity, body, requestTimeout),
                "events.response");
    }

    JsonNode scenarioList(Identity identity) throws ServerException, InterruptedException {
        return json(http, get("/agents/" + identity.agentId + "/scenarios", identity), "scenario-list");
    }

    /** The file's bytes as the server sent them. Empty when the server has no such version. */
    Optional<byte[]> scenario(Identity identity, String scenarioId, int version)
            throws ServerException, InterruptedException {
        // Reading stops one byte past the limit; the rest of an oversize file is never fetched.
        Answer answer = exchange(http, get("/scenarios/" + scenarioId + "/versions/" + version, identity),
                ScenarioStore.MAX_BYTES + 1);
        if (answer.status == 404) return Optional.empty();
        if (answer.status != 200) throw failure(answer.status, answer.body);
        if (answer.body.length > ScenarioStore.MAX_BYTES)
            throw new ServerException(200, "TOO_LARGE", "The scenario file is larger than the limit.");
        return Optional.of(answer.body);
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
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(requestTimeout)
                .header("Authorization", "Bearer " + identity.token).GET().build();
    }

    private static byte[] bytes(JsonNode body) {
        try {
            return Json.MAPPER.writeValueAsBytes(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Answer {
        final int status;
        final byte[] body;

        Answer(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }
    }

    /**
     * Sends the request and reads at most limit bytes of the body. The request's time limit covers
     * the body too: a connection that goes silent after the headers ends as a failed request.
     */
    private Answer exchange(HttpClient client, HttpRequest request, int limit)
            throws ServerException, InterruptedException {
        long deadline = System.nanoTime() + request.timeout().orElse(requestTimeout).toNanos();
        CompletableFuture<HttpResponse<InputStream>> sending =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response;
        try {
            response = sending.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (ExecutionException | TimeoutException e) {
            sending.cancel(true);
            // The exception's own text can quote request details; only its kind is kept.
            Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            throw new ServerException(0, null, "The server could not be reached: " + cause.getClass().getSimpleName());
        } catch (InterruptedException e) {
            sending.cancel(true);
            throw e;
        }
        InputStream in = response.body();
        int max = response.statusCode() == 200 ? limit : ERROR_BODY_LIMIT;
        Future<byte[]> reading = readers.submit(() -> read(in, max));
        try {
            return new Answer(response.statusCode(),
                    reading.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
        } catch (ExecutionException | TimeoutException e) {
            throw new ServerException(0, null, "The response could not be read: " + e.getClass().getSimpleName());
        } finally {
            reading.cancel(true);
            // Closing the stream is what frees a reader that is stuck on a silent connection.
            try {
                in.close();
            } catch (IOException e) {
                // Nothing more to release.
            }
        }
    }

    private JsonNode json(HttpClient client, HttpRequest request, String schema)
            throws ServerException, InterruptedException {
        Answer answer = exchange(client, request, JSON_BODY_LIMIT);
        if (answer.status != 200) throw failure(answer.status, answer.body);
        JsonNode node = parse(answer.body);
        if (!envelopeValid(schema, node))
            throw new ServerException(200, "MALFORMED_RESPONSE", "The response does not match its format.");
        return node;
    }

    /**
     * Checks a response without its instructions. The contract has the agent judge instructions one
     * by one: a single instruction that breaks its format is rejected by the core and passed over,
     * and must not make the agent discard the response and receive the same one for ever.
     */
    static boolean envelopeValid(String schema, JsonNode node) {
        if (node == null || !node.isObject()) return false;
        if (!node.has("instructions")) return ContractSchemas.valid(schema, node);
        if (!node.get("instructions").isArray()) return false;
        ObjectNode envelope = ((ObjectNode) node).deepCopy();
        envelope.putArray("instructions");
        return ContractSchemas.valid(schema, envelope);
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
