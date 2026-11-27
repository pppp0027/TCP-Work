package io.github.tcpprobe.probe.model;

/**
 * Per-probe budgets.
 *
 * @param timeoutMs    total budget for one target, covering DNS and every connect attempt
 * @param dnsTimeoutMs upper bound for name resolution, always {@code <= timeoutMs}
 */
public record ProbeOptions(int timeoutMs, int dnsTimeoutMs) {

    public static ProbeOptions of(int timeoutMs, int configuredDnsTimeoutMs) {
        return new ProbeOptions(timeoutMs, Math.max(1, Math.min(timeoutMs, configuredDnsTimeoutMs)));
    }
}
