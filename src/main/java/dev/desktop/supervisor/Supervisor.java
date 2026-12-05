package dev.desktop.supervisor;

import java.io.Closeable;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;

/** The supervisor process without its command line: state, server connection and the three loops. */
final class Supervisor implements Closeable {
    private static final Logger LOG = Logger.getLogger(Supervisor.class.getName());

    private final Config config;
    private final SSLContext tls;
    private final MachineInfoSource machine;
    private final WorkerPort worker;
    private final ProcessTable processes;
    private final ScreenLockProbe lock;
    private final Clock clock;
    private final List<Thread> threads = new ArrayList<>();
    private AgentCore core;
    private Runnable onThreadDeath = () -> { };

    Supervisor(Config config, SSLContext tls, MachineInfoSource machine, WorkerPort worker, ProcessTable processes,
            ScreenLockProbe lock, Clock clock) {
        this.config = config;
        this.tls = tls;
        this.machine = machine;
        this.worker = worker;
        this.processes = processes;
        this.lock = lock;
        this.clock = clock;
    }

    /** What to do when one of the loops dies of an error it cannot survive. Set before start. */
    void onThreadDeath(Runnable action) {
        onThreadDeath = action;
    }

    void start() throws IOException {
        core = AgentCore.open(config.stateDir, clock);
        if (core.corrupt()) LOG.severe("JOURNAL_CORRUPT: the journal is damaged. The agent accepts no runs.");
        core.compactIfLarge();
        ServerClient client = new ServerClient(config.serverUrl, tls);
        Session session = new Session(core, new IdentityStore(config.stateDir), client, config, machine);
        ScenarioStore store = new ScenarioStore(config.stateDir.resolve("scenarios"));
        ScenarioSync sync = new ScenarioSync(client, session::identityOrNull, store, core);
        EventSender events = new EventSender(core, session, client);
        RunLoop runs = new RunLoop(core, store, sync, worker, processes, lock, clock, Thread::sleep);
        core.onChange(events::wake);
        core.onChange(runs::wake);
        launch(new PollLoop(core, session, client, machine, worker, config.waitSeconds), "poll");
        launch(events, "events");
        launch(runs, "run");
    }

    private void launch(Runnable loop, String name) {
        Thread thread = new Thread(loop, name);
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler((t, e) -> {
            LOG.log(Level.SEVERE, "Thread " + name + " died.", e);
            onThreadDeath.run();
        });
        threads.add(thread);
        thread.start();
    }

    AgentCore core() {
        return core;
    }

    /**
     * Stops the loops and closes the journal. A run in progress is not closed here: it is left as a
     * killed supervisor would leave it, and the next start reports it.
     */
    @Override
    public void close() {
        for (Thread thread : threads) thread.interrupt();
        for (Thread thread : threads) {
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        threads.clear();
        try {
            if (core != null) core.close();
        } catch (IOException e) {
            LOG.log(Level.WARNING, "The journal could not be closed: {0}", e.toString());
        }
    }
}
