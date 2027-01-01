// android/network/src/main/java/ru/relay/app/MetaRoutes.java
// Java / Android API 28-36 / Relay network module
package ru.relay.app;

import java.net.InetAddress;
import java.util.*;

/**
 * Verified Meta/Facebook IP prefixes (AS32934, AS54115, AS63293) and TLS ClientHello SNI parser
 * for scoped Android packet forwarding without full-device 0.0.0.0/0 tunneling.
 */
final class MetaRoutes {
    static final class Prefix {
        final String address;
        final int prefixLength;
        final boolean ipv6;
        final byte[] network;

        Prefix(String address, int prefixLength, boolean ipv6) {
            this.address = address;
            this.prefixLength = prefixLength;
            this.ipv6 = ipv6;
            this.network = parseLiteral(address, ipv6);
        }

        boolean matches(byte[] ip) {
            if (ip == null || ip.length != network.length) return false;
            int fullBytes = prefixLength >>> 3;
            for (int i = 0; i < fullBytes; i++) {
                if (ip[i] != network[i]) return false;
            }
            int remBits = prefixLength & 7;
            if (remBits != 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (ip[fullBytes] & mask) == (network[fullBytes] & mask);
            }
            return true;
        }
    }

    // Collapsed RIR-verified Meta Platforms IPv4 blocks (AS32934 + AS54115 + AS63293).
    static final Prefix[] IPV4 = {
        new Prefix("31.13.24.0", 21, false),
        new Prefix("31.13.64.0", 18, false),
        new Prefix("45.64.40.0", 22, false),
        new Prefix("57.141.0.0", 16, false),
        new Prefix("57.142.0.0", 15, false),
        new Prefix("57.144.0.0", 14, false),
        new Prefix("57.148.0.0", 15, false),
        new Prefix("66.220.144.0", 20, false),
        new Prefix("69.63.176.0", 20, false),
        new Prefix("69.171.224.0", 19, false),
        new Prefix("74.119.76.0", 22, false),
        new Prefix("102.132.96.0", 19, false),
        new Prefix("102.221.188.0", 22, false),
        new Prefix("103.4.96.0", 22, false),
        new Prefix("129.134.0.0", 16, false),
        new Prefix("157.240.0.0", 16, false),
        new Prefix("163.70.128.0", 17, false),
        new Prefix("163.77.128.0", 17, false),
        new Prefix("163.114.128.0", 20, false),
        new Prefix("173.252.64.0", 18, false),
        new Prefix("179.60.192.0", 22, false),
        new Prefix("185.60.216.0", 22, false),
        new Prefix("185.89.216.0", 22, false),
        new Prefix("199.201.64.0", 22, false),
        new Prefix("204.15.20.0", 22, false),
    };

    // Collapsed RIR-verified Meta Platforms IPv6 blocks.
    static final Prefix[] IPV6 = {
        new Prefix("2620:0:1c00::", 40, true),
        new Prefix("2620:10d:c090::", 44, true),
        new Prefix("2a03:2880::", 29, true),
        new Prefix("2c0f:ef78::", 32, true),
    };

    private static final Set<String> META_PACKAGES = new HashSet<>(Arrays.asList(
        "com.facebook.katana",
        "com.facebook.orca",
        "com.facebook.lite",
        "com.facebook.mlite",
        "com.facebook.pages.app",
        "com.facebook.talk",
        "com.facebook.work",
        "com.facebook.workchat",
        "com.facebook.services",
        "com.facebook.system",
        "com.facebook.appmanager"
    ));

    private static final Set<String> META_DOMAINS = new HashSet<>(Arrays.asList(
        "facebook.com", "messenger.com", "fbcdn.net", "fbsbx.com", "fb.com", "fb.me",
        "facebook.net", "meta.com", "m.me", "tfbnw.net", "workplace.com", "accountkit.com"));

    static boolean isMetaDomain(String host) {
        while (!META_DOMAINS.contains(host)) {
            int dot = host.indexOf('.');
            if (dot < 0) return false;
            host = host.substring(dot + 1);
        }
        return true;
    }

    static boolean isMetaPackage(String pkg) {
        return pkg != null && META_PACKAGES.contains(pkg);
    }

    static boolean contains(InetAddress addr) {
        if (addr == null) return false;
        return contains(addr.getAddress());
    }

    static boolean contains(byte[] ip) {
        if (ip == null) return false;
        Prefix[] list = ip.length == 4 ? IPV4 : ip.length == 16 ? IPV6 : null;
        if (list == null) return false;
        for (Prefix p : list) {
            if (p.matches(ip)) return true;
        }
        return false;
    }

