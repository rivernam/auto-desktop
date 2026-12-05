package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.desktop.mockserver.MockServer;
import dev.desktop.mockserver.TestCertificate;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {
    @TempDir
    Path dir;
    private MockServer server;
    private Path configFile;
    private final CountDownLatch stop = new CountDownLatch(1);
    private CompletableFuture<Integer> running;

    @BeforeEach
    void setUp() throws Exception {
        server = MockServer.start(TestCertificate.shared());
        Path key = dir.resolve("enroll.key");
        Files.write(key, LoopFixture.KEY.getBytes(StandardCharsets.UTF_8));
        configFile = dir.resolve("agent.properties");
        Files.write(configFile, ("serverUrl=" + server.url() + "\nenrollmentKeyFile=" + slash(key)
                + "\nserverCertFile=" + slash(TestCertificate.shared().pem()) + "\nstateDir=" + slash(dir.resolve("state"))
                + "\nwaitSeconds=1\n").getBytes(StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() throws Exception {
        stop.countDown();
        if (running != null) running.get(15, TimeUnit.SECONDS);
        server.close();
    }

    private static String slash(Path path) {
        return path.toString().replace('\\', '/');
    }

    private void startMain() {
        running = CompletableFuture.supplyAsync(() -> Main.run(new String[] {"--config", configFile.toString()}, stop));
        assertTrue(server.awaitAgents(1, 15000));
        assertTrue(server.awaitPoll("agent-1", poll -> true, 10000));
    }

    @Test
    void missingConfigExitsWith2() {
        assertEquals(2, Main.run(new String[0], stop));
        assertEquals(2, Main.run(new String[] {"--config", dir.resolve("nothing.properties").toString()}, stop));
    }

    @Test
    void missingEnrollmentKeyExitsWith2() throws Exception {
        Files.delete(dir.resolve("enroll.key"));
        assertEquals(2, Main.run(new String[] {"--config", configFile.toString()}, stop));
    }

    @Test
    void secondInstanceExitsWith3() {
        startMain();
        assertEquals(3, Main.run(new String[] {"--config", configFile.toString()}, new CountDownLatch(1)));
    }

    @Test
    void startsPollsAndStops() throws Exception {
        startMain();
        assertEquals("STOPPED", server.lastPoll("agent-1").get("worker").asText());
        stop.countDown();
        assertEquals(0, running.get(15, TimeUnit.SECONDS));
        try (Stream<Path> logs = Files.list(dir.resolve("state").resolve("logs"))) {
            Path log = logs.filter(path -> path.getFileName().toString().endsWith(".log")).findFirst().orElseThrow();
            String text = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
            assertTrue(text.contains("Registered as agent-1"), text);
            assertTrue(!text.contains(LoopFixture.KEY) && !text.contains("tok_"), text);
        }
    }

    @Test
    void runWithoutWorkerFailsWithWorkerUnavailable() {
        startMain();
        server.assign("agent-1", "E1", "M", "MAIN");
        server.addScenario(SupervisorFixture.TWO_CLICKS);
        server.runScenario("agent-1", "r1", "s", 1, Map.of());
        assertTrue(server.awaitEvent("agent-1", event -> event.path("state").asText().equals("FAILED")
                && event.get("reason").get("code").asText().equals("WORKER_UNAVAILABLE"), 15000));
    }
}
