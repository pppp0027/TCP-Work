package io.github.tcpprobe.task.store;

import io.github.tcpprobe.config.TaskProperties;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.task.ProbeTask;
import io.github.tcpprobe.probe.model.ProbeTarget;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryTaskStoreTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final ProbeTarget TARGET = new ProbeTarget("example.com", 443);

    @Test
    void removesFinishedTasksAfterTtl() {
        InMemoryTaskStore store = new InMemoryTaskStore(
                new TaskProperties(Duration.ofMinutes(10), 1000, 4, 10),
                Clock.fixed(NOW, ZoneOffset.UTC));
        ProbeTask task = completedTask("task-1", NOW);
        store.save(task);

        assertThat(store.purgeExpired(NOW.plus(Duration.ofMinutes(9)))).isZero();
        assertThat(store.find("task-1")).isPresent();

        assertThat(store.purgeExpired(NOW.plus(Duration.ofMinutes(11)))).isEqualTo(1);
        assertThat(store.find("task-1")).isEmpty();
    }

    @Test
    void keepsRunningTasksUntilAbandoned() {
        InMemoryTaskStore store = new InMemoryTaskStore(
                new TaskProperties(Duration.ofMinutes(10), 1000, 4, 10),
                Clock.fixed(NOW, ZoneOffset.UTC));
        ProbeTask running = ProbeTask.pending("running", List.of(TARGET), 1000, NOW);
        running.markRunning(NOW);
        store.save(running);

        store.purgeExpired(NOW.plus(Duration.ofMinutes(39)));
        assertThat(store.find("running")).isPresent();

        store.purgeExpired(NOW.plus(Duration.ofMinutes(41)));
        assertThat(store.find("running")).isEmpty();
    }

    @Test
    void evictsOldestFinishedTaskAtCapacity() {
        InMemoryTaskStore store = new InMemoryTaskStore(
                new TaskProperties(Duration.ofMinutes(10), 2, 4, 10),
                Clock.fixed(NOW, ZoneOffset.UTC));
        store.save(completedTask("oldest", NOW));
        store.save(completedTask("middle", NOW.plusSeconds(1)));
        store.save(completedTask("newest", NOW.plusSeconds(2)));

        assertThat(store.size()).isEqualTo(2);
        assertThat(store.find("oldest")).isEmpty();
        assertThat(store.find("middle")).isPresent();
        assertThat(store.find("newest")).isPresent();
    }

    private static ProbeTask completedTask(String id, Instant finishedAt) {
        ProbeTask task = ProbeTask.pending(id, List.of(TARGET), 1000, finishedAt.minusSeconds(10));
        task.markRunning(finishedAt.minusSeconds(1));
        task.complete(List.of(ProbeResult.success(TARGET, "127.0.0.1", 0.1, 0.2, 0.3)), finishedAt);
        return task;
    }
}
