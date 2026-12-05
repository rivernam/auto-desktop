package dev.desktop.supervisor;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;

/**
 * The supervisor process: {@code java -cp desktop-agent.jar dev.desktop.supervisor.Main --config <file>}.
 * Exit codes: 0 stopped, 2 unusable configuration, 3 another supervisor holds the state directory,
 * 70 one of its loops died.
 */
public final class Main {
    static final int EXIT_OK = 0;
    static final int EXIT_CONFIG = 2;
    static final int EXIT_ALREADY_RUNNING = 3;
    static final int EXIT_LOOP_DIED = 70;

    private Main() { }

    public static void main(String[] args) {
        CountDownLatch stop = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stop.countDown();
            try {
                finished.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "shutdown"));
        int code = run(args, stop);
        finished.countDown();
        if (code != EXIT_OK) System.exit(code);
    }

    /** Runs until the latch is released. */
    static int run(String[] args, CountDownLatch stop) {
        if (args.length != 2 || !args[0].equals("--config")) {
            System.err.println("usage: dev.desktop.supervisor.Main --config <file>");
            return EXIT_CONFIG;
        }
        Config config;
        SSLContext tls;
        try {
            config = Config.load(Paths.get(args[1]));
            config.enrollmentKey();
            tls = TrustedCertificates.fromPem(config.serverCertFile);
            Files.createDirectories(config.stateDir);
        } catch (ConfigException | IOException | GeneralSecurityException e) {
            // ConfigException names the setting; the others name the file. Neither holds a secret.
            System.err.println("Configuration error: " + e.getMessage());
            return EXIT_CONFIG;
        }
        try (FileChannel channel = FileChannel.open(config.stateDir.resolve("lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE)) {
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock == null) {
                System.err.println("Another supervisor is already running on this state directory.");
                return EXIT_ALREADY_RUNNING;
            }
            try (SupervisorLog log = SupervisorLog.install(config.stateDir.resolve("logs"));
                    // Until the worker manager exists, every run that needs the worker fails WORKER_UNAVAILABLE.
                    Supervisor supervisor = new Supervisor(config, tls, MachineInfoSource.system(), new NoWorker(),
                            name -> Set.of(), () -> false, Clock.systemUTC())) {
                Logger.getLogger(Main.class.getName()).info("Supervisor " + ServerClient.AGENT_VERSION + " starting: " + config);
                // A supervisor with a dead loop looks alive but is not; the task scheduler restarts it.
                supervisor.onThreadDeath(() -> Runtime.getRuntime().halt(EXIT_LOOP_DIED));
                supervisor.start();
                stop.await();
                Logger.getLogger(Main.class.getName()).info("Supervisor stopping.");
            }
            return EXIT_OK;
        } catch (IOException e) {
            System.err.println("The state directory cannot be used: " + e.getMessage());
            return EXIT_CONFIG;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return EXIT_OK;
        }
    }
}
