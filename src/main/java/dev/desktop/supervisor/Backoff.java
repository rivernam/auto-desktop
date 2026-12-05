package dev.desktop.supervisor;

/** Retry delays: one second, doubling, at most thirty seconds. */
final class Backoff {
    private static final long FIRST_MS = 1000;
    private static final long MAX_MS = 30_000;
    private long next = FIRST_MS;

    long nextDelayMs() {
        long delay = next;
        next = Math.min(MAX_MS, next * 2);
        return delay;
    }

    void reset() {
        next = FIRST_MS;
    }
}
