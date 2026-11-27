package io.github.tcpprobe.task.store;

import io.github.tcpprobe.config.TaskProperties;
import io.github.tcpprobe.task.ProbeTask;
import io.github.tcpprobe.task.TaskStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded in-memory task store.
 *
 * <p>Retention rules:
 * <ul>
 *   <li>Finished tasks are removed once they are older than {@code task.ttl}.</li>
 *   <li>Unfinished tasks older than {@code 4 * ttl} are considered abandoned and removed.</li>
 *   <li>When {@code task.max-tasks} is reached, the oldest finished tasks are evicted first;
 *       running tasks are never evicted.</li>
 * </ul>
 *
 * Eviction is O(n log n) but only runs when the store is at capacity, which is an
 * explicit trade for a dependency-free implementation.
 */
@Repository
public class InMemoryTaskStore implements TaskStore {

    private static final Logger log = LoggerFactory.getLogger(InMemoryTaskStore.class);

    private final ConcurrentHashMap<String, ProbeTask> tasks = new ConcurrentHashMap<>();
    private final TaskProperties properties;
    private final Clock clock;

    public InMemoryTaskStore(TaskProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public void save(ProbeTask task) {
        tasks.put(task.id(), task);
        evictOverflow();
    }

    @Override
    public Optional<ProbeTask> find(String id) {
        return Optional.ofNullable(tasks.get(id));
    }

    @Override
    public int size() {
        return tasks.size();
    }

    @Override
    public int purgeExpired(Instant now) {
        Instant expiredBefore = now.minus(properties.ttl());
        Instant abandonedBefore = now.minus(properties.ttl().multipliedBy(4));
        AtomicInteger removed = new AtomicInteger();
        tasks.values().removeIf(task -> {
            boolean expired = task.finishedAt() != null && task.finishedAt().isBefore(expiredBefore);
            boolean abandoned = task.finishedAt() == null && task.createdAt().isBefore(abandonedBefore);
            if (expired || abandoned) {
                removed.incrementAndGet();
            }
            return expired || abandoned;
        });
        if (removed.get() > 0) {
            log.debug("purged {} expired tasks, {} remaining", removed.get(), tasks.size());
        }
        return removed.get();
    }

    @Scheduled(fixedDelay = 30_000)
    public void scheduledPurge() {
        purgeExpired(clock.instant());
    }

    private void evictOverflow() {
        int overflow = tasks.size() - properties.maxTasks();
        if (overflow <= 0) {
            return;
        }
        List<ProbeTask> evictable = tasks.values().stream()
                .filter(task -> task.finishedAt() != null)
                .sorted(Comparator.comparing(ProbeTask::finishedAt))
                .limit(overflow)
                .toList();
        evictable.forEach(task -> tasks.remove(task.id()));
        int stillOver = tasks.size() - properties.maxTasks();
        if (stillOver > 0) {
            log.warn("task store is above capacity: {} entries, {} running tasks", tasks.size(), stillOver);
        }
    }
}
