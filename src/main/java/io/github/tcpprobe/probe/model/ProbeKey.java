package io.github.tcpprobe.probe.model;

import java.util.Locale;

/**
 * Identity for request coalescing. Hostnames are case-insensitive and a trailing dot
 * is equivalent to no dot; IPv6 literals are left untouched so a zone id
 * (interface name, case-sensitive on some systems) is never altered.
 *
 * <p>{@code timeoutMs} is part of the key because a probe under a 1s budget is not
 * interchangeable with one under a 5s budget.
 */
public record ProbeKey(String host, int port, int timeoutMs) {

    public static ProbeKey of(ProbeTarget target, ProbeOptions options) {
        String host = target.host();
        if (host.indexOf(':') < 0) {
            host = host.toLowerCase(Locale.ROOT);
            if (host.endsWith(".")) {
                host = host.substring(0, host.length() - 1);
            }
        }
        return new ProbeKey(host, target.port(), options.timeoutMs());
    }
}
