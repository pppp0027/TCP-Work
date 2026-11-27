package io.github.tcpprobe.probe;

import io.github.tcpprobe.config.ProbeProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ProbeBatchRunnerTest {

    private final ExecutorService pool = Executors.newFixedThreadPool(8);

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

        ProbeProperties properties = new ProbeProperties(2000, 10000, 2000, 200, 4, 8, 100, 30000);
        ProbeBatchRunner runner = new ProbeBatchRunner(fakeProber, pool, properties);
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
                ProbeProperties.defaults());

        assertThat(runner.run(List.of(), 1000, null)).isEmpty();
    }
}
