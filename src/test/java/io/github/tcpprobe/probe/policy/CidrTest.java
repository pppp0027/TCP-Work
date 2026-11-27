package io.github.tcpprobe.probe.policy;

import org.junit.jupiter.api.Test;

import java.net.Inet6Address;
import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CidrTest {

    @Test
    void matchesIpv4Prefix() throws Exception {
        Cidr cidr = Cidr.parse("10.0.0.0/8");

        assertThat(cidr.contains(InetAddress.getByName("10.1.2.3"))).isTrue();
        assertThat(cidr.contains(InetAddress.getByName("10.255.255.255"))).isTrue();
        assertThat(cidr.contains(InetAddress.getByName("11.0.0.1"))).isFalse();
    }

    @Test
    void masksHostBitsAtParseTime() throws Exception {
        Cidr cidr = Cidr.parse("10.1.2.3/8");

        assertThat(cidr.contains(InetAddress.getByName("10.9.9.9"))).isTrue();
        assertThat(cidr.contains(InetAddress.getByName("11.9.9.9"))).isFalse();
    }

    @Test
    void supportsPrefixBoundaries() throws Exception {
        assertThat(Cidr.parse("0.0.0.0/0").contains(InetAddress.getByName("8.8.8.8"))).isTrue();
        assertThat(Cidr.parse("192.168.1.10/32").contains(InetAddress.getByName("192.168.1.10"))).isTrue();
        assertThat(Cidr.parse("192.168.1.10/32").contains(InetAddress.getByName("192.168.1.11"))).isFalse();
        assertThat(Cidr.parse("192.168.1.0/25").contains(InetAddress.getByName("192.168.1.127"))).isTrue();
        assertThat(Cidr.parse("192.168.1.0/25").contains(InetAddress.getByName("192.168.1.128"))).isFalse();
    }

    @Test
    void matchesIpv6Prefix() throws Exception {
        Cidr cidr = Cidr.parse("2001:db8::/32");

        assertThat(cidr.contains(InetAddress.getByName("2001:db8::1"))).isTrue();
        assertThat(cidr.contains(InetAddress.getByName("2001:db9::1"))).isFalse();
        assertThat(Cidr.parse("fc00::/7").contains(InetAddress.getByName("fd00::1"))).isTrue();
        assertThat(Cidr.parse("::1/128").contains(InetAddress.getByName("::1"))).isTrue();
    }

    @Test
    void matchesMappedIpv6AgainstIpv4Cidr() throws Exception {
        byte[] mapped = new byte[16];
        mapped[10] = (byte) 0xFF;
        mapped[11] = (byte) 0xFF;
        mapped[12] = 127;
        mapped[15] = 1;
        Inet6Address address = Inet6Address.getByAddress(null, mapped, -1);

        assertThat(Cidr.parse("127.0.0.0/8").contains(address)).isTrue();
        assertThat(Cidr.parse("10.0.0.0/8").contains(address)).isFalse();
    }

    @Test
    void rejectsInvalidCidrs() {
        assertThatThrownBy(() -> Cidr.parse(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Cidr.parse("10.0.0.0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Cidr.parse("10.0.0.0/33")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Cidr.parse("300.1.1.1/8")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Cidr.parse("example.com/24")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Cidr.parse("2001:db8::/129")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Cidr.parse("10.0.0.0/abc")).isInstanceOf(IllegalArgumentException.class);
    }
}
