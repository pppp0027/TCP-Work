package io.github.tcpprobe.probe.policy;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

/**
 * SSRF / DNS-rebinding guard configuration.
 *
 * <p>The default mode is {@code OFF} so a fresh clone can probe loopback targets.
 * The shipped deny list is applied as soon as {@code mode=DENY} is enabled.
 */
@ConfigurationProperties(prefix = "probe.target-policy")
public record TargetPolicyProperties(
        @DefaultValue("OFF") TargetPolicyMode mode,
        List<String> denyCidrs,
        List<String> allowCidrs
) {

    public TargetPolicyProperties {
        denyCidrs = denyCidrs == null ? List.of() : List.copyOf(denyCidrs);
        allowCidrs = allowCidrs == null ? List.of() : List.copyOf(allowCidrs);
    }

    public static TargetPolicyProperties defaults() {
        return new TargetPolicyProperties(TargetPolicyMode.OFF, List.of(), List.of());
    }
}
