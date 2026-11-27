package io.github.tcpprobe.probe;

import io.github.tcpprobe.common.error.BusinessException;
import io.github.tcpprobe.common.concurrent.CancellationToken;
import io.github.tcpprobe.common.error.ErrorCode;
import io.github.tcpprobe.config.ProbeProperties;
import io.github.tcpprobe.probe.engine.TcpProber;
import io.github.tcpprobe.probe.metrics.ProbeMetrics;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.github.tcpprobe.probe.model.ProbeTarget;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProbeBatchRunnerTest {

    private final ExecutorService pool = Executors.newFixedThreadPool(8);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ProbeMetrics metrics = new ProbeMetrics(registry);

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void preservesInputOrderAndRespectsParallelism() {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        TcpProber fakeProber = (target, options) -> {
            int current = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(current, Math::max);
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inFlight.decrementAndGet();
            }
            return ProbeResult.success(target, "127.0.0.1", 0.1, 25.0, 25.0);
        };

        ProbeProperties properties = properties(4, 30000, true);
        ProbeBatchRunner runner = new ProbeBatchRunner(fakeProber, pool, properties, metrics);
        List<ProbeTarget> targets = IntStream.range(0, 20)
                .mapToObj(i -> new ProbeTarget("host" + i + ".example.com", 443))
                .toList();
        AtomicInteger progressEvents = new AtomicInteger();

        List<ProbeResult> results = runner.run(targets, 1000, ignored -> progressEvents.incrementAndGet());

        assertThat(results).hasSize(20);
        assertThat(results).extracting(ProbeResult::host)
                .containsExactlyElementsOf(targets.stream().map(ProbeTarget::host).toList());
        assertThat(results).allMatch(result -> result.status() == ProbeStatus.SUCCESS);
        assertThat(maxInFlight.get()).isLessThanOrEqualTo(4);
        assertThat(progressEvents.get()).isEqualTo(20);
    }

    @Test
    void returnsEmptyListForEmptyBatch() {
        ProbeBatchRunner runner = new ProbeBatchRunner(
                (target, options) -> {
                    throw new AssertionError("must not be called");
                },
                pool,
                ProbeProperties.defaults(),
                metrics);

        assertThat(runner.run(List.of(), 1000, null)).isEmpty();
    }

    @Test
    void deduplicatesIdenticalTargetsInBatch() {
        AtomicInteger calls = new AtomicInteger();
        TcpProber fakeProber = (target, options) -> {
            calls.incrementAndGet();
            return ProbeResult.success(target, "127.0.0.1", 0.1, 0.2, 0.3);
        };
        ProbeBatchRunner runner = new ProbeBatchRunner(fakeProber, pool, properties(4, 30000, true), metrics);
        ProbeTarget a = new ProbeTarget("example.com", 443);
        ProbeTarget b = new ProbeTarget("example.org", 443);
        List<ProbeTarget> targets = List.of(a, b, a, b, a);
        AtomicInteger progress = new AtomicInteger();

        List<ProbeResult> results = runner.run(targets, 1000, ignored -> progress.incrementAndGet());

        assertThat(calls.get()).isEqualTo(2);
        assertThat(results).hasSize(5);
        assertThat(results).extracting(ProbeResult::host)
                .containsExactly("example.com", "example.org", "example.com", "example.org", "example.com");
        assertThat(progress.get()).isEqualTo(5);
        assertThat(registry.get("probe.deduped").counter().count()).isEqualTo(3.0);
    }

    @Test
    void doesNotDeduplicateWhenDisabled() {
        AtomicInteger calls = new AtomicInteger();
        TcpProber fakeProber = (target, options) -> {
            calls.incrementAndGet();
            return ProbeResult.success(target, "127.0.0.1", 0.1, 0.2, 0.3);
        };
        ProbeBatchRunner runner = new ProbeBatchRunner(fakeProber, pool, properties(4, 30000, false), metrics);
        List<ProbeTarget> targets = List.of(
                new ProbeTarget("example.com", 443),
                new ProbeTarget("example.com", 443));

        List<ProbeResult> results = runner.run(targets, 1000, null);

        assertThat(calls.get()).isEqualTo(2);
        assertThat(results).hasSize(2);
        assertThat(registry.get("probe.deduped").counter().count()).isZero();
    }

    @Test
    void abortsProbesWhenBatchDeadlineExpires() {
        TcpProber slowProber = (target, options) -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ProbeResult.success(target, "127.0.0.1", 0.1, 300.0, 300.0);
        };
        ProbeProperties properties = new ProbeProperties(2000, 10000, 2000, 200, 2, 8, 100, 100, true, false);
        ProbeBatchRunner runner = new ProbeBatchRunner(slowProber, pool, properties, metrics);
        List<ProbeTarget> targets = IntStream.range(0, 4)
                .mapToObj(i -> new ProbeTarget("host" + i + ".example.com", 443))
                .toList();

        long startedAt = System.nanoTime();
        List<ProbeResult> results = runner.run(targets, 1000, null);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;

        assertThat(results).hasSize(4);
        assertThat(results).allMatch(result -> result.status() == ProbeStatus.ABORTED);
        assertThat(elapsedMs).isLessThan(1000);
    }

    @Test
    void abortsEverythingWhenCancelledBeforeStart() {
        CancellationToken cancellation = new CancellationToken();
        cancellation.cancel();
        ProbeBatchRunner runner = new ProbeBatchRunner(
                (target, options) -> {
                    throw new AssertionError("must not be called");
                },
                pool,
                ProbeProperties.defaults(),
                metrics);
        List<ProbeTarget> targets = List.of(
                new ProbeTarget("a.example.com", 443),
                new ProbeTarget("b.example.com", 443));

        List<ProbeResult> results = runner.run(targets, 1000, null, cancellation);

        assertThat(results).hasSize(2);
        assertThat(results).allMatch(result -> result.status() == ProbeStatus.ABORTED);
        assertThat(results).allMatch(result -> result.message().contains("cancelled"));
    }

    @Test
    void abortsRemainingTargetsWhenCancelledDuringRun() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        TcpProber slowProber = (target, options) -> {
            started.countDown();
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ProbeResult.success(target, "127.0.0.1", 0.1, 500.0, 500.0);
        };
        ProbeProperties properties = new ProbeProperties(2000, 10000, 2000, 200, 2, 8, 100, 30000, true, false);
        ProbeBatchRunner runner = new ProbeBatchRunner(slowProber, pool, properties, metrics);
        CancellationToken cancellation = new CancellationToken();
        List<ProbeTarget> targets = IntStream.range(0, 4)
                .mapToObj(i -> new ProbeTarget("host" + i + ".example.com", 443))
                .toList();
        AtomicInteger progress = new AtomicInteger();

        ExecutorService canceller = Executors.newSingleThreadExecutor();
        try {
            canceller.submit(() -> {
                started.await(2, TimeUnit.SECONDS);
                Thread.sleep(50);
                cancellation.cancel();
                return null;
            });

            List<ProbeResult> results = runner.run(
                    targets, 2000, ignored -> progress.incrementAndGet(), cancellation);

            assertThat(results).hasSize(4);
            assertThat(results).allMatch(result -> result.status() == ProbeStatus.ABORTED);
            assertThat(results).allMatch(result -> result.message().contains("cancelled"));
            assertThat(progress.get()).isEqualTo(4);
        } finally {
            canceller.shutdownNow();
        }
    }

    @Test
    void surfacesCapacityExceededWhenExecutorRejects() {
        Executor rejecting = command -> {
            throw new TaskRejectedException("saturated");
        };
        ProbeBatchRunner runner = new ProbeBatchRunner(
                (target, options) -> ProbeResult.success(target, "127.0.0.1", 0.1, 0.1, 0.2),
                rejecting,
                ProbeProperties.defaults(),
                metrics);

        assertThatThrownBy(() -> runner.run(List.of(new ProbeTarget("example.com", 443)), 1000, null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.CAPACITY_EXCEEDED));
    }

    private static ProbeProperties properties(int batchParallelism, int batchDeadlineMs, boolean dedupeBatch) {
        return new ProbeProperties(2000, 10000, 2000, 200, batchParallelism, 8, 100,
                batchDeadlineMs, dedupeBatch, false);
    }
}
