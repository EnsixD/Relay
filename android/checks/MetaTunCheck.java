// android/checks/MetaTunCheck.java
// Java / JVM 21 / Standalone verification of MetaRoutes & MetaTun TCP/IPv4/IPv6/ICMP/SNI bridge
package ru.relay.app;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

public class MetaTunCheck {
    private static final int FLAG_FIN = 0x01;
    private static final int FLAG_SYN = 0x02;
    private static final int FLAG_RST = 0x04;
    private static final int FLAG_PSH = 0x08;
    private static final int FLAG_ACK = 0x10;

    public static void main(String[] args) throws Exception {
        checkPrefixes();
        checkSniParser();
        checkEndToEndIpv4TlsSplitSniAndLargeTransfer();
        checkEndToEndIpv4NonTlsChatdPort5222();
        checkEndToEndIpv6Tcp();
        checkUdpQuicPortUnreachable();
        checkStatelessRstAndDuplicateSyn();
        System.out.println("MetaTun checks passed");
    }

    private static void checkPrefixes() throws Exception {
        String[] metaIps = {
            "57.144.244.1", "57.144.244.3", "57.144.244.8", "57.144.244.141",
            "57.144.244.144", "57.144.244.155", "57.144.244.196",
            "31.13.72.5", "31.13.72.12", "31.13.72.33", "31.13.24.10",
            "157.240.205.35", "157.240.1.35", "163.70.138.35", "129.134.31.12",
            "69.171.250.35", "173.252.89.132", "185.60.216.35", "102.132.97.35",
            "2a03:2880:f12c:83:face:b00c:0:25de", "2620:0:1c00::1", "2c0f:ef78:3::1"
        };
        for (String ip : metaIps) {
            if (!MetaRoutes.contains(InetAddress.getByName(ip))) {
                throw new AssertionError("Expected Meta match: " + ip);
            }
        }
        String[] nonMetaIps = {
            "127.0.0.1", "10.255.255.2", "192.168.10.1", "8.8.8.8", "1.1.1.1",
            "77.88.55.242", "87.240.137.164", "142.250.74.78", "2001:4860:4860::8888"
        };
        for (String ip : nonMetaIps) {
            if (MetaRoutes.contains(InetAddress.getByName(ip))) {
                throw new AssertionError("Unexpected Meta match: " + ip);
            }
        }
        if (!MetaRoutes.isMetaPackage("com.facebook.katana") || !MetaRoutes.isMetaPackage("com.facebook.orca")
                || MetaRoutes.isMetaPackage("com.valvesoftware.android.steam.community")) {
            throw new AssertionError("Meta package match mismatch");
        }
    }

    private static void checkSniParser() {
        byte[] hello = buildTlsClientHello("edge-mqtt.facebook.com", 1600);
        int expected = MetaRoutes.tlsRecordLength(hello, hello.length);
        if (expected != hello.length) throw new AssertionError("tlsRecordLength=" + expected + " != " + hello.length);
        String sni = MetaRoutes.extractTlsSni(hello, hello.length);
        if (!"edge-mqtt.facebook.com".equals(sni)) throw new AssertionError("Bad SNI: " + sni);
        // Reject local/IP SNI
        byte[] localHello = buildTlsClientHello("localhost", 10);
        if (MetaRoutes.extractTlsSni(localHello, localHello.length) != null) {
            throw new AssertionError("Should reject localhost SNI");
        }
        byte[] ipHello = buildTlsClientHello("57.144.244.1", 10);
        if (MetaRoutes.extractTlsSni(ipHello, ipHello.length) != null) {
            throw new AssertionError("Should reject IP SNI");
        }
        // Non-TLS Noise/XMPP payload
        byte[] noise = new byte[]{'W', 'A', 6, 3, 0, 1, 2, 3};
        if (MetaRoutes.tlsRecordLength(noise, noise.length) != -1) {
            throw new AssertionError("Noise should not be TLS");
        }
    }

