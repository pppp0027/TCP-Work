package io.github.tcpprobe.probe.model;

/** A single host/port pair to probe. */
public record ProbeTarget(String host, int port) {

    public ProbeTarget {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be in [1, 65535]");
        }
    }

    @Override
    public String toString() {
        return host + ":" + port;
    }
}
