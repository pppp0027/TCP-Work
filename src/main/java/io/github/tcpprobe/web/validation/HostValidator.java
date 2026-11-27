package io.github.tcpprobe.web.validation;

/**
 * Syntactic validation for probe targets: RFC 1123 hostnames, IPv4 literals and
 * IPv6 literals (optionally bracketed, optionally with a zone id).
 *
 * <p>Validation never performs a DNS lookup; IPv6 syntax is checked by
 * {@link Ipv6Literal}. Brackets are stripped later by the request normalizer.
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
        String value = host;
        if (value.startsWith("[") || value.endsWith("]")) {
            if (!(value.startsWith("[") && value.endsWith("]"))) {
                return false;
            }
            String inner = value.substring(1, value.length() - 1);
            // Brackets are only meaningful for IPv6 literals, not for hostnames.
            if (inner.indexOf(':') < 0) {
                return false;
            }
            value = inner;
        }
        if (value.matches(IPV4_PATTERN)) {
            return isValidIpv4(value);
        }
        // A digits-and-dots string that is not a valid IPv4 literal is almost certainly a
        // mistyped address (1.2.3, 999.999.999, 1.2.3.4.5); do not fall back to hostname.
        if (value.matches("[0-9.]+")) {
            return false;
        }
        if (value.indexOf(':') >= 0) {
            return Ipv6Literal.isValid(value);
        }
        String hostname = value.endsWith(".") ? value.substring(0, value.length() - 1) : value;
        if (hostname.isEmpty() || hostname.length() > MAX_HOST_LENGTH) {
            return false;
        }
        for (String label : hostname.split("\\.", -1)) {
            if (!label.matches(LABEL_PATTERN) || label.length() > MAX_LABEL_LENGTH) {
                return false;
            }
        }
        return true;
    }

    /** Removes IPv6 brackets; the caller is expected to have validated the host already. */
    public static String stripBrackets(String host) {
        if (host != null && host.length() > 2 && host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    static boolean isValidIpv4(String value) {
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
