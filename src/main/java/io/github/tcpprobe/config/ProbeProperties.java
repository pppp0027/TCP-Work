package io.github.tcpprobe.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Tunables for the TCP probe engine.
 *
 * <p>{@code timeoutMs} on the API is a per-target budget that covers DNS resolution
 * and all connect attempts. {@code batchDeadlineMs} bounds a whole batch so a caller
 * can never hold a worker thread forever.
 */
@Validated
@ConfigurationProperties(prefix = "probe")
public record ProbeProperties(
        @DefaultValue("2000") @Min(100) int defaultTimeoutMs,
        @DefaultValue("10000") @Min(100) @Max(60000) int maxTimeoutMs,
        @DefaultValue("2000") @Min(100) int dnsTimeoutMs,
        @DefaultValue("200") @Min(1) int maxBatchSize,
        @DefaultValue("16") @Min(1) int batchParallelism,
        @DefaultValue("128") @Min(1) int globalMaxConcurrency,
        @DefaultValue("1000") @Min(1) int queueCapacity,
        @DefaultValue("30000") @Min(1000) int batchDeadlineMs,
        @DefaultValue("true") boolean dedupeBatch,
        @DefaultValue("false") boolean singleFlightEnabled
) {

    /** Convenience factory for unit tests and documentation examples. */
    public static ProbeProperties defaults() {
        return new ProbeProperties(2000, 10000, 2000, 200, 16, 128, 1000, 30000, true, false);
    }
}
