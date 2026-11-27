package io.github.tcpprobe.probe.engine;

import io.github.tcpprobe.config.ProbeProperties;
import io.github.tcpprobe.probe.metrics.ProbeMetrics;
import io.github.tcpprobe.probe.model.ProbeOptions;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.github.tcpprobe.probe.model.ProbeTarget;
import io.github.tcpprobe.probe.policy.TargetPolicy;
import io.github.tcpprobe.probe.policy.TargetPolicyMode;
import io.github.tcpprobe.probe.policy.TargetPolicyProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SocketTcpProberTest {

    private ExecutorService dnsExecutor;
    private SimpleMeterRegistry meterRegistry;
    private SocketTcpProber prober;

    @BeforeEach
    void setUp() {
        dnsExecutor = Executors.newFixedThreadPool(2);
        meterRegistry = new SimpleMeterRegistry();
        prober = new SocketTcpProber(dnsExecutor, ProbeProperties.defaults(),
                new ProbeMetrics(meterRegistry), new TargetPolicy(TargetPolicyProperties.defaults()));
    }

    @AfterEach
    void tearDown() {
        dnsExecutor.shutdownNow();
    }

    @Test
    void reportsSuccessAgainstOpenPort() throws IOException {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ProbeResult result = prober.probe(
                    new ProbeTarget("127.0.0.1", server.getLocalPort()),
                    ProbeOptions.of(2000, 1000));

            assertThat(result.status()).isEqualTo(ProbeStatus.SUCCESS);
            assertThat(result.reachable()).isTrue();
            assertThat(result.ip()).isEqualTo("127.0.0.1");
            assertThat(result.connectMs()).isGreaterThanOrEqualTo(0.0);
            assertThat(result.totalMs()).isGreaterThanOrEqualTo(result.connectMs());
        }
    }

    @Test
    void reportsRefusedAgainstClosedPort() throws IOException {
        int closedPort;
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = server.getLocalPort();
        }

        ProbeResult result = prober.probe(new ProbeTarget("127.0.0.1", closedPort), ProbeOptions.of(2000, 1000));

        assertThat(result.status()).isEqualTo(ProbeStatus.REFUSED);
        assertThat(result.reachable()).isFalse();
        assertThat(meterRegistry.get("probe.requests").tag("status", "refused").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void reportsDnsFailure() throws Exception {
        SocketTcpProber failingProber = proberWithDnsFailure(
                new ExecutionException(new UnknownHostException("nxdomain")));

        ProbeResult result = failingProber.probe(
                new ProbeTarget("no-such-host.invalid", 443), ProbeOptions.of(3000, 2000));

        assertThat(result.status()).isEqualTo(ProbeStatus.DNS_FAILURE);
        assertThat(result.reachable()).isFalse();
        assertThat(meterRegistry.get("probe.requests").tag("status", "dns_failure").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void reportsDnsTimeout() throws Exception {
        SocketTcpProber failingProber = proberWithDnsFailure(new TimeoutException("dns budget exhausted"));

        ProbeResult result = failingProber.probe(
                new ProbeTarget("slow-resolver.invalid", 443), ProbeOptions.of(3000, 2000));

        assertThat(result.status()).isEqualTo(ProbeStatus.DNS_TIMEOUT);
        assertThat(result.reachable()).isFalse();
    }

    private SocketTcpProber proberWithDnsFailure(Throwable failure) throws Exception {
        ExecutorService dns = mock(ExecutorService.class);
        @SuppressWarnings("unchecked")
        Future<InetAddress[]> future = mock(Future.class);
        when(dns.submit(any(Callable.class))).thenReturn(future);
        when(future.get(anyLong(), any(TimeUnit.class))).thenThrow(failure);
        return new SocketTcpProber(dns, ProbeProperties.defaults(),
                new ProbeMetrics(meterRegistry), new TargetPolicy(TargetPolicyProperties.defaults()));
    }

    @Test
    void reportsBlockedWhenPolicyDeniesEveryAddress() throws IOException {
        TargetPolicy denyLoopback = new TargetPolicy(new TargetPolicyProperties(
                TargetPolicyMode.DENY, List.of("127.0.0.0/8"), List.of()));
        SocketTcpProber deniedProber = new SocketTcpProber(dnsExecutor, ProbeProperties.defaults(),
                new ProbeMetrics(meterRegistry), denyLoopback);

        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ProbeResult result = deniedProber.probe(
                    new ProbeTarget("127.0.0.1", server.getLocalPort()), ProbeOptions.of(2000, 1000));

            assertThat(result.status()).isEqualTo(ProbeStatus.BLOCKED);
            assertThat(result.reachable()).isFalse();
            assertThat(result.connectMs()).isZero();
            assertThat(result.ip()).isEqualTo("127.0.0.1");
            assertThat(result.message()).contains("blocked");
            assertThat(meterRegistry.get("probe.requests").tag("status", "blocked").counter().count())
                    .isEqualTo(1.0);
        }
    }

    @Test
    void skipsBlockedAddressAndProbesAllowedOne() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            InetAddress blocked = InetAddress.getByName("127.0.0.2");
            InetAddress allowed = InetAddress.getByName("127.0.0.1");
            TargetPolicy policy = new TargetPolicy(new TargetPolicyProperties(
                    TargetPolicyMode.DENY, List.of("127.0.0.2/32"), List.of()));
            SocketTcpProber multi = proberWithResolvedAddresses(policy, blocked, allowed);

            ProbeResult result = multi.probe(
                    new ProbeTarget("multi.example.com", server.getLocalPort()), ProbeOptions.of(2000, 1000));

            assertThat(result.status()).isEqualTo(ProbeStatus.SUCCESS);
            assertThat(result.ip()).isEqualTo("127.0.0.1");
        }
    }

    @Test
    void probesIpv6Loopback() throws IOException {
        InetAddress loopback = InetAddress.getByName("::1");
        try (ServerSocket server = new ServerSocket(0, 50, loopback)) {
            ProbeResult result = prober.probe(
                    new ProbeTarget("::1", server.getLocalPort()), ProbeOptions.of(2000, 1000));

            assertThat(result.status()).isEqualTo(ProbeStatus.SUCCESS);
            assertThat(result.reachable()).isTrue();
            assertThat(result.ip()).contains(":");
        }
    }

    private SocketTcpProber proberWithResolvedAddresses(TargetPolicy policy, InetAddress... addresses)
            throws Exception {
        ExecutorService dns = mock(ExecutorService.class);
        @SuppressWarnings("unchecked")
        Future<InetAddress[]> future = mock(Future.class);
        when(dns.submit(any(Callable.class))).thenReturn(future);
        when(future.get(anyLong(), any(TimeUnit.class))).thenReturn(addresses);
        return new SocketTcpProber(dns, ProbeProperties.defaults(), new ProbeMetrics(meterRegistry), policy);
    }
}
