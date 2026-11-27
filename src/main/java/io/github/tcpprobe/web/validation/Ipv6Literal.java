package io.github.tcpprobe.web.validation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Syntactic validator for IPv6 literals.
 *
 * <p>This is a pure string parser: it never performs a DNS lookup, which is important
 * because the probe target passes through this validator before resolution. Supports
 * compressed ({@code ::}) forms, an embedded IPv4 tail, and a zone id
 * (for example {@code fe80::1%eth0}). Brackets are handled by {@link HostValidator}.
 */
public final class Ipv6Literal {

    private static final String GROUP = "[0-9a-fA-F]{1,4}";
    private static final String ZONE = "[A-Za-z0-9._-]+";

    private Ipv6Literal() {
    }

    public static boolean isValid(String address) {
        if (address == null || address.isEmpty()) {
            return false;
        }
        String literal = address;
        int percent = address.indexOf('%');
        if (percent >= 0) {
            if (address.indexOf('%', percent + 1) >= 0) {
                return false;
            }
            String zone = address.substring(percent + 1);
            if (!zone.matches(ZONE)) {
                return false;
            }
            literal = address.substring(0, percent);
            if (literal.isEmpty()) {
                return false;
            }
        }
        if (literal.indexOf(':') < 0) {
            return false;
        }

        String[] halves = literal.split("::", -1);
        if (halves.length > 2) {
            return false;
        }
        boolean compressed = halves.length == 2;
        List<String> left = splitGroups(halves[0]);
        List<String> right = compressed ? splitGroups(halves[1]) : List.of();

        List<String> groups = new ArrayList<>(left);
        groups.addAll(right);
        String ipv4Group = null;
        if (compressed) {
            if (!right.isEmpty()) {
                ipv4Group = right.get(right.size() - 1);
            }
        } else if (!left.isEmpty()) {
            ipv4Group = left.get(left.size() - 1);
        }

        int count = 0;
        for (String group : groups) {
            if (group.contains(".")) {
                // An embedded IPv4 tail may only be the final 32 bits and counts as 2 groups.
                if (!group.equals(ipv4Group) || !HostValidator.isValidIpv4(group)) {
                    return false;
                }
                count += 2;
            } else {
                if (!group.matches(GROUP)) {
                    return false;
                }
                count++;
            }
        }
        // "::" must stand for at least one zero group; without it there must be exactly 8.
        return compressed ? count < 8 : count == 8;
    }

    private static List<String> splitGroups(String half) {
        if (half.isEmpty()) {
            return List.of();
        }
        return Arrays.asList(half.split(":", -1));
    }
}
