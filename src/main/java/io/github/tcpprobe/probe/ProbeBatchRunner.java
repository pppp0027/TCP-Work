package io.github.tcpprobe.probe;

import io.github.tcpprobe.common.BusinessException;
import io.github.tcpprobe.common.ErrorCode;
import io.github.tcpprobe.config.ProbeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Runs a batch of probes with two independent bounds:
 *
 * <ol>
 *   <li><b>Per-request parallelism</b> - a semaphore acquired by the calling thread
 *       before each submission. A single large batch can never occupy every worker.</li>
 *   <li><b>Batch deadline</b> - the whole batch shares one deadline. Probes that have
 *       not concluded by then are cancelled and reported as {@link ProbeStatus#ABORTED},
 *       so an HTTP thread or task worker is never held longer than the deadline.</li>
 * </ol>
 *
 * Results always preserve input order. The listener is invoked once per finalized
 * result and is used by async tasks to update their progress counter.
 */
@Service
public class ProbeBatchRunner {

    private static final Logger log = LoggerFactory.getLogger(ProbeBatchRunner.class);

    private final TcpProber prober;
    private final Executor probeExecutor;
    private final ProbeProperties properties;

    public ProbeBatchRunner(TcpProber prober,
                            @Qualifier("probeExecutor") Executor probeExecutor,
                            ProbeProperties properties) {
        this.prober = prober;
        this.probeExecutor = probeExecutor;
        this.properties = properties;
    }

    public List<ProbeResult> run(List<ProbeTarget> targets, int timeoutMs, Consumer<ProbeResult> listener) {
        if (targets.isEmpty()) {
            return List.of();
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(properties.batchDeadlineMs());
        ProbeOptions options = ProbeOptions.of(timeoutMs, properties.dnsTimeoutMs());
        Semaphore permits = new Semaphore(properties.batchParallelism());

        List<CompletableFuture<ProbeResult>> futures = new ArrayList<>(targets.size());
        int submitted = submit(targets, options, permits, deadline, futures);

        List<ProbeResult> results = new ArrayList<>(targets.size());
        for (int i = 0; i < submitted; i++) {
            ProbeResult result = awaitOne(targets.get(i), futures.get(i), deadline);
            results.add(result);
            notifyListener(listener, result);
        }
        for (int i = submitted; i < targets.size(); i++) {
            ProbeResult result = ProbeResult.aborted(targets.get(i), "batch deadline exceeded before submission");
            results.add(result);
            notifyListener(listener, result);
        }
        return results;
    }

    private int submit(List<ProbeTarget> targets, ProbeOptions options, Semaphore permits,
                       long deadline, List<CompletableFuture<ProbeResult>> futures) {
        for (int i = 0; i < targets.size(); i++) {
            long remainingMs = remainingMillis(deadline);
            if (remainingMs <= 0) {
                return i;
            }
            boolean acquired;
            try {
                acquired = permits.tryAcquire(remainingMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return i;
            }
            if (!acquired) {
                return i;
            }
            ProbeTarget target = targets.get(i);
            try {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        return prober.probe(target, options);
                    } finally {
                        permits.release();
                    }
                }, probeExecutor));
            } catch (RejectedExecutionException e) {
                // ThreadPoolTaskExecutor wraps JDK rejections in TaskRejectedException,
                // which extends RejectedExecutionException.
                permits.release();
                throw new BusinessException(ErrorCode.CAPACITY_EXCEEDED, "probe executor is saturated, retry later");
            }
        }
        return targets.size();
    }

    private ProbeResult awaitOne(ProbeTarget target, CompletableFuture<ProbeResult> future, long deadline) {
        long remainingMs = Math.max(0, remainingMillis(deadline));
        try {
            return future.get(remainingMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return ProbeResult.aborted(target, "batch deadline exceeded");
        } catch (CancellationException e) {
            return ProbeResult.aborted(target, "probe was cancelled");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            log.warn("probe for {} failed unexpectedly", target, cause);
            return ProbeResult.failure(target, ProbeStatus.IO_ERROR, null, 0.0, 0.0, 0.0,
                    "probe failed: " + cause.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return ProbeResult.aborted(target, "interrupted while waiting for probe");
        }
    }

    private static long remainingMillis(long deadline) {
        return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    }

    private static void notifyListener(Consumer<ProbeResult> listener, ProbeResult result) {
        if (listener == null) {
            return;
        }
        try {
            listener.accept(result);
        } catch (RuntimeException e) {
            log.warn("probe result listener failed", e);
        }
    }
}
