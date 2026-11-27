package io.github.tcpprobe.common;

/**
 * Syntactic validation for probe targets.
 *
 * <p>Only hostnames (RFC 1123) and IPv4 literals are accepted. Validation never
 * performs a DNS lookup. IPv6 literals and bracketed forms are rejected by the
 * API layer; hostnames that resolve to AAAA records are still probed normally.
 */
public final class HostValidator {

    private static final int MAX_HOST_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;
    private static final String IPV4_PATTERN = "\\d{1,3}(\\.\\d{1,3}){3}";
    private static final String LABEL_PATTERN = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?";

    private HostValidator() {
    }

    public static boolean isValid(String host) {
        if (host == null || host.isEmpty() || !host.equals(host.trim())) {
            return false;
        }
        if (host.startsWith("[") || host.endsWith("]")) {
            return false;
        }
        if (host.matches(IPV4_PATTERN)) {
            return isValidIpv4(host);
        }
        // A digits-and-dots string that is not a valid IPv4 literal is almost certainly a
        // mistyped address (1.2.3, 999.999.999, 1.2.3.4.5); do not fall back to hostname.
        if (host.matches("[0-9.]+")) {
            return false;
        }
        String value = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        if (value.isEmpty() || value.length() > MAX_HOST_LENGTH) {
            return false;
        }
        for (String label : value.split("\\.", -1)) {
            if (!label.matches(LABEL_PATTERN) || label.length() > MAX_LABEL_LENGTH) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidIpv4(String value) {
        String[] parts = value.split("\\.");
        for (String part : parts) {
            try {
                int octet = Integer.parseInt(part);
                if (octet < 0 || octet > 255) {
                    return false;
                }
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }
}
