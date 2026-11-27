package io.github.tcpprobe.probe.model;

/**
 * Outcome of one TCP probe. {@code SUCCESS} means the three-way handshake completed;
 * every other value identifies a distinct failure mode so callers can act on it.
 */
public enum ProbeStatus {

    /** TCP handshake completed before the deadline. */
    SUCCESS,
    /** Connect or total budget expired without an answer. */
    TIMEOUT,
    /** Host answered with RST: the host is reachable but nothing listens on the port. */
    REFUSED,
    /** No route / network unreachable (often an ICMP unreachable or local routing failure). */
    UNREACHABLE,
    /** Connection reset after the handshake started. */
    RESET,
    /** Name resolution failed (NXDOMAIN, SERVFAIL, ...). */
    DNS_FAILURE,
    /** Name resolution did not finish inside the DNS budget. */
    DNS_TIMEOUT,
    /** Any other socket I/O error. */
    IO_ERROR,
    /** The target policy rejected every resolved address; no packet was sent. */
    BLOCKED,
    /** The batch deadline or an interrupt stopped this probe before it concluded. */
    ABORTED
}
