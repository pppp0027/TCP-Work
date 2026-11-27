package io.github.tcpprobe.task;

import io.github.tcpprobe.common.concurrent.CancellationToken;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.github.tcpprobe.probe.model.ProbeTarget;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mutable async task state. Fields are published via volatile / atomics so the polling
 * endpoint can read a consistent snapshot without locking.
 *
 * <p><b>Status ownership.</b> A PENDING task may be moved to CANCELLED by the cancelling
 * thread. Once a task is RUNNING, only the worker thread may publish a terminal status;
 * cancellation just flips the token. This rule removes the cancel/complete write race.
 */
public final class ProbeTask {

    private final String id;
    private final List<ProbeTarget> targets;
    private final int timeoutMs;
    private final Instant createdAt;
    private final CancellationToken cancellationToken = new CancellationToken();

    private final AtomicReference<TaskStatus> status = new AtomicReference<>(TaskStatus.PENDING);
    private final AtomicInteger completed = new AtomicInteger();
    private volatile Instant startedAt;
    private volatile Instant finishedAt;
    private volatile Instant cancelRequestedAt;
    private volatile List<ProbeResult> results = List.of();
    private volatile String error;

    private ProbeTask(String id, List<ProbeTarget> targets, int timeoutMs, Instant createdAt) {
        this.id = id;
        this.targets = List.copyOf(targets);
        this.timeoutMs = timeoutMs;
        this.createdAt = createdAt;
    }

    public static ProbeTask pending(String id, List<ProbeTarget> targets, int timeoutMs, Instant createdAt) {
        return new ProbeTask(id, targets, timeoutMs, createdAt);
    }

    /**
     * Only the worker calls this. Returns false when the task was cancelled while queued,
     * in which case the worker must exit without probing.
     */
    public boolean markRunning(Instant now) {
        if (!status.compareAndSet(TaskStatus.PENDING, TaskStatus.RUNNING)) {
            return false;
        }
        this.startedAt = now;
        return true;
    }

    /**
     * PENDING tasks transition immediately (no worker owns them yet). RUNNING tasks are
     * only flagged; the worker observes the token and publishes CANCELLED itself.
     */
    public CancelDisposition requestCancel(Instant now) {
        while (true) {
            TaskStatus current = status.get();
            if (current == TaskStatus.PENDING) {
                if (status.compareAndSet(TaskStatus.PENDING, TaskStatus.CANCELLED)) {
                    this.cancelRequestedAt = now;
                    this.finishedAt = now;
                    cancellationToken.cancel();
                    return CancelDisposition.CANCELLED;
                }
                continue; // worker won the PENDING -> RUNNING race; re-read
            }
            if (current == TaskStatus.RUNNING) {
                if (this.cancelRequestedAt == null) {
                    this.cancelRequestedAt = now;
                }
                cancellationToken.cancel();
                return status.get() == TaskStatus.RUNNING
                        ? CancelDisposition.REQUESTED
                        : CancelDisposition.ALREADY_TERMINAL;
            }
            return CancelDisposition.ALREADY_TERMINAL;
        }
    }

    /** Called per finalized probe so pollers see progress while the batch runs. */
    public void recordProgress(ProbeResult ignored) {
        completed.incrementAndGet();
    }

    public void complete(List<ProbeResult> finalResults, Instant now) {
        this.results = List.copyOf(finalResults);
        this.completed.set(finalResults.size());
        this.finishedAt = now;
        if (cancellationToken.isCancelled()) {
            this.status.set(TaskStatus.CANCELLED);
        } else if (finalResults.stream().anyMatch(r -> r.status() == ProbeStatus.ABORTED)) {
            this.status.set(TaskStatus.PARTIAL);
        } else {
            this.status.set(TaskStatus.COMPLETED);
        }
    }

    public void fail(String reason, Instant now) {
        this.error = reason;
        this.finishedAt = now;
        this.status.set(cancellationToken.isCancelled() ? TaskStatus.CANCELLED : TaskStatus.FAILED);
    }

    public String id() {
        return id;
    }

    public List<ProbeTarget> targets() {
        return targets;
    }

    public int timeoutMs() {
        return timeoutMs;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public TaskStatus status() {
        return status.get();
    }

    public int completedCount() {
        return completed.get();
    }

    public Instant startedAt() {
        return startedAt;
    }

    public Instant finishedAt() {
        return finishedAt;
    }

    public Instant cancelRequestedAt() {
        return cancelRequestedAt;
    }

    public List<ProbeResult> results() {
        return results;
    }

    public String error() {
        return error;
    }

    public CancellationToken cancellationToken() {
        return cancellationToken;
    }

    public boolean isCancellationRequested() {
        return cancellationToken.isCancelled();
    }
}
