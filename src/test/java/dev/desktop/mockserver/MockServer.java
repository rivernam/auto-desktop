package dev.desktop.mockserver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import dev.desktop.supervisor.ContractSchemas;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;

/**
 * Stand-in for the operations server: the five requests of the server-agent contract over HTTPS.
 * Every request it receives and every response it sends is checked against the contract schemas.
 */
public final class MockServer implements Closeable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BASE = "/api/v1";

    private static final class Agent {
        final String id;
        final String token;
        ObjectNode assignment;
        final List<ObjectNode> instructions = new ArrayList<>();
        final List<JsonNode> events = new ArrayList<>();
        long lastEventSeq;
        long ackedEventSeq;
        JsonNode lastPoll;
        int pollCount;
        int eventRequests;
        long pollGeneration;
        boolean revoked;
        boolean mismatch;
        final Map<Long, Long> enqueuedNanos = new HashMap<>();
        final Map<Long, Long> recordedNanos = new HashMap<>();

        Agent(String id, String token) {
            this.id = id;
            this.token = token;
        }
    }

    private static final class Scenario {
        final String id;
        final int version;
        final byte[] bytes;
        final String model;
        final String role;

        Scenario(String id, int version, byte[] bytes, String model, String role) {
            this.id = id;
            this.version = version;
            this.bytes = bytes;
            this.model = model;
            this.role = role;
        }
    }

    private final SSLContext tls;
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "mock-server");
        thread.setDaemon(true);
        return thread;
    });
    private HttpsServer server;
    private int port;

    private final Object lock = new Object();
    private final Map<String, Agent> agents = new LinkedHashMap<>();
    private final Map<String, Scenario> scenarios = new LinkedHashMap<>();
    private final List<String> violations = new ArrayList<>();
    private String enrollmentKey = "enroll-0123456789abcdef";
    private long epoch;
    private boolean closed;
    private long delayMs;
    private boolean drop;
    private boolean skipAcks;
    private boolean malformed;
    private boolean skipCursor;
    private boolean corruptDownloads;
    private boolean stallBodies;
    private boolean rawInstructions;

    private MockServer(SSLContext tls) {
        this.tls = tls;
    }

    public static MockServer start(TestCertificate certificate) throws IOException {
        return start(certificate, 0);
    }

    public static MockServer start(TestCertificate certificate, int port) throws IOException {
        try {
            MockServer mock = new MockServer(certificate.serverContext());
            mock.port = port;
            mock.listen();
            return mock;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private void listen() throws IOException {
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
        port = server.getAddress().getPort();
    }

    public URI url() {
        return URI.create("https://localhost:" + port);
    }

    // ---- control ---------------------------------------------------------------------------

    public void enrollmentKey(String key) {
        synchronized (lock) {
            enrollmentKey = key;
        }
    }

    public void assign(String agentId, String equipmentId, String model, String role) {
        synchronized (lock) {
            agent(agentId).assignment = JSON.createObjectNode().put("equipmentId", equipmentId)
                    .put("equipmentModel", model).put("pcRole", role);
            wake();
        }
    }

    public void unassign(String agentId) {
        synchronized (lock) {
            agent(agentId).assignment = null;
            wake();
        }
    }

    /** Stores a scenario file as it is and returns its fingerprint. */
    public String addScenario(byte[] bytes) {
        try {
            JsonNode node = JSON.readTree(bytes);
            return put(new Scenario(node.get("scenarioId").asText(), node.get("version").asInt(), bytes,
                    node.path("equipmentModel").asText(null), node.path("pcRole").asText(null)));
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** Stores bytes that need not be a scenario; listed for every agent. */
    public String addRawScenario(String scenarioId, int version, byte[] bytes) {
        return put(new Scenario(scenarioId, version, bytes, null, null));
    }

    private String put(Scenario scenario) {
        synchronized (lock) {
            scenarios.put(scenario.id + "@" + scenario.version, scenario);
        }
        return sha256(scenario.bytes);
    }

    public void removeScenario(String scenarioId, int version) {
        synchronized (lock) {
            scenarios.remove(scenarioId + "@" + version);
        }
    }

    /** Adds seq and issuedAt and returns the seq. */
    public long enqueue(String agentId, ObjectNode instruction) {
        synchronized (lock) {
            Agent agent = agent(agentId);
            long seq = agent.instructions.size() + 1;
            ObjectNode full = JSON.createObjectNode().put("seq", seq);
            full.put("type", instruction.get("type").asText());
            full.put("issuedAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
            instruction.fields().forEachRemaining(field -> {
                if (!field.getKey().equals("type")) full.set(field.getKey(), field.getValue());
            });
            agent.instructions.add(full);
            agent.enqueuedNanos.put(seq, System.nanoTime());
            wake();
            return seq;
        }
    }

    /**
     * Adds an instruction exactly as given, plus its seq: for instructions that break the contract.
     * Responses that carry it are not checked against the schema.
     */
    public long enqueueRaw(String agentId, ObjectNode instruction) {
        synchronized (lock) {
            Agent agent = agent(agentId);
            long seq = agent.instructions.size() + 1;
            agent.instructions.add(instruction.deepCopy().put("seq", seq));
            agent.enqueuedNanos.put(seq, System.nanoTime());
            rawInstructions = true;
            wake();
            return seq;
        }
    }

    public long runScenario(String agentId, String runId, String scenarioId, int version, Map<String, String> params) {
        String sha;
        synchronized (lock) {
            Scenario scenario = scenarios.get(scenarioId + "@" + version);
            sha = scenario == null ? "0".repeat(64) : sha256(scenario.bytes);
        }
        return runScenario(agentId, runId, scenarioId, version, sha, params);
    }

    public long runScenario(String agentId, String runId, String scenarioId, int version, String sha256,
            Map<String, String> params) {
        ObjectNode instruction = JSON.createObjectNode().put("type", "runScenario").put("runId", runId)
                .put("scenarioId", scenarioId).put("version", version).put("sha256", sha256);
        ObjectNode values = instruction.putObject("params");
        params.forEach(values::put);
        return enqueue(agentId, instruction);
    }

    public long stopRun(String agentId, String runId) {
        return enqueue(agentId, JSON.createObjectNode().put("type", "stopRun").put("runId", runId));
    }

    public long cancelRun(String agentId, String runId) {
        return enqueue(agentId, JSON.createObjectNode().put("type", "cancelRun").put("runId", runId));
    }

    public long syncScenarios(String agentId) {
        return enqueue(agentId, JSON.createObjectNode().put("type", "syncScenarios"));
    }

    // ---- inspection ------------------------------------------------------------------------

    public List<String> agentIds() {
        synchronized (lock) {
            return new ArrayList<>(agents.keySet());
        }
    }

    /** The most recently registered agent, or null. */
    public String lastAgentId() {
        synchronized (lock) {
            String last = null;
            for (String id : agents.keySet()) last = id;
            return last;
        }
    }

    /** Reports received from the agent, each once, in eventSeq order. */
    public List<JsonNode> events(String agentId) {
        synchronized (lock) {
            return new ArrayList<>(agent(agentId).events);
        }
    }

    public JsonNode lastPoll(String agentId) {
        synchronized (lock) {
            return agent(agentId).lastPoll;
        }
    }

    public int pollCount(String agentId) {
        synchronized (lock) {
            return agent(agentId).pollCount;
        }
    }

    public int eventRequestCount(String agentId) {
        synchronized (lock) {
            return agent(agentId).eventRequests;
        }
    }

    public List<String> contractViolations() {
        synchronized (lock) {
            return new ArrayList<>(violations);
        }
    }

    /** Waits until a received report matches. */
    public boolean awaitEvent(String agentId, Predicate<JsonNode> match, long timeoutMs) {
        return await(() -> {
            Agent agent = agents.get(agentId);
            return agent != null && agent.events.stream().anyMatch(match);
        }, timeoutMs);
    }

    /** Waits until a poll request from the agent matches. */
    public boolean awaitPoll(String agentId, Predicate<JsonNode> match, long timeoutMs) {
        return await(() -> {
            Agent agent = agents.get(agentId);
            return agent != null && agent.lastPoll != null && match.test(agent.lastPoll);
        }, timeoutMs);
    }

    /** Waits until the number of registered agents reaches the count. */
    public boolean awaitAgents(int count, long timeoutMs) {
        return await(() -> agents.size() >= count, timeoutMs);
    }

    private boolean await(java.util.function.BooleanSupplier condition, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000;
        synchronized (lock) {
            while (!condition.getAsBoolean()) {
                long left = (deadline - System.nanoTime()) / 1_000_000;
                if (left <= 0) return false;
                try {
                    lock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Milliseconds from enqueueing the instruction to the arrival of a poll request whose cursor
     * covers it, which is when the agent had it on disk. -1 while that has not happened.
     */
    public long deliveryMillis(String agentId, long seq) {
        synchronized (lock) {
            Agent agent = agent(agentId);
            Long from = agent.enqueuedNanos.get(seq);
            Long to = agent.recordedNanos.get(seq);
            return from == null || to == null ? -1 : (to - from) / 1_000_000;
        }
    }

    // ---- faults ----------------------------------------------------------------------------

    public void delayResponses(long ms) {
        synchronized (lock) {
            delayMs = ms;
        }
    }

    /** Requests are handled, then the connection is closed without a response. */
    public void dropConnections(boolean on) {
        synchronized (lock) {
            drop = on;
        }
    }

    public void revoke(String agentId) {
        synchronized (lock) {
            agent(agentId).revoked = true;
            wake();
        }
    }

    public void mismatch(String agentId, boolean on) {
        synchronized (lock) {
            agent(agentId).mismatch = on;
            wake();
        }
    }

    /** Reports are stored but the response does not acknowledge them. */
    public void skipAcks(boolean on) {
        synchronized (lock) {
            skipAcks = on;
        }
    }

    public void malformedResponses(boolean on) {
        synchronized (lock) {
            malformed = on;
        }
    }

    /** The request's cursor is ignored: every instruction is sent again each time. */
    public void skipCursor(boolean on) {
        synchronized (lock) {
            skipCursor = on;
            wake();
        }
    }

    /** Scenario downloads come with one byte changed. */
    public void corruptDownloads(boolean on) {
        synchronized (lock) {
            corruptDownloads = on;
        }
    }

    /** Response headers are sent, then the body never comes and the connection stays open. */
    public void stallBodies(boolean on) {
        synchronized (lock) {
            stallBodies = on;
            wake();
        }
    }

    /** Stops listening. Everything the server knows is kept. */
    public void pause() {
        synchronized (lock) {
            wake();
        }
        server.stop(0);
    }

    /** Listens again on the same port. */
    public void resume() throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 50; attempt++) {
            try {
                listen();
                return;
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last;
    }

    @Override
    public void close() {
        synchronized (lock) {
            closed = true;
            wake();
        }
        server.stop(0);
        executor.shutdownNow();
    }

    // ---- requests --------------------------------------------------------------------------

    private void wake() {
        epoch++;
        lock.notifyAll();
    }

    private Agent agent(String agentId) {
        Agent agent = agents.get(agentId);
        if (agent == null) throw new IllegalArgumentException("No such agent: " + agentId);
        return agent;
    }

    private static final class Reply {
        final int status;
        final byte[] body;
        final String type;

        Reply(int status, byte[] body, String type) {
            this.status = status;
            this.body = body;
            this.type = type;
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Reply reply = route(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"), body);
            long delay;
            boolean dropNow;
            boolean malformedNow;
            synchronized (lock) {
                delay = delayMs;
                dropNow = drop;
                malformedNow = malformed;
            }
            if (delay > 0) Thread.sleep(delay);
            if (dropNow) return;
            boolean stall;
            synchronized (lock) {
                stall = stallBodies;
            }
            if (stall) {
                exchange.getResponseHeaders().set("Content-Type", reply.type);
                exchange.sendResponseHeaders(reply.status, reply.body.length);
                exchange.getResponseBody().flush();
                synchronized (lock) {
                    while (stallBodies && !closed) lock.wait(1000);
                }
                return;
            }
            if (malformedNow) reply = new Reply(200, "<html>proxy error</html>".getBytes(StandardCharsets.UTF_8), "text/html");
            exchange.getResponseHeaders().set("Content-Type", reply.type);
            exchange.sendResponseHeaders(reply.status, reply.body.length == 0 ? -1 : reply.body.length);
            if (reply.body.length > 0) exchange.getResponseBody().write(reply.body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private Reply route(String method, String path, String authorization, byte[] body) throws InterruptedException {
        if (!path.startsWith(BASE + "/")) return error(404, "NOT_FOUND", "No such resource.");
        String[] parts = path.substring(BASE.length() + 1).split("/");
        if (method.equals("POST") && parts.length == 2 && parts[0].equals("agents") && parts[1].equals("register"))
            return register(body);
        if (parts.length == 3 && parts[0].equals("agents")) {
            Agent agent;
            synchronized (lock) {
                agent = agents.get(parts[1]);
                if (agent == null) return error(404, "NOT_FOUND", "No such agent.");
                if (agent.revoked || !("Bearer " + agent.token).equals(authorization))
                    return error(401, "TOKEN_REVOKED", "The agent token was revoked.");
            }
            if (method.equals("POST") && parts[2].equals("poll")) return poll(agent, body);
            if (method.equals("POST") && parts[2].equals("events")) return events(agent, body);
            if (method.equals("GET") && parts[2].equals("scenarios")) return scenarioList(agent);
        }
        if (method.equals("GET") && parts.length == 4 && parts[0].equals("scenarios") && parts[2].equals("versions"))
            return scenario(authorization, parts[1], parts[3]);
        return error(404, "NOT_FOUND", "No such resource.");
    }

    private Reply register(byte[] body) {
        JsonNode request = checked("register.request", body);
        if (request == null) return error(400, "INVALID_REQUEST", "The request does not match its format.");
        synchronized (lock) {
            if (!request.get("enrollmentKey").asText().equals(enrollmentKey))
                return error(403, "ENROLLMENT_REJECTED", "The enrollment key is wrong.");
            String id = "agent-" + (agents.size() + 1);
            String token = "tok_" + sha256((id + System.nanoTime()).getBytes(StandardCharsets.UTF_8)).substring(0, 44);
            agents.put(id, new Agent(id, token));
            wake();
            return json("register.response", JSON.createObjectNode().put("agentId", id).put("token", token));
        }
    }

    private Reply poll(Agent agent, byte[] body) throws InterruptedException {
        JsonNode request = checked("poll.request", body);
        if (request == null) return error(400, "INVALID_REQUEST", "The request does not match its format.");
        synchronized (lock) {
            long cursor = request.get("instructionCursor").asLong();
            long now = System.nanoTime();
            for (long seq = 1; seq <= cursor; seq++) agent.recordedNanos.putIfAbsent(seq, now);
            agent.lastPoll = request;
            agent.pollCount++;
            // A new poll ends the one the server was holding for this agent.
            long generation = ++agent.pollGeneration;
            wake();
            if (agent.mismatch) return error(409, "MACHINE_MISMATCH", "The machine differs from the registered one.");
            long deadline = now + request.path("waitSeconds").asLong(30) * 1_000_000_000L;
            while (!closed && !agent.revoked && !agent.mismatch && agent.pollGeneration == generation
                    && pending(agent, cursor).isEmpty()) {
                long left = (deadline - System.nanoTime()) / 1_000_000;
                if (left <= 0) break;
                lock.wait(left);
            }
            if (agent.revoked) return error(401, "TOKEN_REVOKED", "The agent token was revoked.");
            if (agent.mismatch) return error(409, "MACHINE_MISMATCH", "The machine differs from the registered one.");
            ObjectNode response = JSON.createObjectNode();
            if (agent.assignment == null) response.putNull("assignment");
            else response.set("assignment", agent.assignment.deepCopy());
            response.set("instructions", agent.pollGeneration == generation ? pending(agent, cursor) : JSON.createArrayNode());
            response.put("serverTime", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
            return json("poll.response", response);
        }
    }

    private ArrayNode pending(Agent agent, long cursor) {
        ArrayNode out = JSON.createArrayNode();
        long from = skipCursor ? 0 : cursor;
        for (ObjectNode instruction : agent.instructions) {
            if (out.size() >= 64) break;
            if (instruction.get("seq").asLong() > from) out.add(instruction.deepCopy());
        }
        return out;
    }

    private Reply events(Agent agent, byte[] body) {
        JsonNode request = checked("events.request", body);
        if (request == null) return error(400, "INVALID_REQUEST", "The request does not match its format.");
        synchronized (lock) {
            agent.eventRequests++;
            for (JsonNode event : request.get("events")) {
                long seq = event.get("eventSeq").asLong();
                if (seq <= agent.lastEventSeq) continue;
                // A gap means reports were lost on the way: nothing after it is taken.
                if (seq != agent.lastEventSeq + 1) break;
                agent.events.add(event.deepCopy());
                agent.lastEventSeq = seq;
            }
            wake();
            if (!skipAcks) agent.ackedEventSeq = agent.lastEventSeq;
            ObjectNode response = JSON.createObjectNode().put("ackedEventSeq", agent.ackedEventSeq);
            long cursor = agent.lastPoll == null ? Long.MAX_VALUE : agent.lastPoll.get("instructionCursor").asLong();
            response.set("instructions", pending(agent, cursor));
            return json("events.response", response);
        }
    }

    private Reply scenarioList(Agent agent) {
        synchronized (lock) {
            ObjectNode response = JSON.createObjectNode();
            ArrayNode list = response.putArray("scenarios");
            for (Scenario scenario : scenarios.values()) {
                boolean listed = scenario.model == null || (agent.assignment != null
                        && scenario.model.equals(agent.assignment.get("equipmentModel").asText())
                        && scenario.role.equals(agent.assignment.get("pcRole").asText()));
                if (listed) list.addObject().put("scenarioId", scenario.id).put("version", scenario.version)
                        .put("sha256", sha256(scenario.bytes));
            }
            return json("scenario-list", response);
        }
    }

    private Reply scenario(String authorization, String scenarioId, String version) {
        synchronized (lock) {
            boolean known = false;
            for (Agent agent : agents.values())
                known |= !agent.revoked && ("Bearer " + agent.token).equals(authorization);
            if (!known) return error(401, "TOKEN_REVOKED", "The agent token was revoked.");
            Scenario scenario = scenarios.get(scenarioId + "@" + version);
            if (scenario == null) return error(404, "NOT_FOUND", "No such scenario version.");
            byte[] bytes = scenario.bytes.clone();
            if (corruptDownloads) bytes[bytes.length - 1] ^= 1;
            return new Reply(200, bytes, "application/json");
        }
    }

    /** The parsed request when it matches the schema; otherwise null and a recorded violation. */
    private JsonNode checked(String target, byte[] body) {
        try {
            JsonNode node = JSON.readTree(body);
            if (node != null && ContractSchemas.schemaFor(target).validate(node).isEmpty()) return node;
            violation(target + " request: " + (node == null ? "empty" : ContractSchemas.schemaFor(target).validate(node)));
        } catch (IOException e) {
            violation(target + " request is not JSON");
        }
        return null;
    }

    private void violation(String text) {
        synchronized (lock) {
            violations.add(text);
        }
    }

    private Reply json(String target, JsonNode node) {
        boolean raw;
        synchronized (lock) {
            raw = rawInstructions && node.has("instructions");
        }
        if (!raw && !ContractSchemas.schemaFor(target).validate(node).isEmpty())
            violation(target + " response: " + ContractSchemas.schemaFor(target).validate(node));
        try {
            return new Reply(200, JSON.writeValueAsBytes(node), "application/json");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Reply error(int status, String code, String message) {
        ObjectNode node = JSON.createObjectNode();
        node.putObject("error").put("code", code).put("message", message);
        try {
            return new Reply(status, JSON.writeValueAsBytes(node), "application/json");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            StringBuilder text = new StringBuilder();
            for (byte part : MessageDigest.getInstance("SHA-256").digest(bytes)) text.append(String.format("%02x", part));
            return text.toString();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
