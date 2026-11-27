package io.github.tcpprobe.web.dto;

import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;

import java.util.List;

/** Synchronous batch response with a small summary for dashboards and scripts. */
public record BatchProbeResponse(
        int total,
        int success,
        int failed,
        int aborted,
        long elapsedMs,
        List<ProbeResult> results
) {

    public static BatchProbeResponse of(List<ProbeResult> results, long elapsedMs) {
        int success = 0;
        int aborted = 0;
        for (ProbeResult result : results) {
            if (result.status() == ProbeStatus.SUCCESS) {
                success++;
            } else if (result.status() == ProbeStatus.ABORTED) {
                aborted++;
            }
        }
        return new BatchProbeResponse(results.size(), success, results.size() - success - aborted,
                aborted, elapsedMs, results);
    }
}