    /**
     * Parse TLS ClientHello SNI from the first record in {@code buf[0..len)}.
     * Returns null if not a TLS ClientHello, incomplete, or no valid public hostname is present.
     */
    static String extractTlsSni(byte[] buf, int len) {
        if (buf == null || len < 43) return null;
        if ((buf[0] & 0xFF) != 0x16 || (buf[1] & 0xFF) != 0x03) return null;
        int recLen = ((buf[3] & 0xFF) << 8) | (buf[4] & 0xFF);
        int recEnd = Math.min(len, 5 + recLen);
        if (recEnd < 9 || (buf[5] & 0xFF) != 0x01) return null;
        int hsLen = ((buf[6] & 0xFF) << 16) | ((buf[7] & 0xFF) << 8) | (buf[8] & 0xFF);
        int end = Math.min(recEnd, 9 + hsLen);
        int pos = 9 + 2 + 32; // client_version(2) + random(32)
        if (pos >= end) return null;
        int sidLen = buf[pos] & 0xFF;
        pos += 1 + sidLen;
        if (pos + 2 > end) return null;
        int csLen = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
        pos += 2 + csLen;
        if (pos >= end) return null;
        int compLen = buf[pos] & 0xFF;
        pos += 1 + compLen;
        if (pos + 2 > end) return null;
        int extTotal = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
        pos += 2;
        int extEnd = Math.min(end, pos + extTotal);
        while (pos + 4 <= extEnd) {
            int extType = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
            int extLen = ((buf[pos + 2] & 0xFF) << 8) | (buf[pos + 3] & 0xFF);
            pos += 4;
            if (pos + extLen > extEnd) return null;
            if (extType == 0 && extLen >= 5) {
                int listLen = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
                int listEnd = Math.min(pos + extLen, pos + 2 + listLen);
                int p = pos + 2;
                while (p + 3 <= listEnd) {
                    int nameType = buf[p] & 0xFF;
                    int nameLen = ((buf[p + 1] & 0xFF) << 8) | (buf[p + 2] & 0xFF);
                    p += 3;
                    if (p + nameLen > listEnd) return null;
                    if (nameType == 0 && nameLen > 0 && nameLen <= 253) {
                        String host = new String(buf, p, nameLen, java.nio.charset.StandardCharsets.US_ASCII)
                                .toLowerCase(Locale.ROOT);
                        return isValidPublicSni(host) ? host : null;
                    }
                    p += nameLen;
                }
            }
            pos += extLen;
        }
        return null;
    }

    /** Returns expected TLS record total length (5 + recLen) if buf starts with TLS handshake, else -1. */
    static int tlsRecordLength(byte[] buf, int len) {
        if (buf == null || len < 5) return -1;
        if ((buf[0] & 0xFF) != 0x16 || (buf[1] & 0xFF) != 0x03) return -1;
        int recLen = ((buf[3] & 0xFF) << 8) | (buf[4] & 0xFF);
        if (recLen < 4 || recLen > 16384) return -1;
        return 5 + recLen;
    }

    static boolean isValidPublicSni(String host) {
        if (host == null || host.isEmpty() || host.length() > 253) return false;
        if (host.startsWith(".") || host.endsWith(".") || host.startsWith("-") || host.endsWith("-")) return false;
        int dot = host.lastIndexOf('.');
        if (dot <= 0 || dot == host.length() - 1) return false;
        boolean allDigitsAndDots = true;
        int labelLen = 0;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '.') {
                if (labelLen == 0 || labelLen > 63) return false;
                labelLen = 0;
                continue;
            }
            boolean digit = c >= '0' && c <= '9';
            boolean letter = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
            if (!digit && !letter && c != '-') return false;
            if (!digit) allDigitsAndDots = false;
            labelLen++;
        }
        if (labelLen == 0 || labelLen > 63 || allDigitsAndDots) return false;
        String tld = host.substring(dot + 1);
        return !tld.equals("local") && !tld.equals("localhost") && !tld.equals("lan") && !tld.equals("arpa");
    }

    private static byte[] parseLiteral(String text, boolean ipv6) {
        try {
            byte[] raw = InetAddress.getByName(text).getAddress();
            if ((ipv6 && raw.length == 16) || (!ipv6 && raw.length == 4)) return raw;
        } catch (Exception ignored) {}
        throw new IllegalArgumentException("Invalid prefix literal: " + text);
    }
}
