package io.github.tcpprobe.web.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class HostValidatorTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "example.com",
            "sub.example.com",
            "localhost",
            "a-b.example.com",
            "example.com.",
            "xn--fsq.com",
            "127.0.0.1",
            "0.0.0.0",
            "255.255.255.255",
            "::1",
            "[::1]",
            "2001:db8::1",
            "fe80::1%eth0",
            "[fe80::1%eth0]",
            "::ffff:192.0.2.1"
    })
    void acceptsValidHosts(String host) {
        assertThat(HostValidator.isValid(host)).as(host).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            " example.com",
            "example.com ",
            "-example.com",
            "example-.com",
            "exa_mple.com",
            "exa mple.com",
            "example..com",
            "999.1.1.1",
            "256.0.0.1",
            "1.2.3",
            "1.2.3.4.5",
            "999.999.999",
            "12345",
            ":::",
            "1::2::3",
            "2001:db8::g",
            "1:2:3:4:5:6:7:8:9",
            "[example.com]",
            "[::1",
            "::1]",
            "::1%",
            "host:80"
    })
    void rejectsInvalidHosts(String host) {
        assertThat(HostValidator.isValid(host)).as(host).isFalse();
    }

    @Test
    void rejectsNull() {
        assertThat(HostValidator.isValid(null)).isFalse();
    }

    @Test
    void rejectsOverlongLabel() {
        assertThat(HostValidator.isValid("a".repeat(64) + ".com")).isFalse();
    }

    @Test
    void rejectsOverlongHost() {
        String host = ("a".repeat(63) + ".").repeat(4) + "com";
        assertThat(HostValidator.isValid(host)).isFalse();
    }

    @Test
    void stripsBracketsOnlyForBracketedValues() {
        assertThat(HostValidator.stripBrackets("[::1]")).isEqualTo("::1");
        assertThat(HostValidator.stripBrackets("::1")).isEqualTo("::1");
        assertThat(HostValidator.stripBrackets("[fe80::1%eth0]")).isEqualTo("fe80::1%eth0");
        assertThat(HostValidator.stripBrackets("[]")).isEqualTo("[]");
    }
}
