package dev.desktop.supervisor;

import static dev.desktop.supervisor.Scenarios.click;
import static dev.desktop.supervisor.Scenarios.target;

import com.fasterxml.jackson.databind.JsonNode;
import dev.desktop.mockserver.MockServer;
import dev.desktop.mockserver.TestCertificate;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A supervisor with a fake worker, connected to a mock server. */
final class SupervisorFixture implements AutoCloseable {
    /** Two invoke clicks on the same button: scenario "s", version 1, model "M", role "MAIN". */
    static final byte[] TWO_CLICKS = Scenarios.bytes(Scenarios.scenario(
            click("first", "invoke", target("EqMain.exe", "Main", "Load")),
            click("second", "invoke", target("EqMain.exe", "Main", "Load"))));

    final MockServer server;
    final Path stateDir;
    final Path keyFile;
    final Config config;
    FakeWorker worker = newWorker();
    final FakeProcessTable processes = new FakeProcessTable().add(10, "EqMain.exe");
    Supervisor supervisor;

    SupervisorFixture(Path dir) throws Exception {
        server = MockServer.start(TestCertificate.shared());
        stateDir = dir.resolve("state");
        Files.createDirectories(stateDir);
        keyFile = dir.resolve("enroll.key");
        Files.write(keyFile, LoopFixture.KEY.getBytes(StandardCharsets.UTF_8));
        config = new Config(server.url(), keyFile, TestCertificate.shared().pem(), stateDir, null, "x11", 1);
        server.addScenario(TWO_CLICKS);
    }

    static FakeWorker newWorker() {
        FakeWorker worker = new FakeWorker();
        String main = worker.addWindow(10, "Main");
        worker.addElement(main, Map.of("name", "Load", "role", "Button"));
        return worker;
    }

    /** Starts the supervisor and returns once it polls. The newest agent gets the equipment. */
    String start() throws Exception {
        int known = server.agentIds().size();
        boolean registered = Files.exists(stateDir.resolve("identity.json"));
        supervisor = new Supervisor(config, TrustedCertificates.fromPem(config.serverCertFile),
                () -> ServerClientTest.MACHINE, worker, processes, () -> false, Clock.systemUTC());
        supervisor.start();
        if (!registered && !server.awaitAgents(known + 1, 10000)) throw new IllegalStateException("not registered");
        String agent = server.lastAgentId();
        server.assign(agent, "E1", "M", "MAIN");
        if (!server.awaitPoll(agent, poll -> true, 10000)) throw new IllegalStateException("no poll");
        return agent;
    }

    void run(String agent, String runId) {
        server.runScenario(agent, runId, "s", 1, Map.of());
    }

    boolean awaitState(String agent, String runId, String state) {
        return server.awaitEvent(agent, event -> event.path("type").asText().equals("runStateChanged")
                && event.get("runId").asText().equals(runId) && event.get("state").asText().equals(state), 15000);
    }

    /** Reports the server received, as short strings. */
    List<String> received(String agent) {
        List<String> out = new ArrayList<>();
        for (JsonNode event : server.events(agent)) out.add(CoreFixture.summary(event));
        return out;
    }

    @Override
    public void close() {
        if (supervisor != null) supervisor.close();
        server.close();
    }
}
