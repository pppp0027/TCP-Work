package io.github.tcpprobe.probe.policy;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * An IPv4 or IPv6 CIDR block. The network bytes are masked at parse time.
 *
 * <p>Only IP literals are accepted (no hostnames), so parsing configuration never
 * performs a DNS lookup. IPv4-mapped IPv6 addresses are normalized to IPv4 before
 * matching, which prevents a {@code ::ffff:127.0.0.1} bypass of an IPv4 deny list.
 */
public final class Cidr {

    private static final String IPV4 = "\\d{1,3}(\\.\\d{1,3}){3}";
    private static final String IPV6_CHARS = "[0-9a-fA-F:.]+";

    private final byte[] network;
    private final int prefixLength;

    private Cidr(byte[] network, int prefixLength) {
        this.network = network;
        this.prefixLength = prefixLength;
    }

    public static Cidr parse(String value) {
        if (value == null) {
            throw new IllegalArgumentException("CIDR must not be null");
        }
        String trimmed = value.trim();
        int slash = trimmed.indexOf('/');
        if (slash <= 0 || slash == trimmed.length() - 1) {
            throw new IllegalArgumentException("CIDR must be <address>/<prefix>: " + value);
        }
        InetAddress address = parseLiteral(trimmed.substring(0, slash));
        int prefix = parsePrefix(trimmed.substring(slash + 1), value);
        byte[] bytes = address.getAddress();
        int maxPrefix = bytes.length * 8;
        if (prefix > maxPrefix) {
            throw new IllegalArgumentException("prefix " + prefix + " exceeds " + maxPrefix + " for " + value);
        }
        return new Cidr(mask(bytes, prefix), prefix);
    }

    public boolean contains(InetAddress address) {
        byte[] candidate = normalize(address.getAddress());
        if (candidate.length != network.length) {
            return false;
        }
        int fullBytes = prefixLength / 8;
        int remainder = prefixLength % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (candidate[i] != network[i]) {
                return false;
            }
        }
        if (remainder == 0) {
            return true;
        }
        int mask = (0xFF << (8 - remainder)) & 0xFF;
        return (candidate[fullBytes] & mask) == (network[fullBytes] & mask);
    }

    private static InetAddress parseLiteral(String value) {
        if (value.matches(IPV4)) {
            String[] parts = value.split("\\.");
            byte[] bytes = new byte[4];
            for (int i = 0; i < 4; i++) {
                int octet = Integer.parseInt(parts[i]);
                if (octet > 255) {
                    throw new IllegalArgumentException("invalid IPv4 address: " + value);
                }
                bytes[i] = (byte) octet;
            }
            try {
                return InetAddress.getByAddress(bytes);
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("invalid IPv4 address: " + value, e);
            }
        }
        if (value.indexOf(':') >= 0 && value.matches(IPV6_CHARS)) {
            try {
                return InetAddress.getByName(value);
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("invalid IPv6 address: " + value, e);
            }
        }
        throw new IllegalArgumentException("CIDR address must be an IPv4 or IPv6 literal: " + value);
    }

    private static int parsePrefix(String value, String original) {
        if (!value.matches("\\d{1,3}")) {
            throw new IllegalArgumentException("invalid CIDR prefix in " + original);
        }
        return Integer.parseInt(value);
    }

    private static byte[] mask(byte[] bytes, int prefix) {
        byte[] result = bytes.clone();
        int fullBytes = prefix / 8;
        int remainder = prefix % 8;
        int zeroFrom = remainder == 0 ? fullBytes : fullBytes + 1;
        for (int i = zeroFrom; i < result.length; i++) {
            result[i] = 0;
        }
        if (remainder > 0) {
            result[fullBytes] = (byte) (result[fullBytes] & ((0xFF << (8 - remainder)) & 0xFF));
        }
        return result;
    }

    private static byte[] normalize(byte[] bytes) {
        if (bytes.length == 16 && isIpv4Mapped(bytes)) {
            return new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
        }
        return bytes;
    }

    private static boolean isIpv4Mapped(byte[] bytes) {
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF;
    }
}
