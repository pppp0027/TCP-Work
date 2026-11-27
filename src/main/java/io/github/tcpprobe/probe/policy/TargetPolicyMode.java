package io.github.tcpprobe.probe.policy;

/** How resolved target addresses are filtered before connecting. */
public enum TargetPolicyMode {

    /** No filtering (default; keeps local verification working). */
    OFF,

    /** Reject addresses that match any deny CIDR. */
    DENY,

    /** Allow only addresses that match an allow CIDR. */
    ALLOW
}
