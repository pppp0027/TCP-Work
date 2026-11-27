package io.github.tcpprobe.web;

import io.github.tcpprobe.common.error.BusinessException;
import io.github.tcpprobe.common.error.ErrorCode;
import io.github.tcpprobe.web.validation.HostValidator;
import io.github.tcpprobe.config.ProbeProperties;
import io.github.tcpprobe.probe.model.ProbeTarget;
import io.github.tcpprobe.web.dto.ProbeRequest;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Applies configuration-dependent validation (batch size, timeout bounds) and
 * converts wire DTOs into domain targets. Kept out of controllers so both endpoints
 * behave identically.
 */
@Component
public class ProbeRequestNormalizer {

    private final ProbeProperties properties;

    public ProbeRequestNormalizer(ProbeProperties properties) {
        this.properties = properties;
    }

    public Normalized normalize(ProbeRequest request) {
        if (request.targets().size() > properties.maxBatchSize()) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT,
                    "too many targets: " + request.targets().size() + ", max is " + properties.maxBatchSize());
        }
        int timeoutMs = request.timeoutMs() == null ? properties.defaultTimeoutMs() : request.timeoutMs();
        if (timeoutMs > properties.maxTimeoutMs()) {
            throw new BusinessException(ErrorCode.INVALID_ARGUMENT,
                    "timeoutMs exceeds configured maximum of " + properties.maxTimeoutMs());
        }
        List<ProbeTarget> targets = request.targets().stream()
                .map(dto -> new ProbeTarget(HostValidator.stripBrackets(dto.host()), dto.port()))
                .toList();
        return new Normalized(targets, timeoutMs);
    }

    public record Normalized(List<ProbeTarget> targets, int timeoutMs) {
    }
}
