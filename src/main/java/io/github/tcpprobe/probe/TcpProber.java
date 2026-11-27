package io.github.tcpprobe.probe;

/** Seam between the orchestration layer and the actual probing implementation. */
public interface TcpProber {

    /**
     * Performs one TCP connectivity check. Implementations must not throw for
     * ordinary network failures; those are reported as a failed {@link ProbeResult}.
     */
    ProbeResult probe(ProbeTarget target, ProbeOptions options);
}
