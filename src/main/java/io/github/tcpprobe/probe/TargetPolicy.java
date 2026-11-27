package io.github.tcpprobe.probe;

import io.github.tcpprobe.config.TargetPolicyMode;
import io.github.tcpprobe.config.TargetPolicyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;

/**
 * Applies the configured CIDR policy to <b>resolved</b> addresses.
 *
 * <p>Checking after resolution is what defeats DNS rebinding: the address returned by
 * the resolver is the exact address later used for {@code Socket.connect}, so there is
 * no second lookup between validation and connection.
 */
@Component
public class TargetPolicy {

    private static final Logger log = LoggerFactory.getLogger(TargetPolicy.class);

    private final TargetPolicyMode mode;
    private final List<Cidr> denyCidrs;
    private final List<Cidr> allowCidrs;

    public TargetPolicy(TargetPolicyProperties properties) {
        this.mode = properties.mode();
        this.denyCidrs = parseAll(properties.denyCidrs(), "deny-cidrs");
        this.allowCidrs = parseAll(properties.allowCidrs(), "allow-cidrs");
        if (mode == TargetPolicyMode.DENY && denyCidrs.isEmpty()) {
            log.warn("probe.target-policy.mode=DENY but deny-cidrs is empty; every target is allowed");
        }
        if (mode == TargetPolicyMode.ALLOW && allowCidrs.isEmpty()) {
            log.warn("probe.target-policy.mode=ALLOW but allow-cidrs is empty; every target will be BLOCKED");
        }
    }

    public TargetPolicyMode mode() {
        return mode;
    }

    public boolean isAllowed(InetAddress address) {
        return switch (mode) {
            case OFF -> true;
            case DENY -> denyCidrs.stream().noneMatch(cidr -> cidr.contains(address));
            case ALLOW -> allowCidrs.stream().anyMatch(cidr -> cidr.contains(address));
        };
    }

    /**
     * Keeps only addresses the policy allows. An empty result means every resolved
     * address was rejected; callers must report {@code ProbeStatus.BLOCKED} without
     * opening a socket.
     */
    public List<InetAddress> filter(InetAddress[] addresses) {
        if (mode == TargetPolicyMode.OFF) {
            return Arrays.asList(addresses);
        }
        return Arrays.stream(addresses).filter(this::isAllowed).toList();
    }

    private static List<Cidr> parseAll(List<String> values, String property) {
        return values.stream().map(value -> {
            try {
                return Cidr.parse(value);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "invalid " + property + " entry '" + value + "': " + e.getMessage(), e);
            }
        }).toList();
    }
}