    private static void checkEndToEndIpv4TlsSplitSniAndLargeTransfer() throws Exception {
        AtomicReference<String> connectTarget = new AtomicReference<>();
        ByteArrayOutputStream serverReceived = new ByteArrayOutputStream();
        byte[] serverReply = new byte[120_000];
        for (int i = 0; i < serverReply.length; i++) serverReply[i] = (byte) (i * 31 + 7);

        try (ServerSocket mockProxy = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread proxyThread = new Thread(() -> {
                try (Socket s = mockProxy.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    String req = MetaTun.readHttpLine(in);
                    MetaTun.skipHttpHeaders(in);
                    connectTarget.set(req.split(" ")[1]);
                    out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    // Read client upload until EOF while writing 120 KB response.
                    Thread writer = new Thread(() -> {
                        try {
                            out.write(serverReply);
                            out.flush();
                            s.shutdownOutput();
                        } catch (IOException ignored) {}
                    });
                    writer.start();
                    byte[] b = new byte[8192];
                    for (int n; (n = in.read(b)) != -1; ) serverReceived.write(b, 0, n);
                    writer.join(5000);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            proxyThread.start();

            PacketPipe toTun = new PacketPipe();
            PacketPipe fromTun = new PacketPipe();
            try (MetaTun tun = new MetaTun(toTun.in, fromTun.out, "127.0.0.1", mockProxy.getLocalPort())) {
                byte[] src = {10, (byte) 255, (byte) 255, 2};
                byte[] dst = {57, (byte) 144, (byte) 244, (byte) 144};
                int srcPort = 43210, dstPort = 443;
                int cSeq = 1000;
                // 1. Send SYN with MSS=1460 and WScale=7
                byte[] synOpts = {2, 4, 5, (byte) 0xB4, 1, 3, 3, 7};
                toTun.send(buildIpv4Tcp(src, dst, srcPort, dstPort, cSeq, 0, FLAG_SYN, 65535, synOpts, null, 0, 0));
                cSeq++;

                byte[] synAck = fromTun.recv(3000);
                verifyIpv4Checksums(synAck);
                if ((synAck[33] & 0xFF) != (FLAG_SYN | FLAG_ACK)) throw new AssertionError("Expected SYN-ACK");
                int sSeq = i32(synAck, 24) + 1;
                if (i32(synAck, 28) != cSeq) throw new AssertionError("SYN-ACK ack mismatch");

                // 2. Send ACK completing handshake
                toTun.send(buildIpv4Tcp(src, dst, srcPort, dstPort, cSeq, sSeq, FLAG_ACK, 1024, null, null, 0, 0));

                // 3. Send a ~1700B post-quantum TLS ClientHello split across TWO TCP segments,
                //    delivering the 2nd segment BEFORE the 1st to also test out-of-order reassembly!
                byte[] hello = buildTlsClientHello("chat-e2ee-mini.facebook.com", 1600);
                byte[] extra = "POST_HELLO_MSG".getBytes(StandardCharsets.US_ASCII);
                ByteArrayOutputStream fullUpload = new ByteArrayOutputStream();
                fullUpload.write(hello);
                fullUpload.write(extra);
                byte[] upload = fullUpload.toByteArray();

                int split1 = 1000;
                // Out-of-order: send second half first
                toTun.send(buildIpv4Tcp(src, dst, srcPort, dstPort, cSeq + split1, sSeq, FLAG_ACK | FLAG_PSH, 1024,
                        null, upload, split1, upload.length - split1));
                // Now send first half
                toTun.send(buildIpv4Tcp(src, dst, srcPort, dstPort, cSeq, sSeq, FLAG_ACK, 1024,
                        null, upload, 0, split1));
                cSeq += upload.length;
                // Send client FIN
                toTun.send(buildIpv4Tcp(src, dst, srcPort, dstPort, cSeq, sSeq, FLAG_FIN | FLAG_ACK, 1024,
                        null, null, 0, 0));
                cSeq++;

                // 4. Receive all 120 KB + FIN from MetaTun, ACKing packets as a real TCP receiver!
                ByteArrayOutputStream clientReceived = new ByteArrayOutputStream();
                boolean gotServerFin = false;
                long deadline = System.currentTimeMillis() + 8000;
                while (!gotServerFin && System.currentTimeMillis() < deadline) {
                    byte[] pkt = fromTun.recv(2000);
                    if (pkt == null) break;
                    verifyIpv4Checksums(pkt);
                    int ihl = (pkt[0] & 0x0F) * 4;
                    int tcpOff = ihl;
                    int dataOff = ((pkt[tcpOff + 12] >>> 4) & 0x0F) * 4;
                    int flags = pkt[tcpOff + 13] & 0xFF;
                    int pSeq = i32(pkt, tcpOff + 4);
                    int totalLen = u16(pkt, 2);
                    int pLen = totalLen - ihl - dataOff;
                    if (pLen > 0 && pSeq == sSeq) {
                        clientReceived.write(pkt, tcpOff + dataOff, pLen);
                        sSeq += pLen;
                    }
                    if ((flags & FLAG_FIN) != 0 && pSeq + pLen == sSeq) {
                        sSeq++;
                        gotServerFin = true;
                    }
                    if (pLen > 0 || (flags & FLAG_FIN) != 0) {
                        toTun.send(buildIpv4Tcp(src, dst, srcPort, dstPort, cSeq, sSeq, FLAG_ACK, 2048,
                                null, null, 0, 0));
                    }
                }
                proxyThread.join(5000);

                if (!"chat-e2ee-mini.facebook.com:443".equals(connectTarget.get())) {
                    throw new AssertionError("Expected SNI CONNECT target, got: " + connectTarget.get());
                }
                if (!Arrays.equals(upload, serverReceived.toByteArray())) {
                    throw new AssertionError("Upload mismatch: got " + serverReceived.size() + " vs " + upload.length);
                }
                if (!gotServerFin || !Arrays.equals(serverReply, clientReceived.toByteArray())) {
                    throw new AssertionError("Download mismatch: fin=" + gotServerFin
                            + " got=" + clientReceived.size() + " expected=" + serverReply.length);
                }
            }
        }
    }

    private static void checkEndToEndIpv4NonTlsChatdPort5222() throws Exception {
        AtomicReference<String> connectTarget = new AtomicReference<>();
        byte[] noiseInit = new byte[]{'W', 'A', 6, 3, 1, 2, 3, 4, 5, 6};
        byte[] noiseResp = new byte[]{'O', 'K', 9, 8, 7};

        try (ServerSocket mockProxy = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread proxyThread = new Thread(() -> {
                try (Socket s = mockProxy.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    String req = MetaTun.readHttpLine(in);
                    MetaTun.skipHttpHeaders(in);
                    connectTarget.set(req.split(" ")[1]);
                    out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    byte[] got = new byte[noiseInit.length];
                    new DataInputStream(in).readFully(got);
                    if (!Arrays.equals(noiseInit, got)) throw new AssertionError("Noise payload mismatch");
                    out.write(noiseResp);
                    out.flush();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            proxyThread.start();

            PacketPipe toTun = new PacketPipe();
            PacketPipe fromTun = new PacketPipe();
            try (MetaTun tun = new MetaTun(toTun.in, fromTun.out, "127.0.0.1", mockProxy.getLocalPort())) {
                byte[] src = {10, (byte) 255, (byte) 255, 2};
                byte[] dst = {31, 13, 72, 33};
                int cSeq = 5000;
                toTun.send(buildIpv4Tcp(src, dst, 55001, 5222, cSeq++, 0, FLAG_SYN, 65535, null, null, 0, 0));
                byte[] synAck = fromTun.recv(3000);
                verifyIpv4Checksums(synAck);
                int sSeq = i32(synAck, 24) + 1;
                // Piggyback Noise payload directly on the 3rd handshake ACK!
                toTun.send(buildIpv4Tcp(src, dst, 55001, 5222, cSeq, sSeq, FLAG_ACK | FLAG_PSH, 65535,
                        null, noiseInit, 0, noiseInit.length));
                cSeq += noiseInit.length;

                ByteArrayOutputStream got = new ByteArrayOutputStream();
                long deadline = System.currentTimeMillis() + 5000;
                while (got.size() < noiseResp.length && System.currentTimeMillis() < deadline) {
                    byte[] pkt = fromTun.recv(2000);
                    if (pkt == null) break;
                    verifyIpv4Checksums(pkt);
                    int ihl = (pkt[0] & 0x0F) * 4;
                    int dataOff = ((pkt[ihl + 12] >>> 4) & 0x0F) * 4;
                    int pLen = u16(pkt, 2) - ihl - dataOff;
                    if (pLen > 0) {
                        got.write(pkt, ihl + dataOff, pLen);
                        sSeq += pLen;
                        toTun.send(buildIpv4Tcp(src, dst, 55001, 5222, cSeq, sSeq, FLAG_ACK, 65535, null, null, 0, 0));
                    }
                }
                proxyThread.join(5000);
                if (!"31.13.72.33:5222".equals(connectTarget.get())) {
                    throw new AssertionError("Expected IP CONNECT for port 5222, got: " + connectTarget.get());
                }
                if (!Arrays.equals(noiseResp, got.toByteArray())) {
                    throw new AssertionError("Noise reply mismatch");
                }
            }
        }
    }

    private static void checkEndToEndIpv6Tcp() throws Exception {
        AtomicReference<String> connectTarget = new AtomicReference<>();
        byte[] msg = "HELLO_V6".getBytes(StandardCharsets.US_ASCII);
        try (ServerSocket mockProxy = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread proxyThread = new Thread(() -> {
                try (Socket s = mockProxy.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    String req = MetaTun.readHttpLine(in);
                    MetaTun.skipHttpHeaders(in);
                    connectTarget.set(req.split(" ")[1]);
                    out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    byte[] got = new byte[msg.length];
                    new DataInputStream(in).readFully(got);
                    out.write(got);
                    out.flush();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            proxyThread.start();

            PacketPipe toTun = new PacketPipe();
            PacketPipe fromTun = new PacketPipe();
            try (MetaTun tun = new MetaTun(toTun.in, fromTun.out, "127.0.0.1", mockProxy.getLocalPort())) {
                byte[] src = InetAddress.getByName("fd00:7265:6c61:79::2").getAddress();
                byte[] dst = InetAddress.getByName("2a03:2880:f12c:83:face:b00c:0:25de").getAddress();
                int cSeq = 7777;
                toTun.send(buildIpv6Tcp(src, dst, 50123, 443, cSeq++, 0, FLAG_SYN, 65535, null, null, 0, 0));
                byte[] synAck = fromTun.recv(3000);
                verifyIpv6TcpChecksum(synAck);
                int sSeq = i32(synAck, 44) + 1;
                toTun.send(buildIpv6Tcp(src, dst, 50123, 443, cSeq, sSeq, FLAG_ACK | FLAG_PSH, 65535,
                        null, msg, 0, msg.length));
                cSeq += msg.length;

                ByteArrayOutputStream got = new ByteArrayOutputStream();
                long deadline = System.currentTimeMillis() + 5000;
                while (got.size() < msg.length && System.currentTimeMillis() < deadline) {
                    byte[] pkt = fromTun.recv(2000);
                    if (pkt == null) break;
                    verifyIpv6TcpChecksum(pkt);
                    int dataOff = ((pkt[40 + 12] >>> 4) & 0x0F) * 4;
                    int pLen = u16(pkt, 4) - dataOff;
                    if (pLen > 0) {
                        got.write(pkt, 40 + dataOff, pLen);
                        sSeq += pLen;
                    }
                }
                proxyThread.join(5000);
                if (!"[2a03:2880:f12c:83:face:b00c:0:25de]:443".equals(connectTarget.get())) {
                    throw new AssertionError("Expected bracketed IPv6 CONNECT, got: " + connectTarget.get());
                }
                if (!Arrays.equals(msg, got.toByteArray())) throw new AssertionError("IPv6 echo mismatch");
            }
        }
    }

    private static void checkUdpQuicPortUnreachable() throws Exception {
        PacketPipe toTun = new PacketPipe();
        PacketPipe fromTun = new PacketPipe();
        try (MetaTun tun = new MetaTun(toTun.in, fromTun.out, "127.0.0.1", 1)) {
            // IPv4 UDP 443 QUIC
            byte[] src4 = {10, (byte) 255, (byte) 255, 2};
            byte[] dst4 = {57, (byte) 144, (byte) 244, 1};
            byte[] udp4 = buildIpv4Udp(src4, dst4, 44444, 443, new byte[20]);
            toTun.send(udp4);
            byte[] icmp4 = fromTun.recv(2000);
            if (icmp4 == null || (icmp4[9] & 0xFF) != 1 || (icmp4[20] & 0xFF) != 3 || (icmp4[21] & 0xFF) != 3) {
                throw new AssertionError("Expected ICMPv4 Port Unreachable (3/3)");
            }
            if (MetaTun.checksum(icmp4, 0, 20, 0) != 0 || MetaTun.checksum(icmp4, 20, icmp4.length - 20, 0) != 0) {
                throw new AssertionError("Bad ICMPv4 checksum");
            }

            // IPv6 UDP 443 QUIC
            byte[] src6 = InetAddress.getByName("fd00:7265:6c61:79::2").getAddress();
            byte[] dst6 = InetAddress.getByName("2a03:2880:f12c:83:face:b00c:0:25de").getAddress();
            byte[] udp6 = buildIpv6Udp(src6, dst6, 44445, 443, new byte[20]);
            toTun.send(udp6);
            byte[] icmp6 = fromTun.recv(2000);
            if (icmp6 == null || (icmp6[6] & 0xFF) != 58 || (icmp6[40] & 0xFF) != 1 || (icmp6[41] & 0xFF) != 4) {
                throw new AssertionError("Expected ICMPv6 Port Unreachable (1/4)");
            }
            int icmpLen = u16(icmp6, 4);
            int pseudo = MetaTun.ipv6PseudoSum(icmp6, 8, 24, 58, icmpLen);
            if (MetaTun.checksum(icmp6, 40, icmpLen, pseudo) != 0) {
                throw new AssertionError("Bad ICMPv6 checksum");
            }
        }
    }

    private static void checkStatelessRstAndDuplicateSyn() throws Exception {
        PacketPipe toTun = new PacketPipe();
        PacketPipe fromTun = new PacketPipe();
        try (MetaTun tun = new MetaTun(toTun.in, fromTun.out, "127.0.0.1", 1)) {
            byte[] src = {10, (byte) 255, (byte) 255, 2};
            byte[] dst = {57, (byte) 144, (byte) 244, 3};
            // Stale ACK for unknown flow -> must immediately trigger RST (kills stuck pre-VPN sockets).
            toTun.send(buildIpv4Tcp(src, dst, 60001, 443, 12345, 67890, FLAG_ACK, 4096, null, null, 0, 0));
            byte[] rst = fromTun.recv(2000);
            verifyIpv4Checksums(rst);
            if ((rst[33] & FLAG_RST) == 0 || i32(rst, 24) != 67890) {
                throw new AssertionError("Expected stateless RST with seq=segAck");
            }
            // Duplicate SYN retransmit -> must resend SYN-ACK with identical server ISN.
            toTun.send(buildIpv4Tcp(src, dst, 60002, 443, 9000, 0, FLAG_SYN, 65535, null, null, 0, 0));
            byte[] sa1 = fromTun.recv(2000);
            verifyIpv4Checksums(sa1);
            toTun.send(buildIpv4Tcp(src, dst, 60002, 443, 9000, 0, FLAG_SYN, 65535, null, null, 0, 0));
            byte[] sa2 = fromTun.recv(2000);
            verifyIpv4Checksums(sa2);
            if (i32(sa1, 24) != i32(sa2, 24) || i32(sa1, 28) != 9001 || i32(sa2, 28) != 9001) {
                throw new AssertionError("Duplicate SYN did not preserve ISN/ACK");
            }
        }
    }

    private static byte[] buildTlsClientHello(String sni, int paddingExtLen) {
        byte[] host = sni.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream exts = new ByteArrayOutputStream();
        // Dummy key_share-like extension BEFORE SNI (simulating post-quantum ML-KEM768)
        if (paddingExtLen > 0) {
            exts.write(0x00); exts.write(0x33);
            exts.write(paddingExtLen >>> 8); exts.write(paddingExtLen);
            exts.write(new byte[paddingExtLen], 0, paddingExtLen);
        }
        // SNI extension (0x0000)
        int sniListLen = 3 + host.length;
        int sniExtLen = 2 + sniListLen;
        exts.write(0x00); exts.write(0x00);
        exts.write(sniExtLen >>> 8); exts.write(sniExtLen);
        exts.write(sniListLen >>> 8); exts.write(sniListLen);
        exts.write(0x00);
        exts.write(host.length >>> 8); exts.write(host.length);
        exts.write(host, 0, host.length);

        byte[] extBytes = exts.toByteArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x03); body.write(0x03); // TLS 1.2 legacy version
        body.write(new byte[32], 0, 32);    // random
        body.write(0);                      // session id len
        body.write(0); body.write(2); body.write(0x13); body.write(0x01); // cipher suites
        body.write(1); body.write(0);       // compression
        body.write(extBytes.length >>> 8); body.write(extBytes.length);
        body.write(extBytes, 0, extBytes.length);
        byte[] bodyBytes = body.toByteArray();

        int hsLen = bodyBytes.length;
        int recLen = 4 + hsLen;
        ByteArrayOutputStream rec = new ByteArrayOutputStream(5 + recLen);
        rec.write(0x16); rec.write(0x03); rec.write(0x01);
        rec.write(recLen >>> 8); rec.write(recLen);
        rec.write(0x01); // ClientHello
        rec.write(hsLen >>> 16); rec.write(hsLen >>> 8); rec.write(hsLen);
        rec.write(bodyBytes, 0, bodyBytes.length);
        return rec.toByteArray();
    }

    private static byte[] buildIpv4Tcp(byte[] src, byte[] dst, int sp, int dp, int seq, int ack,
                                       int flags, int win, byte[] opts, byte[] data, int off, int len) {
        int optLen = opts == null ? 0 : opts.length;
        int tcpHdr = 20 + optLen;
        int tcpLen = tcpHdr + len;
        int total = 20 + tcpLen;
        byte[] b = new byte[total];
        b[0] = 0x45;
        put16(b, 2, total);
        b[8] = 64;
        b[9] = 6;
        System.arraycopy(src, 0, b, 12, 4);
        System.arraycopy(dst, 0, b, 16, 4);
        put16(b, 10, MetaTun.checksum(b, 0, 20, 0));
        put16(b, 20, sp);
        put16(b, 22, dp);
        put32(b, 24, seq);
        put32(b, 28, ack);
        b[32] = (byte) ((tcpHdr / 4) << 4);
        b[33] = (byte) flags;
        put16(b, 34, win);
        if (optLen > 0) System.arraycopy(opts, 0, b, 40, optLen);
        if (len > 0) System.arraycopy(data, off, b, 20 + tcpHdr, len);
        int pseudo = MetaTun.ipv4PseudoSum(b, 12, 16, 6, tcpLen);
        put16(b, 36, MetaTun.checksum(b, 20, tcpLen, pseudo));
        return b;
    }

    private static byte[] buildIpv6Tcp(byte[] src, byte[] dst, int sp, int dp, int seq, int ack,
                                       int flags, int win, byte[] opts, byte[] data, int off, int len) {
        int optLen = opts == null ? 0 : opts.length;
        int tcpHdr = 20 + optLen;
        int tcpLen = tcpHdr + len;
        byte[] b = new byte[40 + tcpLen];
        b[0] = 0x60;
        put16(b, 4, tcpLen);
        b[6] = 6;
        b[7] = 64;
        System.arraycopy(src, 0, b, 8, 16);
        System.arraycopy(dst, 0, b, 24, 16);
        put16(b, 40, sp);
        put16(b, 42, dp);
        put32(b, 44, seq);
        put32(b, 48, ack);
        b[52] = (byte) ((tcpHdr / 4) << 4);
        b[53] = (byte) flags;
        put16(b, 54, win);
        if (optLen > 0) System.arraycopy(opts, 0, b, 60, optLen);
        if (len > 0) System.arraycopy(data, off, b, 40 + tcpHdr, len);
        int pseudo = MetaTun.ipv6PseudoSum(b, 8, 24, 6, tcpLen);
        put16(b, 56, MetaTun.checksum(b, 40, tcpLen, pseudo));
        return b;
    }

    private static byte[] buildIpv4Udp(byte[] src, byte[] dst, int sp, int dp, byte[] payload) {
        int udpLen = 8 + payload.length;
        int total = 20 + udpLen;
        byte[] b = new byte[total];
        b[0] = 0x45;
        put16(b, 2, total);
        b[8] = 64;
        b[9] = 17;
        System.arraycopy(src, 0, b, 12, 4);
        System.arraycopy(dst, 0, b, 16, 4);
        put16(b, 10, MetaTun.checksum(b, 0, 20, 0));
        put16(b, 20, sp);
        put16(b, 22, dp);
        put16(b, 24, udpLen);
        System.arraycopy(payload, 0, b, 28, payload.length);
        return b;
    }

    private static byte[] buildIpv6Udp(byte[] src, byte[] dst, int sp, int dp, byte[] payload) {
        int udpLen = 8 + payload.length;
        byte[] b = new byte[40 + udpLen];
        b[0] = 0x60;
        put16(b, 4, udpLen);
        b[6] = 17;
        b[7] = 64;
        System.arraycopy(src, 0, b, 8, 16);
        System.arraycopy(dst, 0, b, 24, 16);
        put16(b, 40, sp);
        put16(b, 42, dp);
        put16(b, 44, udpLen);
        System.arraycopy(payload, 0, b, 48, payload.length);
        return b;
    }

    private static void verifyIpv4Checksums(byte[] pkt) {
        if (pkt == null || pkt.length < 40) throw new AssertionError("Short IPv4 packet");
        int ihl = (pkt[0] & 0x0F) * 4;
        int total = u16(pkt, 2);
        if (MetaTun.checksum(pkt, 0, ihl, 0) != 0) throw new AssertionError("Bad IPv4 header checksum");
        int tcpLen = total - ihl;
        int pseudo = MetaTun.ipv4PseudoSum(pkt, 12, 16, 6, tcpLen);
        if (MetaTun.checksum(pkt, ihl, tcpLen, pseudo) != 0) throw new AssertionError("Bad IPv4 TCP checksum");
    }

    private static void verifyIpv6TcpChecksum(byte[] pkt) {
        if (pkt == null || pkt.length < 60) throw new AssertionError("Short IPv6 packet");
        int tcpLen = u16(pkt, 4);
        int pseudo = MetaTun.ipv6PseudoSum(pkt, 8, 24, 6, tcpLen);
        if (MetaTun.checksum(pkt, 40, tcpLen, pseudo) != 0) throw new AssertionError("Bad IPv6 TCP checksum");
    }

    private static int u16(byte[] b, int o) { return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF); }
    private static int i32(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }
    private static void put16(byte[] b, int o, int v) { b[o] = (byte) (v >>> 8); b[o + 1] = (byte) v; }
    private static void put32(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 24); b[o + 1] = (byte) (v >>> 16); b[o + 2] = (byte) (v >>> 8); b[o + 3] = (byte) v;
    }

    /** Packet-framed in-memory pipe simulating Android's TUN file descriptor read/write semantics. */
    private static final class PacketPipe {
        final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        final InputStream in = new InputStream() {
            @Override public int read() throws IOException { throw new UnsupportedOperationException(); }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                try {
                    byte[] pkt = queue.take();
                    if (pkt.length == 0) return -1;
                    int n = Math.min(len, pkt.length);
                    System.arraycopy(pkt, 0, b, off, n);
                    return n;
                } catch (InterruptedException e) {
                    return -1;
                }
            }
        };
        final OutputStream out = new OutputStream() {
            @Override public void write(int b) { throw new UnsupportedOperationException(); }
            @Override public void write(byte[] b, int off, int len) {
                queue.add(Arrays.copyOfRange(b, off, off + len));
            }
        };
        void send(byte[] pkt) { queue.add(pkt); }
        byte[] recv(long timeoutMs) throws InterruptedException {
            return queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }
    }
}
