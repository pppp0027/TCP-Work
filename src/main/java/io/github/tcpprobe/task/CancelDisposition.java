package io.github.tcpprobe.task;

/** Result of a cancellation request, used to choose the HTTP response. */
public enum CancelDisposition {

    /** The task was still PENDING and is now CANCELLED. */
    CANCELLED,

    /** The task is RUNNING; the worker will observe the flag and finish as CANCELLED. */
    REQUESTED,

    /** The task already reached a terminal state; the request had no effect. */
    ALREADY_TERMINAL
}
