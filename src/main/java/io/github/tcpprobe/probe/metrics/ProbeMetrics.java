package io.github.tcpprobe.probe.metrics;

import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pre-registers one counter and one timer per status so scrape-time cardinality is
 * fixed and recording a probe costs no meter lookup.
 */
@Component
public class ProbeMetrics {

    private final Map<ProbeStatus, Counter> counters = new EnumMap<>(ProbeStatus.class);
    private final Map<ProbeStatus, Timer> timers = new EnumMap<>(ProbeStatus.class);
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Counter deduped;

    public ProbeMetrics(MeterRegistry registry) {
        for (ProbeStatus status : ProbeStatus.values()) {
            String tag = status.name().toLowerCase();
            counters.put(status, Counter.builder("probe.requests")
                    .description("Number of finished probes by outcome")
                    .tag("status", tag)
                    .register(registry));
            timers.put(status, Timer.builder("probe.duration")
                    .description("Wall-clock duration of a probe by outcome")
                    .tag("status", tag)
                    .register(registry));
        }
        Gauge.builder("probe.inflight", inFlight, AtomicInteger::get)
                .description("Probes currently executing")
                .register(registry);
        this.deduped = Counter.builder("probe.deduped")
                .description("Targets skipped by intra-batch deduplication")
                .register(registry);
    }

    public void recordDeduped(int count) {
        if (count > 0) {
            deduped.increment(count);
        }
    }

    public void probeStarted() {
        inFlight.incrementAndGet();
    }

    public void probeFinished() {
        inFlight.decrementAndGet();
    }

    public void record(ProbeResult result) {
        counters.get(result.status()).increment();
        timers.get(result.status()).record(Duration.ofNanos((long) (result.totalMs() * 1_000_000)));
    }

    int inFlight() {
        return inFlight.get();
    }
}
