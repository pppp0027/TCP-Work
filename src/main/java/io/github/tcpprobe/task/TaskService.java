package io.github.tcpprobe.task;

import io.github.tcpprobe.common.error.BusinessException;
import io.github.tcpprobe.common.error.ErrorCode;
import io.github.tcpprobe.probe.ProbeBatchRunner;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Accepts async task submissions, runs them on the task worker pool, and cancels them. */
@Service
public class TaskService {

    private static final Logger log = LoggerFactory.getLogger(TaskService.class);

    private final TaskStore store;
    private final ProbeBatchRunner batchRunner;
    private final Executor taskExecutor;
    private final Clock clock;
    private final TaskMetrics taskMetrics;

    public TaskService(TaskStore store,
                       ProbeBatchRunner batchRunner,
                       @Qualifier("probeTaskExecutor") Executor taskExecutor,
                       Clock clock,
                       TaskMetrics taskMetrics) {
        this.store = store;
        this.batchRunner = batchRunner;
        this.taskExecutor = taskExecutor;
        this.clock = clock;
        this.taskMetrics = taskMetrics;
    }

    public ProbeTask submit(List<ProbeTarget> targets, int timeoutMs) {
        ProbeTask task = ProbeTask.pending(UUID.randomUUID().toString(), targets, timeoutMs, clock.instant());
        try {
            taskExecutor.execute(() -> run(task));
        } catch (RejectedExecutionException e) {
            throw new BusinessException(ErrorCode.CAPACITY_EXCEEDED, "async task queue is full, retry later");
        }
        // Saved only after the task was accepted so a rejected submission leaves no orphan.
        store.save(task);
        return task;
    }

    public ProbeTask find(String id) {
        return store.find(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.TASK_NOT_FOUND, "task not found: " + id));
    }

    /**
     * Cooperative cancellation. A PENDING task becomes CANCELLED immediately; a RUNNING
     * task is flagged and its worker publishes CANCELLED after the current wait slice.
     */
    public CancelResult cancel(String id) {
        ProbeTask task = find(id);
        taskMetrics.cancelRequested();
        CancelDisposition disposition = task.requestCancel(clock.instant());
        if (disposition == CancelDisposition.CANCELLED) {
            taskMetrics.cancelled();
            taskMetrics.recordCancelLatency(Duration.ZERO);
        }
        return new CancelResult(task, disposition);
    }

    private void run(ProbeTask task) {
        if (!task.markRunning(clock.instant())) {
            // Cancelled while queued; the cancelling thread already published CANCELLED.
            return;
        }
        try {
            List<ProbeResult> results = batchRunner.run(
                    task.targets(), task.timeoutMs(), task::recordProgress, task.cancellationToken());
            task.complete(results, clock.instant());
        } catch (BusinessException e) {
            log.warn("task {} aborted: {}", task.id(), e.getMessage());
            task.fail(e.getMessage(), clock.instant());
        } catch (RuntimeException e) {
            log.error("task {} failed unexpectedly", task.id(), e);
            task.fail("internal error", clock.instant());
        }
        recordCancellationMetrics(task);
    }

    private void recordCancellationMetrics(ProbeTask task) {
        if (task.status() != TaskStatus.CANCELLED) {
            return;
        }
        taskMetrics.cancelled();
        Instant requestedAt = task.cancelRequestedAt();
        taskMetrics.recordCancelLatency(requestedAt == null
                ? Duration.ZERO
                : Duration.between(requestedAt, clock.instant()));
    }

    public record CancelResult(ProbeTask task, CancelDisposition disposition) {
    }
}
