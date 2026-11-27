package io.github.tcpprobe.task;


import java.time.Instant;
import java.util.Optional;

/**
 * Task storage seam. The in-memory implementation is the default; a Redis/Postgres
 * implementation only needs to satisfy this contract.
 */
public interface TaskStore {

    void save(ProbeTask task);

    Optional<ProbeTask> find(String id);

    int size();

    /**
     * Removes tasks that exceeded the retention policy.
     *
     * @return number of removed tasks
     */
    int purgeExpired(Instant now);
}
