package io.github.tcpprobe.task;

import io.github.tcpprobe.probe.ProbeResult;
import io.github.tcpprobe.probe.ProbeStatus;
import io.github.tcpprobe.probe.ProbeTarget;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Mutable async task state. Fields are published via volatile / atomics so the
 * polling endpoint can read a consistent snapshot without locking.
 */
public final class ProbeTask {

    private final String id;
    private final List<ProbeTarget> targets;
    private final int timeoutMs;
    private final Instant createdAt;

    private final AtomicReference<TaskStatus> status = new AtomicReference<>(TaskStatus.PENDING);
    private final AtomicInteger completed = new AtomicInteger();
    private volatile Instant startedAt;
    private volatile Instant finishedAt;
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

    public void markRunning(Instant now) {
        this.startedAt = now;
        this.status.set(TaskStatus.RUNNING);
    }

    /** Called per finalized probe so pollers see progress while the batch runs. */
    public void recordProgress(ProbeResult ignored) {
        completed.incrementAndGet();
    }

    public void complete(List<ProbeResult> finalResults, Instant now) {
        this.results = List.copyOf(finalResults);
        this.completed.set(finalResults.size());
        boolean partial = finalResults.stream().anyMatch(r -> r.status() == ProbeStatus.ABORTED);
        this.status.set(partial ? TaskStatus.PARTIAL : TaskStatus.COMPLETED);
        this.finishedAt = now;
    }

    public void fail(String reason, Instant now) {
        this.error = reason;
        this.status.set(TaskStatus.FAILED);
        this.finishedAt = now;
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

    public List<ProbeResult> results() {
        return results;
    }

    public String error() {
        return error;
    }
}
