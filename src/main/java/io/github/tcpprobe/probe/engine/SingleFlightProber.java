package io.github.tcpprobe.probe.engine;

import io.github.tcpprobe.config.ProbeProperties;
import io.github.tcpprobe.probe.model.ProbeKey;
import io.github.tcpprobe.probe.model.ProbeOptions;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.github.tcpprobe.probe.model.ProbeTarget;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Coalesces concurrent probes for the same {@code (host, port, timeout)} into one
 * outbound connection.
 *
 * <p>The first caller becomes the leader and probes <b>synchronously on its own
 * thread</b>; followers wait on the leader's future with a bounded timeout. The real
 * probe must not be submitted back to the shared probe pool: if every worker waited on
 * work queued behind itself, the pool would starve. Followers do occupy a probe thread
 * while waiting, so this saves outbound connections, not threads.
 *
 * <p>Disabled by default; when disabled every call delegates directly and the
 * application behaves exactly as before.
 */
@Component
@Primary
@ConditionalOnProperty(prefix = "probe", name = "single-flight-enabled", havingValue = "true")
public class SingleFlightProber implements TcpProber {

    private static final Logger log = LoggerFactory.getLogger(SingleFlightProber.class);
    private static final long WAIT_MARGIN_MS = 500;

    private final TcpProber delegate;
    private final ProbeProperties properties;
    private final ConcurrentHashMap<ProbeKey, CompletableFuture<ProbeResult>> flights = new ConcurrentHashMap<>();
    private final Counter coalesced;
    private final AtomicInteger activeFlights = new AtomicInteger();

    public SingleFlightProber(@Qualifier("socketTcpProber") TcpProber delegate,
                              ProbeProperties properties,
                              MeterRegistry registry) {
        this.delegate = delegate;
        this.properties = properties;
        this.coalesced = Counter.builder("probe.coalesced")
                .description("Probes that joined an in-flight probe instead of opening a connection")
                .register(registry);
        Gauge.builder("probe.singleflight.active", activeFlights, AtomicInteger::get)
                .description("Probes currently leading a single-flight group")
                .register(registry);
    }

    @Override
    public ProbeResult probe(ProbeTarget target, ProbeOptions options) {
        if (!properties.singleFlightEnabled()) {
            return delegate.probe(target, options);
        }

        ProbeKey key = ProbeKey.of(target, options);
        CompletableFuture<ProbeResult> mine = new CompletableFuture<>();
        CompletableFuture<ProbeResult> existing = flights.putIfAbsent(key, mine);
        if (existing != null) {
            coalesced.increment();
            return awaitJoined(existing, target, options);
        }

        activeFlights.incrementAndGet();
        try {
            ProbeResult result = delegate.probe(target, options);
            mine.complete(result);
            return result;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            flights.remove(key, mine);
            activeFlights.decrementAndGet();
        }
    }

    private ProbeResult awaitJoined(CompletableFuture<ProbeResult> future,
                                    ProbeTarget target, ProbeOptions options) {
        try {
            // The leader is bounded by the same per-target budget; the margin only
            // covers scheduling. A follower never waits forever.
            ProbeResult shared = future.get(options.timeoutMs() + WAIT_MARGIN_MS, TimeUnit.MILLISECONDS);
            return shared.withTarget(target);
        } catch (TimeoutException e) {
            return ProbeResult.aborted(target, "timed out waiting for a shared probe");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeResult.aborted(target, "interrupted while waiting for a shared probe");
        } catch (CancellationException e) {
            return ProbeResult.aborted(target, "shared probe was cancelled");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            log.warn("shared probe for {} failed", target, cause);
            return ProbeResult.failure(target, ProbeStatus.IO_ERROR, null, 0.0, 0.0, 0.0,
                    "shared probe failed: " + cause.getMessage());
        }
    }
}
