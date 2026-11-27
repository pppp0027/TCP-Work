package io.github.tcpprobe.probe;

import io.github.tcpprobe.common.error.BusinessException;
import io.github.tcpprobe.common.concurrent.CancellationToken;
import io.github.tcpprobe.common.error.ErrorCode;
import io.github.tcpprobe.config.ProbeProperties;
import io.github.tcpprobe.probe.engine.TcpProber;
import io.github.tcpprobe.probe.metrics.ProbeMetrics;
import io.github.tcpprobe.probe.model.ProbeKey;
import io.github.tcpprobe.probe.model.ProbeOptions;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.github.tcpprobe.probe.model.ProbeTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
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
 * <p>Identical targets inside one batch are probed once and the result is copied to
 * every input position ({@code probe.dedupe-batch}, enabled by default). The copy keeps
 * each input's original host spelling. If dedupe is disabled the batch behaves exactly
 * as before.
 *
 * <p>Cancellation is cooperative. Time is waited in short slices so a cancellation
 * request is observed within {@link #CANCELLATION_POLL_MILLIS} even while a future is
 * still running. Completed probes keep their real result; unfinished probes are
 * reported as {@code ABORTED} with a "cancelled by client" message.
 *
 * <p>Results always preserve input order. The listener is invoked once per input target
 * (duplicates included) and is used by async tasks to update their progress counter.
 */
@Service
public class ProbeBatchRunner {

    private static final Logger log = LoggerFactory.getLogger(ProbeBatchRunner.class);

    /** Upper bound on how long a waiter blocks before re-checking cancellation. */
    static final long CANCELLATION_POLL_MILLIS = 100;

    private final TcpProber prober;
    private final Executor probeExecutor;
    private final ProbeProperties properties;
    private final ProbeMetrics metrics;

    public ProbeBatchRunner(TcpProber prober,
                            @Qualifier("probeExecutor") Executor probeExecutor,
                            ProbeProperties properties,
                            ProbeMetrics metrics) {
        this.prober = prober;
        this.probeExecutor = probeExecutor;
        this.properties = properties;
        this.metrics = metrics;
    }

    public List<ProbeResult> run(List<ProbeTarget> targets, int timeoutMs, Consumer<ProbeResult> listener) {
        return run(targets, timeoutMs, listener, new CancellationToken());
    }

    public List<ProbeResult> run(List<ProbeTarget> targets, int timeoutMs,
                                 Consumer<ProbeResult> listener, CancellationToken cancellation) {
        if (targets.isEmpty()) {
            return List.of();
        }
        if (properties.dedupeBatch()) {
            return runDeduplicated(targets, timeoutMs, listener, cancellation);
        }
        return runUnique(targets, timeoutMs, listener, cancellation);
    }

    /**
     * Removes duplicate targets before probing, then maps each unique result back to
     * every input position. Listener events are expanded to one per input target so
     * task progress remains a count of input targets, not unique probes.
     */
    private List<ProbeResult> runDeduplicated(List<ProbeTarget> targets, int timeoutMs,
                                              Consumer<ProbeResult> listener,
                                              CancellationToken cancellation) {
        ProbeOptions options = ProbeOptions.of(timeoutMs, properties.dnsTimeoutMs());
        Map<ProbeKey, Integer> indexByKey = new LinkedHashMap<>();
        List<ProbeTarget> uniqueTargets = new ArrayList<>();
        List<List<ProbeTarget>> inputsByUnique = new ArrayList<>();
        int[] uniqueIndexForInput = new int[targets.size()];

        for (int i = 0; i < targets.size(); i++) {
            ProbeTarget target = targets.get(i);
            ProbeKey key = ProbeKey.of(target, options);
            Integer uniqueIndex = indexByKey.get(key);
            if (uniqueIndex == null) {
                uniqueIndex = uniqueTargets.size();
                indexByKey.put(key, uniqueIndex);
                uniqueTargets.add(target);
                inputsByUnique.add(new ArrayList<>());
            }
            inputsByUnique.get(uniqueIndex).add(target);
            uniqueIndexForInput[i] = uniqueIndex;
        }
        metrics.recordDeduped(targets.size() - uniqueTargets.size());

        AtomicInteger listenerCursor = new AtomicInteger();
        Consumer<ProbeResult> uniqueListener = listener == null ? null : result -> {
            int index = listenerCursor.getAndIncrement();
            for (ProbeTarget input : inputsByUnique.get(index)) {
                listener.accept(result.withTarget(input));
            }
        };

        List<ProbeResult> uniqueResults = runUnique(uniqueTargets, timeoutMs, uniqueListener, cancellation);
        List<ProbeResult> results = new ArrayList<>(targets.size());
        for (int i = 0; i < targets.size(); i++) {
            results.add(uniqueResults.get(uniqueIndexForInput[i]).withTarget(targets.get(i)));
        }
        return results;
    }

    private List<ProbeResult> runUnique(List<ProbeTarget> targets, int timeoutMs,
                                        Consumer<ProbeResult> listener, CancellationToken cancellation) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(properties.batchDeadlineMs());
        ProbeOptions options = ProbeOptions.of(timeoutMs, properties.dnsTimeoutMs());
        Semaphore permits = new Semaphore(properties.batchParallelism());

        List<CompletableFuture<ProbeResult>> futures = new ArrayList<>(targets.size());
        int submitted = submit(targets, options, permits, deadline, futures, cancellation);

        List<ProbeResult> results = new ArrayList<>(targets.size());
        for (int i = 0; i < submitted; i++) {
            ProbeResult result = awaitOne(targets.get(i), futures.get(i), deadline, cancellation);
            results.add(result);
            notifyListener(listener, result);
        }

        String skippedReason = skippedReason(cancellation);
        for (int i = submitted; i < targets.size(); i++) {
            ProbeResult result = ProbeResult.aborted(targets.get(i), skippedReason);
            results.add(result);
            notifyListener(listener, result);
        }
        return results;
    }

    private int submit(List<ProbeTarget> targets, ProbeOptions options, Semaphore permits,
                       long deadline, List<CompletableFuture<ProbeResult>> futures,
                       CancellationToken cancellation) {
        for (int i = 0; i < targets.size(); i++) {
            if (cancellation.isCancelled()) {
                return i;
            }
            if (!acquirePermit(permits, deadline, cancellation)) {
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

    /**
     * Acquires a permit in bounded slices so cancellation and the batch deadline are
     * observed even while the batch is blocked on backpressure.
     */
    private static boolean acquirePermit(Semaphore permits, long deadline, CancellationToken cancellation) {
        while (true) {
            if (cancellation.isCancelled()) {
                return false;
            }
            long remainingMs = remainingMillis(deadline);
            if (remainingMs <= 0) {
                return false;
            }
            try {
                if (permits.tryAcquire(Math.min(remainingMs, CANCELLATION_POLL_MILLIS), TimeUnit.MILLISECONDS)) {
                    return true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private ProbeResult awaitOne(ProbeTarget target, CompletableFuture<ProbeResult> future,
                                 long deadline, CancellationToken cancellation) {
        while (true) {
            long remainingMs = remainingMillis(deadline);
            long sliceMs = Math.max(0, Math.min(remainingMs, CANCELLATION_POLL_MILLIS));
            try {
                // If the future already completed, this returns the real result even when
                // cancellation was requested a moment ago; completed work is not discarded.
                return future.get(sliceMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (cancellation.isCancelled()) {
                    future.cancel(true);
                    return ProbeResult.aborted(target, "cancelled by client");
                }
                if (remainingMs <= 0) {
                    future.cancel(true);
                    return ProbeResult.aborted(target, "batch deadline exceeded");
                }
                // Slice expired; loop to re-check cancellation and the deadline.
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
    }

    private static String skippedReason(CancellationToken cancellation) {
        if (cancellation.isCancelled()) {
            return "cancelled by client";
        }
        if (Thread.currentThread().isInterrupted()) {
            return "interrupted while submitting probes";
        }
        return "batch deadline exceeded before submission";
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
