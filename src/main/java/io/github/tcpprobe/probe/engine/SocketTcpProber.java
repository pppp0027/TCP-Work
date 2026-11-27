package io.github.tcpprobe.probe.engine;

import io.github.tcpprobe.config.ProbeProperties;
import io.github.tcpprobe.probe.metrics.ProbeMetrics;
import io.github.tcpprobe.probe.model.ProbeOptions;
import io.github.tcpprobe.probe.model.ProbeResult;
import io.github.tcpprobe.probe.model.ProbeStatus;
import io.github.tcpprobe.probe.model.ProbeTarget;
import io.github.tcpprobe.probe.policy.TargetPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * TCP connectivity check built only on the JDK socket API.
 *
 * <p>Design notes:
 * <ul>
 *   <li>The measured latency is the TCP handshake time (SYN -> SYN/ACK). A successful
 *       {@link Socket#connect} means the peer accepted the connection.</li>
 *   <li>{@link InetAddress#getAllByName} has no timeout parameter, so resolution is
 *       delegated to a dedicated executor and bounded with {@code Future.get(timeout)}.
 *       A timed-out resolution task is cancelled, but a native resolver call may keep
 *       its thread until it returns; that is a documented limitation.</li>
 *   <li>Every resolved address is tried in order until one succeeds, all inside the
 *       same per-target deadline, so multi-A-record hosts do not multiply the budget.</li>
 * </ul>
 */
@Component
public class SocketTcpProber implements TcpProber {

    private static final Logger log = LoggerFactory.getLogger(SocketTcpProber.class);

    private final ExecutorService dnsExecutor;
    private final ProbeProperties properties;
    private final ProbeMetrics metrics;
    private final TargetPolicy targetPolicy;

    public SocketTcpProber(@Qualifier("dnsExecutor") ExecutorService dnsExecutor,
                           ProbeProperties properties,
                           ProbeMetrics metrics,
                           TargetPolicy targetPolicy) {
        this.dnsExecutor = dnsExecutor;
        this.properties = properties;
        this.metrics = metrics;
        this.targetPolicy = targetPolicy;
    }

    @Override
    public ProbeResult probe(ProbeTarget target, ProbeOptions options) {
        long startedAt = System.nanoTime();
        metrics.probeStarted();
        ProbeResult result;
        try {
            result = doProbe(target, options, startedAt);
        } catch (RuntimeException e) {
            log.error("unexpected probe error for {}", target, e);
            result = ProbeResult.failure(target, ProbeStatus.IO_ERROR, null, 0.0, 0.0,
                    elapsedMs(startedAt), "unexpected error: " + e.getMessage());
        } finally {
            metrics.probeFinished();
        }
        metrics.record(result);
        return result;
    }

    private ProbeResult doProbe(ProbeTarget target, ProbeOptions options, long startedAt) {
        long dnsStartedAt = System.nanoTime();
        Future<InetAddress[]> resolution = dnsExecutor.submit(() -> InetAddress.getAllByName(target.host()));
        InetAddress[] addresses;
        try {
            addresses = resolution.get(options.dnsTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            resolution.cancel(true);
            return ProbeResult.failure(target, ProbeStatus.DNS_TIMEOUT, null,
                    elapsedMs(dnsStartedAt), 0.0, elapsedMs(startedAt),
                    "dns resolution timed out after " + options.dnsTimeoutMs() + "ms");
        } catch (InterruptedException e) {
            resolution.cancel(true);
            Thread.currentThread().interrupt();
            return ProbeResult.aborted(target, "interrupted during dns resolution");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return ProbeResult.failure(target, ProbeStatus.DNS_FAILURE, null,
                    elapsedMs(dnsStartedAt), 0.0, elapsedMs(startedAt),
                    "dns resolution failed: " + cause.getMessage());
        }

        double dnsMs = elapsedMs(dnsStartedAt);
        if (addresses == null || addresses.length == 0) {
            return ProbeResult.failure(target, ProbeStatus.DNS_FAILURE, null,
                    dnsMs, 0.0, elapsedMs(startedAt), "dns returned no addresses");
        }

        // Policy is applied to the resolved addresses, not the hostname. The exact
        // InetAddress that passes this filter is the one used for connect(), so there
        // is no DNS-rebinding window between validation and connection.
        List<InetAddress> candidates = targetPolicy.filter(addresses);
        if (candidates.isEmpty()) {
            String blockedIp = addresses[0].getHostAddress();
            return ProbeResult.failure(target, ProbeStatus.BLOCKED, blockedIp,
                    dnsMs, 0.0, elapsedMs(startedAt), "target policy blocked address " + blockedIp);
        }

        long deadline = startedAt + TimeUnit.MILLISECONDS.toNanos(options.timeoutMs());
        ProbeStatus lastStatus = ProbeStatus.TIMEOUT;
        String lastIp = null;
        String lastMessage = "no connection attempt was made";
        double lastConnectMs = 0.0;

        for (InetAddress address : candidates) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) {
                lastStatus = ProbeStatus.TIMEOUT;
                lastMessage = "total budget of " + options.timeoutMs() + "ms exhausted";
                break;
            }
            int attemptTimeoutMs = (int) Math.min(remainingMs, options.timeoutMs());
            long connectStartedAt = System.nanoTime();
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, target.port()), attemptTimeoutMs);
                double connectMs = elapsedMs(connectStartedAt);
                return ProbeResult.success(target, address.getHostAddress(), dnsMs, connectMs, elapsedMs(startedAt));
            } catch (SocketTimeoutException e) {
                lastStatus = ProbeStatus.TIMEOUT;
                lastMessage = "connect timed out after " + attemptTimeoutMs + "ms";
            } catch (ConnectException e) {
                lastStatus = classifyConnectException(e);
                lastMessage = e.getMessage();
            } catch (NoRouteToHostException e) {
                lastStatus = ProbeStatus.UNREACHABLE;
                lastMessage = "no route to host: " + e.getMessage();
            } catch (SocketException e) {
                lastStatus = classifySocketException(e);
                lastMessage = e.getMessage();
            } catch (IOException e) {
                lastStatus = ProbeStatus.IO_ERROR;
                lastMessage = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            lastIp = address.getHostAddress();
            lastConnectMs = elapsedMs(connectStartedAt);
        }

        return ProbeResult.failure(target, lastStatus, lastIp, dnsMs, lastConnectMs,
                elapsedMs(startedAt), lastMessage);
    }

    private static ProbeStatus classifyConnectException(ConnectException e) {
        String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        if (message.contains("refused")) {
            return ProbeStatus.REFUSED;
        }
        if (message.contains("timed out")) {
            return ProbeStatus.TIMEOUT;
        }
        return ProbeStatus.IO_ERROR;
    }

    private static ProbeStatus classifySocketException(SocketException e) {
        String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        if (message.contains("reset")) {
            return ProbeStatus.RESET;
        }
        if (message.contains("unreachable") || message.contains("no route")) {
            return ProbeStatus.UNREACHABLE;
        }
        return ProbeStatus.IO_ERROR;
    }

    private static double elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000.0;
    }
}
