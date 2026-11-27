package io.github.tcpprobe.web.dto;

import io.github.tcpprobe.web.validation.ValidHost;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/** One probe target as it appears on the wire. */
public record TargetDto(
        @NotBlank(message = "host is required")
        @ValidHost
        String host,

        @Min(value = 1, message = "port must be >= 1")
        @Max(value = 65535, message = "port must be <= 65535")
        int port
) {
}
