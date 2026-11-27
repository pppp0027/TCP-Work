package io.github.tcpprobe.task;

import io.github.tcpprobe.common.error.BusinessException;
import io.github.tcpprobe.common.error.ErrorCode;
import io.github.tcpprobe.config.TaskProperties;
import io.github.tcpprobe.probe.ProbeBatchRunner;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeTarget;
import io.github.tcpprobe.task.store.InMemoryTaskStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TaskServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final ProbeTarget TARGET = new ProbeTarget("example.com", 443);

    private final InMemoryTaskStore store = new InMemoryTaskStore(
            new TaskProperties(Duration.ofMinutes(10), 1000, 4, 10), CLOCK);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final TaskMetrics metrics = new TaskMetrics(registry);

    @Test
    void rejectsSubmissionWhenTaskExecutorIsSaturated() {
        Executor rejecting = command -> {
            throw new TaskRejectedException("saturated");
        };
        TaskService service = new TaskService(store, mock(ProbeBatchRunner.class), rejecting, CLOCK, metrics);

        assertThatThrownBy(() -> service.submit(List.of(TARGET), 1000))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.CAPACITY_EXCEEDED));
        assertThat(store.size()).isZero();
    }

    @Test
    void completesTaskWhenExecutorAccepts() {
        ProbeBatchRunner runner = mock(ProbeBatchRunner.class);
        when(runner.run(anyList(), anyInt(), any(), any()))
                .thenReturn(List.of(ProbeResult.success(TARGET, "127.0.0.1", 0.1, 0.2, 0.3)));
        TaskService service = new TaskService(store, runner, Runnable::run, CLOCK, metrics);

        ProbeTask task = service.submit(List.of(TARGET), 1000);

        assertThat(task.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(task.results()).hasSize(1);
        assertThat(store.find(task.id())).isPresent();
    }

    @Test
    void cancelsPendingTaskImmediately() {
        Executor queued = command -> {
            // Intentionally leave the task queued so it stays PENDING.
        };
        TaskService service = new TaskService(store, mock(ProbeBatchRunner.class), queued, CLOCK, metrics);
        ProbeTask task = service.submit(List.of(TARGET), 1000);
        assertThat(task.status()).isEqualTo(TaskStatus.PENDING);

        TaskService.CancelResult result = service.cancel(task.id());

        assertThat(result.disposition()).isEqualTo(CancelDisposition.CANCELLED);
        assertThat(result.task().status()).isEqualTo(TaskStatus.CANCELLED);
        assertThat(result.task().finishedAt()).isNotNull();
        assertThat(store.find(task.id()).orElseThrow().status()).isEqualTo(TaskStatus.CANCELLED);
        assertThat(registry.get("task.cancel.requests").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("task.cancelled").counter().count()).isEqualTo(1.0);
    }

    @Test
    void cancelsRunningTaskAfterWorkerObservesFlag() throws Exception {
        ExecutorService workers = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ProbeBatchRunner runner = mock(ProbeBatchRunner.class);
        when(runner.run(anyList(), anyInt(), any(), any())).thenAnswer(invocation -> {
            started.countDown();
            release.await(2, TimeUnit.SECONDS);
            return List.of(ProbeResult.aborted(TARGET, "cancelled by client"));
        });
        TaskService service = new TaskService(store, runner, workers, CLOCK, metrics);

        try {
            ProbeTask task = service.submit(List.of(TARGET), 1000);
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

            TaskService.CancelResult result = service.cancel(task.id());
            assertThat(result.disposition()).isEqualTo(CancelDisposition.REQUESTED);
            assertThat(task.status()).isEqualTo(TaskStatus.RUNNING);

            release.countDown();
            awaitFinished(task);
            assertThat(task.status()).isEqualTo(TaskStatus.CANCELLED);
            assertThat(registry.get("task.cancelled").counter().count()).isEqualTo(1.0);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void cancellingTerminalTaskIsIdempotent() {
        ProbeBatchRunner runner = mock(ProbeBatchRunner.class);
        when(runner.run(anyList(), anyInt(), any(), any()))
                .thenReturn(List.of(ProbeResult.success(TARGET, "127.0.0.1", 0.1, 0.2, 0.3)));
        TaskService service = new TaskService(store, runner, Runnable::run, CLOCK, metrics);
        ProbeTask task = service.submit(List.of(TARGET), 1000);
        assertThat(task.status()).isEqualTo(TaskStatus.COMPLETED);

        TaskService.CancelResult result = service.cancel(task.id());

        assertThat(result.disposition()).isEqualTo(CancelDisposition.ALREADY_TERMINAL);
        assertThat(result.task().status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(registry.get("task.cancelled").counter().count()).isZero();
    }

    @Test
    void cancelUnknownTaskReturns404() {
        TaskService service = new TaskService(store, mock(ProbeBatchRunner.class),
                Runnable::run, CLOCK, metrics);

        assertThatThrownBy(() -> service.cancel("missing"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.TASK_NOT_FOUND));
    }

    private static void awaitFinished(ProbeTask task) throws InterruptedException {
        for (int i = 0; i < 100 && task.finishedAt() == null; i++) {
            Thread.sleep(10);
        }
        assertThat(task.finishedAt()).isNotNull();
    }
}
