package io.github.tcpprobe.task;

import io.github.tcpprobe.common.BusinessException;
import io.github.tcpprobe.common.ErrorCode;
import io.github.tcpprobe.probe.ProbeBatchRunner;
import io.github.tcpprobe.probe.ProbeResult;
import io.github.tcpprobe.probe.ProbeTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Accepts async task submissions and runs them on the task worker pool. */
@Service
public class TaskService {

    private static final Logger log = LoggerFactory.getLogger(TaskService.class);

    private final TaskStore store;
    private final ProbeBatchRunner batchRunner;
    private final Executor taskExecutor;
    private final Clock clock;

    public TaskService(TaskStore store,
                       ProbeBatchRunner batchRunner,
                       @Qualifier("probeTaskExecutor") Executor taskExecutor,
                       Clock clock) {
        this.store = store;
        this.batchRunner = batchRunner;
        this.taskExecutor = taskExecutor;
        this.clock = clock;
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

    private void run(ProbeTask task) {
        task.markRunning(clock.instant());
        try {
            List<ProbeResult> results = batchRunner.run(task.targets(), task.timeoutMs(), task::recordProgress);
            task.complete(results, clock.instant());
        } catch (BusinessException e) {
            log.warn("task {} aborted: {}", task.id(), e.getMessage());
            task.fail(e.getMessage(), clock.instant());
        } catch (RuntimeException e) {
            log.error("task {} failed unexpectedly", task.id(), e);
            task.fail("internal error", clock.instant());
        }
    }
}
