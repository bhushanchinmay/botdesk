package io.github.bhushanchinmay.botdesk.llm;

import java.time.Duration;

/** How long to wait before trying a model again. */
public final class Backoff {

    private Backoff() {}

    /**
     * Doubles each time: base, 2 x base, 4 x base. Half is fixed and half is random (jitter), so callers that
     * failed together do not all come back together. Never shorter than the provider's Retry-After.
     *
     * @param random from 0 to 1
     */
    public static Duration delay(int attempt, Duration base, Duration retryAfter, double random) {
        long longest = base.toNanos() << (attempt - 1);
        Duration delay = Duration.ofNanos((long) (longest * (0.5 + random / 2)));
        return delay.compareTo(retryAfter) > 0 ? delay : retryAfter;
    }

    /** shortcut: reads seconds only and ignores the HTTP date form, add dates if a provider sends them. */
    public static Duration retryAfter(String header) {
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(header.strip())));
        } catch (NumberFormatException e) {
            return Duration.ZERO;
        }
    }
}
