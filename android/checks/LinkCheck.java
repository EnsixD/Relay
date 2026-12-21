package ru.relay.app;

import java.util.Base64;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

public final class LinkCheck {
    private static void expect(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    public static void main(String[] args) throws Exception {
        String key = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String cert = Base64.getUrlEncoder().withoutPadding().encodeToString("fixture".getBytes(StandardCharsets.UTF_8));
        String pin = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest("fixture".getBytes(StandardCharsets.UTF_8)));
        for (int port : new int[]{1, 443, 32768, 65535}) {
            String plain = ProxyLink.export("https","192.0.2.1",port,"relay",key,"",pin,false);
            String link = ProxyLink.export("https","192.0.2.1",port,"relay",key,cert,"",true);
            expect(ProxyLink.label("https","192.0.2.1",port).isEmpty());
            expect(link.length()==105 && link.startsWith("relay://v1/"));
            expect(plain.equals(ProxyLink.expand(link)));
            for (String invalid : new String[]{link+"A",link.substring(0,104),link.substring(0,104)+"!"}) {
                try { ProxyLink.expand(invalid);throw new AssertionError(); }
                catch (IllegalArgumentException expected) { }
            }
        }
        expect(ProxyLink.export("socks5","::1",1080,"foo","a+@ :","","",true)
                .equals("socks5://foo:a%2B%40%20%3A@[::1]:1080"));
        System.out.println("Compact link checks passed");
    }
}