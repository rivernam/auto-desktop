package dev.desktop.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Sends the reports the server has not acknowledged, in order, until it acknowledges them. While
 * a run is in progress it sends a request every five seconds even when there is nothing to send.
 */
final class EventSender implements Runnable {
    private static final Logger LOG = Logger.getLogger(EventSender.class.getName());
    static final int BATCH = 256;
    static final long IDLE_MS = 5000;

    private final AgentCore core;
    private final Session session;
    private final ServerClient client;
    private final Backoff backoff = new Backoff();
    private final Object signal = new Object();
    private boolean woken;
    private long lastSentNanos = System.nanoTime();

    EventSender(AgentCore core, Session session, ServerClient client) {
        this.core = core;
        this.session = session;
        this.client = client;
    }

    /** Called when the core has recorded something. Returns at once. */
    void wake() {
        synchronized (signal) {
            woken = true;
            signal.notifyAll();
        }
    }

    private void await(long ms) throws InterruptedException {
        synchronized (signal) {
            if (!woken && ms > 0) signal.wait(ms);
            woken = false;
        }
    }

    @Override
    public void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    once();
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "Sending reports failed: {0}", e.toString());
                    Thread.sleep(backoff.nextDelayMs());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void once() throws InterruptedException {
        // Read before the identity: if the identity is dropped after this, the answer is ignored.
        long epoch = core.identityEpoch();
        Identity identity = session.identityOrNull();
        if (identity == null || core.halted()) {
            await(IDLE_MS);
            return;
        }
        List<JsonNode> batch = core.pendingEvents(BATCH);
        long sinceLastMs = (System.nanoTime() - lastSentNanos) / 1_000_000;
        boolean heartbeat = core.currentRunId().isPresent() && sinceLastMs >= IDLE_MS;
        if (batch.isEmpty() && !heartbeat) {
            await(core.currentRunId().isPresent() ? IDLE_MS - sinceLastMs : IDLE_MS);
            return;
        }
        try {
            JsonNode response = client.events(identity, batch);
            lastSentNanos = System.nanoTime();
            if (core.halted()) return;
            long acked = response.get("ackedEventSeq").asLong();
            // An answer for an identity that was dropped meanwhile says nothing about the new one;
            // the core checks that under its own lock.
            core.onEventsAcked(epoch, acked);
            core.onInstructions(epoch, response.get("instructions"));
            if (!batch.isEmpty() && acked < batch.get(0).get("eventSeq").asLong()) {
                // The server took the request but acknowledged nothing new: try again, not at once.
                Thread.sleep(backoff.nextDelayMs());
            } else {
                backoff.reset();
            }
        } catch (ServerException e) {
            LOG.log(Level.FINE, "Sending reports failed: {0}", e.getMessage());
            Thread.sleep(backoff.nextDelayMs());
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Sending reports failed: {0}", e.toString());
            Thread.sleep(backoff.nextDelayMs());
        }
    }
}
