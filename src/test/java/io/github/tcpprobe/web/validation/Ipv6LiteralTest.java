package io.github.tcpprobe.web.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class Ipv6LiteralTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "::",
            "::1",
            "2001:db8::1",
            "2001:db8:0:0:0:0:0:1",
            "fe80::1",
            "fe80::1%eth0",
            "::ffff:192.0.2.1",
            "1:2:3:4:5:6:192.0.2.1",
            "1:2:3:4:5:6:7::",
            "0:0:0:0:0:0:0:1"
    })
    void acceptsValidLiterals(String value) {
        assertThat(Ipv6Literal.isValid(value)).as(value).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            ":",
            ":::",
            "1::2::3",
            "1:2:3:4:5:6:7",
            "1:2:3:4:5:6:7:8:9",
            "1:2:3:4:5:6:7:8::",
            "2001:db8::g",
            "1:::2",
            "192.0.2.1::",
            "1:2:3:4:5:6:7:192.0.2.1",
            "::ffff:999.0.2.1",
            "::1%",
            "::1%eth0%1",
            "host:80",
            "192.0.2.1"
    })
    void rejectsInvalidLiterals(String value) {
        assertThat(Ipv6Literal.isValid(value)).as(value).isFalse();
    }

    @Test
    void rejectsNull() {
        assertThat(Ipv6Literal.isValid(null)).isFalse();
    }
}
