package io.github.tcpprobe.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Token bucket settings. The bucket key is {@code X-API-Key} when present,
 * otherwise the client IP address.
 */
@Validated
@ConfigurationProperties(prefix = "ratelimit")
public record RateLimitProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("20") @Min(1) int capacity,
        @DefaultValue("10") @Min(1) int refillTokens,
        @DefaultValue("PT1S") @NotNull Duration refillPeriod,
        @DefaultValue("10000") @Min(1) int maxKeys,
        @DefaultValue("false") boolean trustForwardedFor
) {
}
