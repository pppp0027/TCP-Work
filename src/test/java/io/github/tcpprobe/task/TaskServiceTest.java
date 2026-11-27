package io.github.tcpprobe.task;

import io.github.tcpprobe.common.BusinessException;
import io.github.tcpprobe.common.ErrorCode;
import io.github.tcpprobe.config.TaskProperties;
import io.github.tcpprobe.probe.ProbeBatchRunner;
import io.github.tcpprobe.probe.ProbeResult;
import io.github.tcpprobe.probe.ProbeTarget;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Executor;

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

    @Test
    void rejectsSubmissionWhenTaskExecutorIsSaturated() {
        Executor rejecting = command -> {
            throw new TaskRejectedException("saturated");
        };
        TaskService service = new TaskService(store, mock(ProbeBatchRunner.class), rejecting, CLOCK);

        assertThatThrownBy(() -> service.submit(List.of(TARGET), 1000))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.CAPACITY_EXCEEDED));
        assertThat(store.size()).isZero();
    }

    @Test
    void completesTaskWhenExecutorAccepts() {
        ProbeBatchRunner runner = mock(ProbeBatchRunner.class);
        when(runner.run(anyList(), anyInt(), any()))
                .thenReturn(List.of(ProbeResult.success(TARGET, "127.0.0.1", 0.1, 0.2, 0.3)));
        TaskService service = new TaskService(store, runner, Runnable::run, CLOCK);

        ProbeTask task = service.submit(List.of(TARGET), 1000);

        assertThat(task.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(task.results()).hasSize(1);
        assertThat(store.find(task.id())).isPresent();
    }
}
