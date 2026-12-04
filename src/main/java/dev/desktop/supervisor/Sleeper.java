package dev.desktop.supervisor;

/** Waiting, injected so tests do not sleep. */
interface Sleeper {
    void sleep(long ms) throws InterruptedException;
}
