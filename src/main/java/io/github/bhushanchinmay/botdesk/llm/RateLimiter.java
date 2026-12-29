package io.github.bhushanchinmay.botdesk.llm;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Allows at most N requests in any 60 seconds. It remembers when the last N were sent, so a new one waits
 * until the oldest is a minute old. A counter reset every minute would allow 2N around the reset.
 */
public final class RateLimiter {

    private static final long WINDOW = Duration.ofMinutes(1).toNanos();

    private final int perMinute;
    private final Deque<Long> sentAt = new ArrayDeque<>();

    public RateLimiter(int perMinute) { this.perMinute = perMinute; }

    /** Books the next free slot and returns the nanoseconds to wait for it. The caller sleeps, outside this lock. */
    public synchronized long reserve(long now) {
        long wait = sentAt.size() < perMinute ? 0 : Math.max(0, sentAt.removeFirst() + WINDOW - now);
        sentAt.addLast(now + wait);
        return wait;
    }
}
