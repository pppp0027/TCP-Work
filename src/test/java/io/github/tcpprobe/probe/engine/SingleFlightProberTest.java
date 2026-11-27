package io.github.tcpprobe.probe.engine;

import io.github.tcpprobe.config.ProbeProperties;
import io.github.tcpprobe.probe.model.ProbeKey;
import io.github.tcpprobe.probe.model.ProbeOptions;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.github.tcpprobe.probe.model.ProbeTarget;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SingleFlightProberTest {

    private static final ProbeTarget TARGET = new ProbeTarget("example.com", 443);
    private static final ProbeOptions OPTIONS = ProbeOptions.of(1000, 500);

    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void coalescesConcurrentProbesForTheSameTarget() throws Exception {
        CountDownLatch leaderStarted = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        TcpProber delegate = (target, options) -> {
            calls.incrementAndGet();
            leaderStarted.countDown();
            try {
                releaseLeader.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ProbeResult.success(target, "127.0.0.1", 0.1, 0.2, 0.3);
        };
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SingleFlightProber prober = new SingleFlightProber(delegate, properties(true), registry);

        Future<ProbeResult> leader = pool.submit(() -> prober.probe(TARGET, OPTIONS));
        assertThat(leaderStarted.await(2, TimeUnit.SECONDS)).isTrue();
        Future<ProbeResult> follower = pool.submit(() -> prober.probe(TARGET, OPTIONS));
        awaitCoalesced(registry, 1);
        releaseLeader.countDown();

        assertThat(leader.get(2, TimeUnit.SECONDS).status()).isEqualTo(ProbeStatus.SUCCESS);
        assertThat(follower.get(2, TimeUnit.SECONDS).status()).isEqualTo(ProbeStatus.SUCCESS);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(registry.get("probe.coalesced").counter().count()).isEqualTo(1.0);
    }

    @Test
    void doesNotCoalesceDifferentBudgets() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        TcpProber delegate = (target, options) -> {
            calls.incrementAndGet();
            bothStarted.countDown();
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ProbeResult.success(target, "127.0.0.1", 0.1, 0.2, 0.3);
        };
        SingleFlightProber prober = new SingleFlightProber(delegate, properties(true), new SimpleMeterRegistry());

        Future<ProbeResult> shortBudget = pool.submit(() -> prober.probe(TARGET, ProbeOptions.of(500, 500)));
        Future<ProbeResult> longBudget = pool.submit(() -> prober.probe(TARGET, ProbeOptions.of(1000, 1000)));
        assertThat(bothStarted.await(2, TimeUnit.SECONDS)).isTrue();
        release.countDown();

        assertThat(shortBudget.get(2, TimeUnit.SECONDS).status()).isEqualTo(ProbeStatus.SUCCESS);
        assertThat(longBudget.get(2, TimeUnit.SECONDS).status()).isEqualTo(ProbeStatus.SUCCESS);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void delegatesDirectlyWhenDisabled() {
        AtomicInteger calls = new AtomicInteger();
        TcpProber delegate = (target, options) -> {
            calls.incrementAndGet();
            return ProbeResult.success(target, "127.0.0.1", 0.1, 0.2, 0.3);
        };
        SingleFlightProber prober = new SingleFlightProber(delegate, properties(false), new SimpleMeterRegistry());

        prober.probe(TARGET, OPTIONS);
        prober.probe(TARGET, OPTIONS);

        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void followerReceivesIoErrorWhenLeaderFails() throws Exception {
        CountDownLatch leaderStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        TcpProber delegate = (target, options) -> {
            calls.incrementAndGet();
            leaderStarted.countDown();
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("boom");
        };
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SingleFlightProber prober = new SingleFlightProber(delegate, properties(true), registry);

        Future<ProbeResult> leader = pool.submit(() -> prober.probe(TARGET, OPTIONS));
        assertThat(leaderStarted.await(2, TimeUnit.SECONDS)).isTrue();
        Future<ProbeResult> follower = pool.submit(() -> prober.probe(TARGET, OPTIONS));
        awaitCoalesced(registry, 1);
        release.countDown();

        assertThatThrownBy(() -> leader.get(2, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(follower.get(2, TimeUnit.SECONDS).status()).isEqualTo(ProbeStatus.IO_ERROR);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void keysNormalizeHostnamesButNotIpv6ZoneIds() {
        ProbeOptions options = ProbeOptions.of(1000, 500);

        assertThat(ProbeKey.of(new ProbeTarget("Example.COM.", 443), options))
                .isEqualTo(ProbeKey.of(new ProbeTarget("example.com", 443), options));
        assertThat(ProbeKey.of(new ProbeTarget("fe80::1%ETH0", 443), options))
                .isNotEqualTo(ProbeKey.of(new ProbeTarget("fe80::1%eth0", 443), options));
    }

    private static ProbeProperties properties(boolean singleFlightEnabled) {
        return new ProbeProperties(2000, 10000, 2000, 200, 16, 128, 1000, 30000,
                true, singleFlightEnabled);
    }

    private static void awaitCoalesced(SimpleMeterRegistry registry, int expected) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (registry.get("probe.coalesced").counter().count() >= expected) {
                return;
            }
            Thread.sleep(10);
        }
        assertThat(registry.get("probe.coalesced").counter().count()).isGreaterThanOrEqualTo(expected);
    }
}
