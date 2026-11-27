package io.github.tcpprobe.common.concurrent;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One-shot cooperative cancellation signal shared between a task and the probe runner.
 *
 * <p>Cancellation is cooperative: the runner checks the flag between submissions and
 * in 100 ms wait slices. It never aborts an in-flight blocking {@code Socket.connect};
 * that call stays bounded by its own connect timeout.
 */
public final class CancellationToken {

    private final AtomicBoolean cancelled = new AtomicBoolean();

    /** @return true if this call performed the transition to cancelled */
    public boolean cancel() {
        return cancelled.compareAndSet(false, true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }
}
