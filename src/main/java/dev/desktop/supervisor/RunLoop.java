package dev.desktop.supervisor;

import java.io.IOException;
import java.time.Clock;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Takes the next queued run, checks it, and runs it. Between runs it syncs the scenario store. */
final class RunLoop implements Runnable {
    private static final Logger LOG = Logger.getLogger(RunLoop.class.getName());
    private static final long IDLE_MS = 1000;

    private final AgentCore core;
    private final ScenarioStore store;
    private final ScenarioFetcher fetcher;
    private final BooleanSupplier syncNow;
    private final WorkerPort worker;
    private final ProcessTable processes;
    private final ScreenLockProbe lock;
    private final Clock clock;
    private final Sleeper sleeper;
    private final Backoff syncBackoff = new Backoff();
    private final Object signal = new Object();
    private boolean woken;
    /** When a failed sync is tried again; Long.MAX_VALUE when none is owed. */
    private long retrySyncAtNanos = Long.MAX_VALUE;

    RunLoop(AgentCore core, ScenarioStore store, ScenarioSync sync, WorkerPort worker, ProcessTable processes,
            ScreenLockProbe lock, Clock clock, Sleeper sleeper) {
        this(core, store, sync, sync::sync, worker, processes, lock, clock, sleeper);
    }

    RunLoop(AgentCore core, ScenarioStore store, ScenarioFetcher fetcher, BooleanSupplier syncNow, WorkerPort worker,
            ProcessTable processes, ScreenLockProbe lock, Clock clock, Sleeper sleeper) {
        this.core = core;
        this.store = store;
        this.fetcher = fetcher;
        this.syncNow = syncNow;
        this.worker = worker;
        this.processes = processes;
        this.lock = lock;
        this.clock = clock;
        this.sleeper = sleeper;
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
            if (!woken) signal.wait(ms);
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
                    LOG.log(Level.SEVERE, "The run loop failed.", e);
                    Thread.sleep(IDLE_MS);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void once() throws InterruptedException {
        if (core.halted()) {
            await(IDLE_MS);
            return;
        }
        syncIfDue();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        Optional<QueuedRun> next = core.peekNext();
        if (!next.isPresent()) {
            await(IDLE_MS);
            return;
        }
        runOne(next.get());
    }

    /** Only between runs: the store must not change under a run that is being checked or executed. */
    private void syncIfDue() {
        boolean requested = core.syncRequested();
        if (!requested && System.nanoTime() < retrySyncAtNanos) return;
        if (requested) core.syncDone();
        if (syncNow.getAsBoolean()) {
            syncBackoff.reset();
            retrySyncAtNanos = Long.MAX_VALUE;
        } else {
            // A failed sync does not hold runs back: the check before each run fetches what it needs.
            retrySyncAtNanos = System.nanoTime() + syncBackoff.nextDelayMs() * 1_000_000;
        }
    }

    /**
     * A download cut short by shutdown looks like "not available". Nothing may be recorded for the
     * run then: it stays queued and runs after the next start.
     */
    private static void stopIfShuttingDown() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private void runOne(QueuedRun run) throws InterruptedException {
        try {
            RunPlan plan;
            try {
                plan = Preflight.check(run, core.assignment(), store, lock, fetcher);
            } catch (Preflight.Failed failed) {
                stopIfShuttingDown();
                core.failBeforeStart(run.runId, failed.reason);
                return;
            } catch (IOException e) {
                stopIfShuttingDown();
                core.failBeforeStart(run.runId, new Reason("SCENARIO_UNAVAILABLE",
                        "The scenario version could not be read.", null));
                return;
            }
            // The run may have been canceled while it was being checked.
            stopIfShuttingDown();
            if (!core.startRun(run.runId)) return;
            LOG.info("Run " + run.runId + " started.");
            RunState end = new StepRunner(core, worker, processes, clock, sleeper).run(run.runId, plan);
            LOG.info("Run " + run.runId + " ended " + end + ".");
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "Run " + run.runId + " failed unexpectedly.", e);
            if (core.halted()) return;
            Reason reason = new Reason("INTERNAL_ERROR", "The agent failed while handling the run.", null);
            // What was sent to the equipment is not known here, so a started run is not called FAILED.
            if (run.runId.equals(core.currentRunId().orElse(null))) core.finishRun(run.runId, RunState.UNKNOWN, reason);
            else core.failBeforeStart(run.runId, reason);
        }
    }
}
