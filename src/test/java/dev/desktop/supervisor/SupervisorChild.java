package dev.desktop.supervisor;

import java.net.URI;
import java.nio.file.Paths;
import java.time.Clock;

/**
 * A supervisor in a JVM of its own, for the test that kills it. Its fake worker never answers an
 * action: the process is killed while the first action is with the worker.
 */
public final class SupervisorChild {
    private SupervisorChild() { }

    public static void main(String[] args) throws Exception {
        Config config = new Config(URI.create(args[0]), Paths.get(args[2]), Paths.get(args[1]), Paths.get(args[3]),
                null, "x11", 1);
        FakeWorker worker = SupervisorFixture.newWorker();
        worker.onAct(act -> {
            System.out.println("ACT " + act.get("id").asText());
            System.out.flush();
            try {
                Thread.sleep(Long.MAX_VALUE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Supervisor supervisor = new Supervisor(config, TrustedCertificates.fromPem(config.serverCertFile),
                () -> ServerClientTest.MACHINE, worker, new FakeProcessTable().add(10, "EqMain.exe"), () -> false,
                Clock.systemUTC());
        supervisor.start();
        System.out.println("STARTED");
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }
}
