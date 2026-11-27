package io.github.tcpprobe.task;

import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.github.tcpprobe.probe.model.ProbeTarget;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProbeTaskTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final ProbeTarget TARGET = new ProbeTarget("example.com", 443);

    @Test
    void marksCompletedWhenEveryResultIsFinal() {
        ProbeTask task = runningTask();

        task.complete(List.of(
                ProbeResult.success(TARGET, "127.0.0.1", 0.1, 0.2, 0.3),
                ProbeResult.failure(TARGET, ProbeStatus.REFUSED, "127.0.0.1", 0.1, 0.2, 0.3, "Connection refused")),
                NOW.plusSeconds(1));

        assertThat(task.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(task.completedCount()).isEqualTo(2);
        assertThat(task.finishedAt()).isEqualTo(NOW.plusSeconds(1));
    }

    @Test
    void marksPartialWhenAnyResultWasAborted() {
        ProbeTask task = runningTask();

        task.complete(List.of(
                ProbeResult.success(TARGET, "127.0.0.1", 0.1, 0.2, 0.3),
                ProbeResult.aborted(TARGET, "batch deadline exceeded")),
                NOW.plusSeconds(1));

        assertThat(task.status()).isEqualTo(TaskStatus.PARTIAL);
        assertThat(task.completedCount()).isEqualTo(2);
        assertThat(task.results()).hasSize(2);
    }

    @Test
    void failsTaskWithReason() {
        ProbeTask task = runningTask();

        task.fail("probe executor is saturated", NOW.plusSeconds(1));

        assertThat(task.status()).isEqualTo(TaskStatus.FAILED);
        assertThat(task.error()).isEqualTo("probe executor is saturated");
        assertThat(task.finishedAt()).isEqualTo(NOW.plusSeconds(1));
    }

    @Test
    void cancelsPendingTaskImmediately() {
        ProbeTask task = ProbeTask.pending("task-1", List.of(TARGET), 1000, NOW);

        assertThat(task.requestCancel(NOW.plusSeconds(1))).isEqualTo(CancelDisposition.CANCELLED);

        assertThat(task.status()).isEqualTo(TaskStatus.CANCELLED);
        assertThat(task.isCancellationRequested()).isTrue();
        assertThat(task.finishedAt()).isEqualTo(NOW.plusSeconds(1));
        assertThat(task.startedAt()).isNull();
        // A queued worker that starts after cancellation must not probe.
        assertThat(task.markRunning(NOW.plusSeconds(2))).isFalse();
        assertThat(task.status()).isEqualTo(TaskStatus.CANCELLED);
    }

    @Test
    void requestsCancellationForRunningTask() {
        ProbeTask task = runningTask();

        assertThat(task.requestCancel(NOW.plusSeconds(1))).isEqualTo(CancelDisposition.REQUESTED);

        assertThat(task.status()).isEqualTo(TaskStatus.RUNNING);
        assertThat(task.isCancellationRequested()).isTrue();
        assertThat(task.cancelRequestedAt()).isEqualTo(NOW.plusSeconds(1));
    }

    @Test
    void completeAfterCancellationMarksTaskCancelled() {
        ProbeTask task = runningTask();
        task.requestCancel(NOW.plusSeconds(1));

        task.complete(List.of(ProbeResult.success(TARGET, "127.0.0.1", 0.1, 0.2, 0.3)),
                NOW.plusSeconds(2));

        assertThat(task.status()).isEqualTo(TaskStatus.CANCELLED);
        assertThat(task.finishedAt()).isEqualTo(NOW.plusSeconds(2));
        assertThat(task.results()).hasSize(1);
    }

    @Test
    void cancellingTerminalTaskIsNoOp() {
        ProbeTask task = runningTask();
        task.complete(List.of(ProbeResult.success(TARGET, "127.0.0.1", 0.1, 0.2, 0.3)),
                NOW.plusSeconds(1));

        assertThat(task.requestCancel(NOW.plusSeconds(2))).isEqualTo(CancelDisposition.ALREADY_TERMINAL);

        assertThat(task.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(task.isCancellationRequested()).isFalse();
    }

    private static ProbeTask runningTask() {
        ProbeTask task = ProbeTask.pending("task-1", List.of(TARGET), 1000, NOW);
        assertThat(task.markRunning(NOW)).isTrue();
        return task;
    }
}
