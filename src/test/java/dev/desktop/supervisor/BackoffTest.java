package dev.desktop.supervisor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class BackoffTest {
    @Test
    void doublesUpTo30Seconds() {
        Backoff backoff = new Backoff();
        long[] expected = {1000, 2000, 4000, 8000, 16000, 30000, 30000};
        for (long delay : expected) assertEquals(delay, backoff.nextDelayMs());
    }

    @Test
    void resetGoesBackToOneSecond() {
        Backoff backoff = new Backoff();
        backoff.nextDelayMs();
        backoff.nextDelayMs();
        backoff.reset();
        assertEquals(1000, backoff.nextDelayMs());
    }
}
