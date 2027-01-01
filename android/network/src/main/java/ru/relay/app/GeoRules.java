package ru.relay.app;

import java.io.*;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.*;
import java.util.regex.Pattern;

/** Read-only, shared across settings edits. Format produced by routing/compile_geo.py. */
final class GeoRules {
    private final byte[] ipv4, ipv6;
    private final Set<String> suffixes = new HashSet<>(), exact = new HashSet<>();
    private final List<Pattern> patterns = new ArrayList<>();
    private static final Pattern IP = Pattern.compile(
            "(?:[0-9]{1,3}\\.){3}[0-9]{1,3}|[0-9a-f]*:[0-9a-f:.]+");

    GeoRules(InputStream source) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(source));
        if (in.readInt() != 0x524c5931) throw new IOException("Unknown routing index");
        ipv4 = readRanges(in, 4);
        ipv6 = readRanges(in, 16);
        int count = in.readInt();
        if (count < 1 || count > 100000) throw new IOException("Invalid GeoSite count");
        for (int i = 0; i < count; i++) {
            int type = in.readUnsignedByte();
            String name = in.readUTF();
            switch (type) {
                case 1 -> patterns.add(Pattern.compile(name));
                case 2 -> suffixes.add(name);
                case 3 -> exact.add(name);
                default -> throw new IOException("Unknown GeoSite rule");
            }
        }
        if (in.read() != -1) throw new IOException("Invalid routing index size");
    }

    private static byte[] readRanges(DataInputStream in, int width) throws IOException {
        int count = in.readInt();
        if (count < 1 || count > 200000) throw new IOException("Invalid GeoIP count");
        byte[] ranges = new byte[count * 2 * width];
        in.readFully(ranges);
        return ranges;
    }

    boolean matchesSuffix(String name) { return suffixes.contains(name); }

    static byte[] literal(String host) {
        // Never resolve a proxied hostname locally for a GeoIP lookup.
        if (IP.matcher(host).matches()) {
            try {
                if (host.indexOf(':') < 0) {
                    for (String part : host.split("\\.")) if (Integer.parseInt(part) > 255) return null;
                }
                return InetAddress.getByName(host).getAddress();
            } catch (UnknownHostException ignored) { return null; }
        }
        return null;
    }

    boolean matchesHost(String host, byte[] address) {
        if (address != null) return contains(address.length == 4 ? ipv4 : ipv6, address);
        if (exact.contains(host)) return true;
        for (Pattern pattern : patterns) if (pattern.matcher(host).find()) return true;
        return false;
    }

    // Sorted, disjoint [start,end] pairs in network byte order.
    static boolean contains(byte[] ranges, byte[] address) {
        int width = address.length;
        int lo = 0, hi = ranges.length / (2 * width) - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1, start = mid * 2 * width;
            if (compare(address, ranges, start) < 0) hi = mid - 1;
            else if (compare(address, ranges, start + width) > 0) lo = mid + 1;
            else return true;
        }
        return false;
    }

    private static int compare(byte[] address, byte[] ranges, int offset) {
        for (int i = 0; i < address.length; i++) {
            int diff = (address[i] & 255) - (ranges[offset + i] & 255);
            if (diff != 0) return diff;
        }
        return 0;
    }
}
