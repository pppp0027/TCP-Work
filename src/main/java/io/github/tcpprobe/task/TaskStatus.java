package io.github.tcpprobe.task;

/** Lifecycle of an async probe task. */
public enum TaskStatus {

    /** Accepted and queued, not started yet. */
    PENDING,
    /** A worker is executing the batch. */
    RUNNING,
    /** Every target produced a final result (individual probes may still have failed). */
    COMPLETED,
    /** The batch deadline cut some targets short; see ABORTED results. */
    PARTIAL,
    /** The task itself failed (capacity rejection, unexpected error, shutdown). */
    FAILED,
    /** The client cancelled the task; unfinished targets are reported as ABORTED. */
    CANCELLED
}
