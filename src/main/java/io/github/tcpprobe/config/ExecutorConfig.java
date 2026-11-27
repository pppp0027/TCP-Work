package io.github.tcpprobe.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Clock;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread pools:
 *
 * <ul>
 *   <li>{@code probeExecutor} - bounded, IO-bound workers that perform socket connects.</li>
 *   <li>{@code probeTaskExecutor} - a small pool that executes submitted async task batches.</li>
 *   <li>{@code dnsExecutor} - isolates the un-interruptible JVM DNS lookup behind Future.get(timeout).</li>
 * </ul>
 *
 * The probe pool uses a bounded queue and AbortPolicy on purpose: when the service is
 * saturated we want an immediate 503 instead of an ever-growing queue of doomed probes.
 */
@Configuration
public class ExecutorConfig {

    private static final Logger log = LoggerFactory.getLogger(ExecutorConfig.class);
    private static final int DNS_THREADS = 16;

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean(name = "probeExecutor")
    public ThreadPoolTaskExecutor probeExecutor(ProbeProperties properties) {
        return buildExecutor(
                "probe-",
                properties.globalMaxConcurrency(),
                properties.queueCapacity());
    }

    @Bean(name = "probeTaskExecutor")
    public ThreadPoolTaskExecutor probeTaskExecutor(TaskProperties properties) {
        return buildExecutor(
                "task-",
                properties.workerThreads(),
                properties.queueCapacity());
    }

    @Bean(name = "dnsExecutor", destroyMethod = "shutdownNow")
    public ExecutorService dnsExecutor() {
        return Executors.newFixedThreadPool(DNS_THREADS, namedFactory("dns-"));
    }

    /** Warns at startup when async batches could starve synchronous requests. */
    @Bean
    public ApplicationRunner executorCapacityCheck(ProbeProperties probe, TaskProperties task) {
        return args -> {
            int asyncDemand = task.workerThreads() * probe.batchParallelism();
            if (asyncDemand >= probe.globalMaxConcurrency()) {
                log.warn("task.worker-threads ({}) * probe.batch-parallelism ({}) = {} >= probe.global-max-concurrency ({}); "
                                + "async tasks may starve synchronous probes",
                        task.workerThreads(), probe.batchParallelism(), asyncDemand, probe.globalMaxConcurrency());
            }
        };
    }

    private static ThreadPoolTaskExecutor buildExecutor(String prefix, int threads, int queueCapacity) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix(prefix);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        // Spring initializes the bean (InitializingBean.afterPropertiesSet); calling
        // initialize() here would create the underlying pool twice.
        return executor;
    }

    private static ThreadFactory namedFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
