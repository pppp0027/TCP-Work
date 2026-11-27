package io.github.tcpprobe.web.dto;

import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.task.ProbeTask;
import io.github.tcpprobe.task.TaskStatus;

import java.time.Instant;
import java.util.List;

/** Polling representation of an async task. */
public record TaskView(
        String taskId,
        TaskStatus status,
        boolean cancelRequested,
        int total,
        int completed,
        int timeoutMs,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        String error,
        List<ProbeResult> results,
        String pollUrl
) {

    public static TaskView from(ProbeTask task, String pollUrl) {
        return new TaskView(
                task.id(),
                task.status(),
                task.isCancellationRequested(),
                task.targets().size(),
                task.completedCount(),
                task.timeoutMs(),
                task.createdAt(),
                task.startedAt(),
                task.finishedAt(),
                task.error(),
                task.results(),
                pollUrl);
    }
}
