package io.github.bhushanchinmay.botdesk.llm;

import java.time.Duration;

/**
 * Stops calling a model that keeps failing. After FAILURES_TO_OPEN failures in a row it opens and refuses
 * calls for PAUSE. Then it lets one test call through: success closes it, failure starts a new pause.
 *
 * A test call that never reports back (for example a shutdown) cannot jam it: letting one through starts the
 * next pause, so another is allowed after that. Times are System.nanoTime() values, passed in so tests need no sleep.
 */
public final class CircuitBreaker {

    public static final int FAILURES_TO_OPEN = 5;
    public static final Duration PAUSE = Duration.ofSeconds(30);

    private int failuresInARow;
    private long pausedAt;

    public synchronized boolean allows(long now) {
        if (failuresInARow < FAILURES_TO_OPEN) return true;
        if (now - pausedAt < PAUSE.toNanos()) return false;
        pausedAt = now;
        return true;
    }

    public synchronized void succeeded() { failuresInARow = 0; }

    public synchronized void failed(long now) {
        failuresInARow++;
        pausedAt = now;
    }
}
