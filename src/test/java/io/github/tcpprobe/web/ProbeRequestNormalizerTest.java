package io.github.tcpprobe.web;

import io.github.tcpprobe.config.ProbeProperties;
import io.github.tcpprobe.web.dto.ProbeRequest;
import io.github.tcpprobe.web.dto.TargetDto;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProbeRequestNormalizerTest {

    private final ProbeRequestNormalizer normalizer =
            new ProbeRequestNormalizer(ProbeProperties.defaults());

    @Test
    void stripsIpv6BracketsBeforeBuildingTargets() {
        ProbeRequest request = new ProbeRequest(List.of(new TargetDto("[::1]", 443)), null);

        ProbeRequestNormalizer.Normalized normalized = normalizer.normalize(request);

        assertThat(normalized.targets()).hasSize(1);
        assertThat(normalized.targets().get(0).host()).isEqualTo("::1");
        assertThat(normalized.targets().get(0).port()).isEqualTo(443);
        assertThat(normalized.timeoutMs()).isEqualTo(2000);
    }

    @Test
    void keepsBareIpv6LiteralUnchanged() {
        ProbeRequest request = new ProbeRequest(List.of(new TargetDto("2001:db8::1", 80)), 1500);

        ProbeRequestNormalizer.Normalized normalized = normalizer.normalize(request);

        assertThat(normalized.targets().get(0).host()).isEqualTo("2001:db8::1");
        assertThat(normalized.timeoutMs()).isEqualTo(1500);
    }
}
