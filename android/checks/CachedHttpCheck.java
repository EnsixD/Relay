package ru.relay.app;

import java.net.*;
import java.nio.charset.StandardCharsets;

/** Host JVM test. No external traffic or device settings. */
public class CachedHttpCheck {
    public static void main(String[] args) throws Exception {
        for (String host : new String[]{"127.0.0.1", "::1", "10.0.0.2", "169.254.1.1", "192.168.1.1",
                "100.64.0.1", "fc00::1", "ff02::1", "0.0.0.0", "224.1.1.1"})
            if (LocalProxy.publicAddress(InetAddress.getByName(host))) throw new AssertionError(host);
        for (String host : new String[]{"1.1.1.1", "2606:4700:4700::1111"})
            if (!LocalProxy.publicAddress(InetAddress.getByName(host))) throw new AssertionError(host);
        int port;
        try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = free.getLocalPort();
        }
        for (int i=0; i<3; i++) {
            try (LocalProxy proxy = LocalProxy.forCachedHttp(port);
                 Socket http = new Socket("127.0.0.1", proxy.port());
                 Socket socks = new Socket("127.0.0.1", proxy.port())) {
                http.setSoTimeout(2000);
                http.getOutputStream().write("CONNECT 127.0.0.1:9 HTTP/1.1\r\nHost: 127.0.0.1:9\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                if (!LocalProxy.line(http.getInputStream()).startsWith("HTTP/1.1 502"))
                    throw new AssertionError("Private address accepted");
                socks.setSoTimeout(2000);
                socks.getOutputStream().write(5);
                if (socks.getInputStream().read() != -1) throw new AssertionError("SOCKS accepted");
            }
        }
        System.out.println("PASS cached HTTP, same port, public IP validation, SOCKS rejection");
    }
}
