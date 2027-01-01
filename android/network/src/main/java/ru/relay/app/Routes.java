package ru.relay.app;

import java.io.*;
import java.net.IDN;
import java.util.*;
import java.util.regex.Pattern;

/** Single direct policy for local, bundled, GeoIP, GeoSite and user rules. */
final class Routes {
    private final Set<String> direct = new HashSet<>();
    private final Pattern local;
    private final GeoRules geo;

    Routes(Collection<String> domains, String localPattern, String custom, GeoRules geo) {
        this.geo = geo;
        local = Pattern.compile(localPattern.trim());
        direct.addAll(domains);
        for (String part : custom.toLowerCase(Locale.ROOT).split("[,;\\s]+")) {
            if (part.isEmpty()) continue;
            String name = part.replaceFirst("^\\*\\.", "").replaceFirst("\\.$", "");
            String ascii = IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES);
            if (ascii.isEmpty() || ascii.length() > 253) throw new IllegalArgumentException();
            direct.add(ascii);
        }
    }

    String choose(String hostname) {
        String host = hostname.toLowerCase(Locale.ROOT);
        if (host.indexOf(':') < 0) host = IDN.toASCII(host);
        else if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1,host.length()-1);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        byte[] address = GeoRules.literal(host);
        if (address != null ? MetaRoutes.contains(address) : MetaRoutes.isMetaDomain(host)) return "proxy";
        if (local.matcher(host).matches() || geo.matchesHost(host, address)) return "direct";
        for (;;) {
            if (direct.contains(host) || geo.matchesSuffix(host)) return "direct";
            int dot = host.indexOf('.');
            if (dot < 0) return "proxy";
            host = host.substring(dot + 1);
        }
    }

    static byte[] read(InputStream in, int max) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        for (int n; (n = in.read(chunk)) != -1; ) {
            if (buf.size() + n > max) throw new IOException("File too large");
            buf.write(chunk, 0, n);
        }
        return buf.toByteArray();
    }
}
