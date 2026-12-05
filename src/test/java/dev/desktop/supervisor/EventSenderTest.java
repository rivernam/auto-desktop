package dev.desktop.supervisor;

import static dev.desktop.supervisor.CoreFixture.list;
import static dev.desktop.supervisor.CoreFixture.run;
import static dev.desktop.supervisor.LoopFixture.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EventSenderTest {
    @TempDir
    Path dir;
    private LoopFixture fixture;

    @BeforeEach
    void start() throws Exception {
        fixture = new LoopFixture(dir);
        fixture.open();
    }

    @AfterEach
    void stop() throws Exception {
        fixture.close();
    }

    private void makeEvents(int from, int count) {
        fixture.core.onAssignment(CoreFixture.ASSIGNED);
        for (int i = from; i < from + count; i++) fixture.core.onInstructions(list(run(i, "r" + i)));
    }

    private List<Long> received() {
        List<Long> seqs = new ArrayList<>();
        for (JsonNode event : fixture.server.events("agent-1")) seqs.add(event.get("eventSeq").asLong());
        return seqs;
    }

    @Test
    void sendsPendingEventsInOrder() throws Exception {
        fixture.session.ensureRegistered();
        makeEvents(1, 3);
        fixture.startEvents();
        assertTrue(await(() -> fixture.core.pendingEvents(10).isEmpty(), 5000));
        assertEquals(List.of(1L, 2L, 3L), received());
        // New reports wake the sender.
        makeEvents(4, 1);
        assertTrue(await(() -> received().size() == 4, 2000));
        assertEquals(List.of(), fixture.server.contractViolations());
    }

    @Test
    void eventsAreResentUntilAcked() throws Exception {
        fixture.session.ensureRegistered();
        fixture.server.skipAcks(true);
        fixture.startEvents();
        makeEvents(1, 2);
        assertTrue(await(() -> received().size() == 2, 5000));
        assertEquals(2, fixture.core.pendingEvents(10).size());
        fixture.server.skipAcks(false);
        assertTrue(await(() -> fixture.core.pendingEvents(10).isEmpty(), 8000));
        assertEquals(List.of(1L, 2L), received());
    }

    @Test
    void droppedResponseIsRetried() throws Exception {
        fixture.session.ensureRegistered();
        fixture.server.dropConnections(true);
        fixture.startEvents();
        makeEvents(1, 2);
        assertTrue(await(() -> received().size() == 2, 5000));
        assertFalse(fixture.core.pendingEvents(10).isEmpty());
        fixture.server.dropConnections(false);
        assertTrue(await(() -> fixture.core.pendingEvents(10).isEmpty(), 8000));
        assertEquals(List.of(1L, 2L), received());
    }

    @Test
    void instructionsInTheEventsResponseAreHandled() throws Exception {
        Identity identity = fixture.session.ensureRegistered();
        fixture.client.poll(identity, ServerClientTest.pollBody(0), 0);
        fixture.server.cancelRun("agent-1", "a");
        fixture.startEvents();
        fixture.core.workerRestarted("CRASH");
        assertTrue(await(() -> fixture.core.instructionCursor() == 1, 5000));
    }

    @Test
    void sendsNothingWithoutIdentity() throws Exception {
        makeEvents(1, 2);
        fixture.startEvents();
        Thread.sleep(500);
        assertTrue(fixture.server.agentIds().isEmpty());
        assertEquals(2, fixture.core.pendingEvents(10).size());
    }
}
