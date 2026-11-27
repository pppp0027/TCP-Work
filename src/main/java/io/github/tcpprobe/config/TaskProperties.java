package io.github.tcpprobe.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/** Async task retention and worker pool sizing. */
@Validated
@ConfigurationProperties(prefix = "task")
public record TaskProperties(
        @DefaultValue("PT15M") @NotNull Duration ttl,
        @DefaultValue("10000") @Min(100) int maxTasks,
        @DefaultValue("4") @Min(1) int workerThreads,
        @DefaultValue("200") @Min(1) int queueCapacity
) {
}
