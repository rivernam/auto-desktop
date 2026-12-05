package dev.desktop.supervisor;

import dev.desktop.mockserver.MockServer;
import dev.desktop.mockserver.TestCertificate;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** A mock server, a state directory and the pieces the server loops need. */
final class LoopFixture implements AutoCloseable {
    static final String KEY = "enroll-0123456789abcdef";
    final MockServer server;
    final Path stateDir;
    final Config config;
    final ServerClient client;
    final IdentityStore identities;
    final FakeWorker worker = new FakeWorker();
    AgentCore core;
    Session session;
    private final List<Thread> threads = new ArrayList<>();

    LoopFixture(Path dir) throws Exception {
        server = MockServer.start(TestCertificate.shared());
        stateDir = dir.resolve("state");
        Files.createDirectories(stateDir);
        Path keyFile = dir.resolve("enroll.key");
        Files.write(keyFile, KEY.getBytes(StandardCharsets.UTF_8));
        config = new Config(server.url(), keyFile, TestCertificate.shared().pem(), stateDir, null, "x11", 1);
        client = new ServerClient(server.url(), TrustedCertificates.fromPem(config.serverCertFile));
        identities = new IdentityStore(stateDir);
    }

    /** Opens the core and the session; call after preparing the state directory. */
    void open() throws Exception {
        core = AgentCore.open(stateDir, Clock.systemUTC());
        session = new Session(core, identities, client, config, () -> ServerClientTest.MACHINE);
    }

    void startPolling() {
        start(new PollLoop(core, session, client, () -> ServerClientTest.MACHINE, worker, config.waitSeconds), "poll");
    }

    EventSender startEvents() {
        EventSender sender = new EventSender(core, session, client);
        core.onChange(sender::wake);
        start(sender, "events");
        return sender;
    }

    void start(Runnable loop, String name) {
        Thread thread = new Thread(loop, name);
        thread.setDaemon(true);
        threads.add(thread);
        thread.start();
    }

    void stopThreads() throws InterruptedException {
        for (Thread thread : threads) thread.interrupt();
        for (Thread thread : threads) thread.join(5000);
        threads.clear();
    }

    static boolean await(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) return false;
            Thread.sleep(20);
        }
        return true;
    }

    @Override
    public void close() throws Exception {
        stopThreads();
        if (core != null) core.close();
        server.close();
    }
}
