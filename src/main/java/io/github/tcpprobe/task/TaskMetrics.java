package io.github.tcpprobe.task;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Task-level metrics. Cardinality is fixed: no task ids, targets or client keys are tagged.
 */
@Component
public class TaskMetrics {

    private final Counter cancelRequests;
    private final Counter cancelled;
    private final Timer cancelLatency;

    public TaskMetrics(MeterRegistry registry) {
        this.cancelRequests = Counter.builder("task.cancel.requests")
                .description("Cancellation requests received")
                .register(registry);
        this.cancelled = Counter.builder("task.cancelled")
                .description("Tasks that reached the CANCELLED state")
                .register(registry);
        this.cancelLatency = Timer.builder("task.cancel.latency")
                .description("Time from cancellation request to the CANCELLED state")
                .register(registry);
    }

    public void cancelRequested() {
        cancelRequests.increment();
    }

    public void cancelled() {
        cancelled.increment();
    }

    public void recordCancelLatency(Duration duration) {
        cancelLatency.record(duration.isNegative() ? Duration.ZERO : duration);
    }
}
