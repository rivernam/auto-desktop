package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Keeps one poll request open at the server: heartbeat and the way instructions arrive. */
final class PollLoop implements Runnable {
    private static final Logger LOG = Logger.getLogger(PollLoop.class.getName());

    private final AgentCore core;
    private final Session session;
    private final ServerClient client;
    private final MachineInfoSource machine;
    private final WorkerPort worker;
    private final int waitSeconds;
    private final Backoff backoff = new Backoff();

    PollLoop(AgentCore core, Session session, ServerClient client, MachineInfoSource machine, WorkerPort worker,
            int waitSeconds) {
        this.core = core;
        this.session = session;
        this.client = client;
        this.machine = machine;
        this.worker = worker;
        this.waitSeconds = waitSeconds;
    }

    @Override
    public void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    once();
                } catch (RuntimeException e) {
                    // The heartbeat must not stop because one round failed, whatever the reason.
                    LOG.log(Level.WARNING, "Poll round failed: {0}", e.toString());
                    Thread.sleep(backoff.nextDelayMs());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void once() throws InterruptedException {
        try {
            long epoch = core.identityEpoch();
            Identity identity = session.ensureRegistered();
            JsonNode response = client.poll(identity, request(), waitSeconds);
            if (core.halted()) {
                // Nothing is recorded, so the cursor stands still and a server with instructions
                // answers at once every time: the heartbeat is slowed down instead of spinning.
                Thread.sleep(backoff.nextDelayMs());
                return;
            }
            backoff.reset();
            JsonNode assignment = response.get("assignment");
            core.onPollAnswer(epoch, assignment.isNull() ? null : new Assignment(assignment.get("equipmentId").asText(),
                    assignment.get("equipmentModel").asText(), assignment.get("pcRole").asText()),
                    response.get("instructions"));
        } catch (ServerException e) {
            if (e.tokenRevoked()) {
                session.onTokenRevoked();
                return;
            }
            if (e.machineMismatch() && !core.halted()) core.setBlocked(true);
            LOG.log(Level.FINE, "Poll failed: {0}", e.getMessage());
            Thread.sleep(backoff.nextDelayMs());
        } catch (IOException | RuntimeException e) {
            // A journal write failure lands here; from then on the agent reports itself BLOCKED.
            LOG.log(Level.WARNING, "Poll round failed: {0}", e.toString());
            Thread.sleep(backoff.nextDelayMs());
        }
    }

    private ObjectNode request() throws IOException {
        ObjectNode body = Json.MAPPER.createObjectNode();
        body.set("machine", machine.read().pollNode());
        body.put("agentVersion", ServerClient.AGENT_VERSION).put("state", core.pollState())
                .put("worker", worker.status());
        String current = core.currentRunId().orElse(null);
        if (current == null) body.putNull("currentRunId");
        else body.put("currentRunId", current);
        ArrayNode queued = body.putArray("queuedRunIds");
        core.queuedRunIds().forEach(queued::add);
        return body.put("instructionCursor", core.instructionCursor());
    }
}
