package io.github.tcpprobe.web.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Body shared by the synchronous and asynchronous endpoints.
 *
 * <p>The static {@code @Size} is a hard protocol limit; the effective limit is
 * {@code probe.max-batch-size} and is enforced after deserialization.
 */
public record ProbeRequest(
        @NotEmpty(message = "targets must not be empty")
        @Size(max = 500, message = "at most 500 targets per request")
        @Valid
        List<TargetDto> targets,

        @Min(value = 100, message = "timeoutMs must be >= 100")
        @Max(value = 60000, message = "timeoutMs must be <= 60000")
        Integer timeoutMs
) {
}
