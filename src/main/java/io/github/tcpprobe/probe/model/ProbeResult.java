package io.github.tcpprobe.probe.model;

/**
 * Immutable outcome of a single probe.
 *
 * <p>{@code dnsMs} and {@code connectMs} are reported separately so a slow resolver
 * is distinguishable from a slow network path. {@code totalMs} is the whole budget
 * spend for this target. All durations are milliseconds rounded to 2 decimals.
 */
public record ProbeResult(
        String host,
        int port,
        ProbeStatus status,
        boolean reachable,
        String ip,
        double dnsMs,
        double connectMs,
        double totalMs,
        String message
) {

    public static ProbeResult success(ProbeTarget target, String ip, double dnsMs, double connectMs, double totalMs) {
        return new ProbeResult(target.host(), target.port(), ProbeStatus.SUCCESS, true, ip,
                round(dnsMs), round(connectMs), round(totalMs), null);
    }

    public static ProbeResult failure(ProbeTarget target, ProbeStatus status, String ip,
                                      double dnsMs, double connectMs, double totalMs, String message) {
        return new ProbeResult(target.host(), target.port(), status, false, ip,
                round(dnsMs), round(connectMs), round(totalMs), truncate(message));
    }

    public static ProbeResult aborted(ProbeTarget target, String message) {
        return new ProbeResult(target.host(), target.port(), ProbeStatus.ABORTED, false, null,
                0.0, 0.0, 0.0, truncate(message));
    }

    /**
     * Returns this result attributed to another input target. Used when duplicate
     * targets share one probe so every response entry keeps its original host/port.
     */
    public ProbeResult withTarget(ProbeTarget target) {
        if (target.host().equals(host) && target.port() == port) {
            return this;
        }
        return new ProbeResult(target.host(), target.port(), status, reachable, ip,
                dnsMs, connectMs, totalMs, message);
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static String truncate(String message) {
        if (message == null || message.length() <= 200) {
            return message;
        }
        return message.substring(0, 200);
    }
}
