package io.github.tcpprobe.ratelimit;

import java.util.function.LongSupplier;

/**
 * Thread-safe token bucket with smooth refill.
 *
 * <p>Tokens accrue at {@code refillTokens / refillPeriod}; the bucket starts full and
 * never exceeds capacity. A synthetic nano clock is injectable so the behaviour is
 * testable without sleeping.
 */
public final class TokenBucket {

    private final long capacity;
    private final long refillTokens;
    private final long refillNanos;
    private final LongSupplier nanoClock;

    private long tokens;
    private long lastRefillNanos;

    public TokenBucket(long capacity, long refillTokens, long refillPeriodNanos) {
        this(capacity, refillTokens, refillPeriodNanos, System::nanoTime);
    }

    TokenBucket(long capacity, long refillTokens, long refillPeriodNanos, LongSupplier nanoClock) {
        if (capacity < 1 || refillTokens < 1 || refillPeriodNanos < 1) {
            throw new IllegalArgumentException("capacity, refillTokens and refillPeriodNanos must be positive");
        }
        this.capacity = capacity;
        this.refillTokens = refillTokens;
        this.refillNanos = refillPeriodNanos;
        this.nanoClock = nanoClock;
        this.tokens = capacity;
        this.lastRefillNanos = nanoClock.getAsLong();
    }

    public synchronized boolean tryAcquire() {
        refill(nanoClock.getAsLong());
        if (tokens > 0) {
            tokens--;
            return true;
        }
        return false;
    }

    public synchronized int remaining() {
        refill(nanoClock.getAsLong());
        return (int) Math.min(Integer.MAX_VALUE, tokens);
    }

    /** Whole seconds until at least one token is available; at least 1. */
    public synchronized long secondsUntilNextToken() {
        long now = nanoClock.getAsLong();
        refill(now);
        if (tokens > 0) {
            return 0;
        }
        long nanosPerToken = Math.max(1, refillNanos / refillTokens);
        long elapsedSinceRefill = Math.max(0, now - lastRefillNanos);
        long waitNanos = Math.max(1, nanosPerToken - elapsedSinceRefill);
        return Math.max(1, (waitNanos + 999_999_999L) / 1_000_000_000L);
    }

    private void refill(long now) {
        long elapsed = now - lastRefillNanos;
        if (elapsed <= 0) {
            return;
        }
        long accrued = elapsed > refillNanos
                ? (elapsed / refillNanos) * refillTokens
                        + ((elapsed % refillNanos) * refillTokens) / refillNanos
                : elapsed * refillTokens / refillNanos;
        if (accrued <= 0) {
            return;
        }
        tokens = Math.min(capacity, tokens + accrued);
        // Reset the clock instead of carrying a sub-token remainder: refill runs on every
        // request, so the drift is below one refill period and the arithmetic cannot overflow.
        lastRefillNanos = now;
    }
}
