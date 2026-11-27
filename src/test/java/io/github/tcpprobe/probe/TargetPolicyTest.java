package io.github.tcpprobe.probe;

import io.github.tcpprobe.config.TargetPolicyMode;
import io.github.tcpprobe.config.TargetPolicyProperties;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TargetPolicyTest {

    @Test
    void offAllowsEverything() throws Exception {
        TargetPolicy policy = policy(TargetPolicyMode.OFF, List.of("127.0.0.0/8"), List.of());

        assertThat(policy.isAllowed(InetAddress.getByName("127.0.0.1"))).isTrue();
        assertThat(policy.mode()).isEqualTo(TargetPolicyMode.OFF);
    }

    @Test
    void denyBlocksMatchingAddresses() throws Exception {
        TargetPolicy policy = policy(TargetPolicyMode.DENY,
                List.of("127.0.0.0/8", "10.0.0.0/8", "169.254.0.0/16"), List.of());

        assertThat(policy.isAllowed(InetAddress.getByName("127.0.0.1"))).isFalse();
        assertThat(policy.isAllowed(InetAddress.getByName("10.1.2.3"))).isFalse();
        assertThat(policy.isAllowed(InetAddress.getByName("169.254.169.254"))).isFalse();
        assertThat(policy.isAllowed(InetAddress.getByName("8.8.8.8"))).isTrue();
    }

    @Test
    void allowOnlyPermitsMatchingAddresses() throws Exception {
        TargetPolicy policy = policy(TargetPolicyMode.ALLOW, List.of(), List.of("10.0.0.0/8"));

        assertThat(policy.isAllowed(InetAddress.getByName("10.1.2.3"))).isTrue();
        assertThat(policy.isAllowed(InetAddress.getByName("127.0.0.1"))).isFalse();
    }

    @Test
    void filtersMixedAddresses() throws Exception {
        TargetPolicy policy = policy(TargetPolicyMode.DENY, List.of("127.0.0.2/32"), List.of());
        InetAddress denied = InetAddress.getByName("127.0.0.2");
        InetAddress allowed = InetAddress.getByName("127.0.0.1");

        List<InetAddress> filtered = policy.filter(new InetAddress[]{denied, allowed});

        assertThat(filtered).containsExactly(allowed);
    }

    @Test
    void rejectsInvalidCidrAtConstruction() {
        assertThatThrownBy(() -> policy(TargetPolicyMode.DENY, List.of("not-a-cidr"), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("deny-cidrs");
    }

    private static TargetPolicy policy(TargetPolicyMode mode, List<String> deny, List<String> allow) {
        return new TargetPolicy(new TargetPolicyProperties(mode, deny, allow));
    }
}
