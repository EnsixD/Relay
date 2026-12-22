package ru.relay.app;

import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.crypto.*;
import javax.crypto.spec.*;

/**
 * Pure-Java WSS-MUX v1 client: multiplexes all streams inside a single long-lived
 * RFC 6455 padded WebSocket over TLS (port 443), eliminating repeated TLS handshakes
 * and TLS-in-TLS signatures that trigger mobile carrier DPI dynamic bans.
 */
final class MuxClient implements Closeable {
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MUX_OPEN = 1;
    private static final int MUX_OPEN_OK = 2;
    private static final int MUX_DATA = 3;
    private static final int MUX_FIN = 4;
    private static final int MUX_CLOSE = 5;
    private static final int MUX_PING = 6;
    private static final int MUX_PONG = 7;
    private static final int MUX_WINDOW = 8;

    private static final int INIT_WIN = 2 * 1024 * 1024;
    private static final int WIN_BATCH = 256 * 1024;
    private static final int MAX_CHUNK = 32 * 1024;
    private static final int MAX_FRAME = 131072 + 64;

    static final class UnsupportedMuxException extends IOException {
        UnsupportedMuxException(String msg) { super(msg); }
    }

    private static final class MuxAead {
        private final SecretKeySpec encKey;
        private final byte[] encIv;
        private long encSeq;
        private final Cipher encCipher;
        private final SecretKeySpec decKey;
        private final byte[] decIv;
        private long decSeq;
        private final Cipher decCipher;

        MuxAead(byte[] c2sKey, byte[] c2sIv, byte[] s2cKey, byte[] s2cIv) throws Exception {
            this.encKey = new SecretKeySpec(c2sKey, "AES");
            this.encIv = c2sIv;
            this.encCipher = Cipher.getInstance("AES/GCM/NoPadding");
            this.decKey = new SecretKeySpec(s2cKey, "AES");
            this.decIv = s2cIv;
            this.decCipher = Cipher.getInstance("AES/GCM/NoPadding");
        }

        private static byte[] makeNonce(byte[] baseIv, long seq) {
            byte[] n = Arrays.copyOf(baseIv, 12);
            long lo = ((long) (n[4] & 0xFF) << 56) | ((long) (n[5] & 0xFF) << 48)
                    | ((long) (n[6] & 0xFF) << 40) | ((long) (n[7] & 0xFF) << 32)
                    | ((long) (n[8] & 0xFF) << 24) | ((long) (n[9] & 0xFF) << 16)
                    | ((long) (n[10] & 0xFF) << 8) | ((long) (n[11] & 0xFF));
            long x = lo ^ seq;
            for (int i = 0; i < 8; i++) n[4 + i] = (byte) ((x >>> (56 - 8 * i)) & 0xFF);
            return n;
        }

        byte[] seal(byte[] plain) throws IOException {
            try {
                byte[] nonce = makeNonce(encIv, encSeq++);
                encCipher.init(Cipher.ENCRYPT_MODE, encKey, new GCMParameterSpec(128, nonce));
                return encCipher.doFinal(plain);
            } catch (Exception e) {
                throw new IOException("AEAD seal failed", e);
            }
        }

        byte[] open(byte[] ct) throws IOException {
            try {
                byte[] nonce = makeNonce(decIv, decSeq++);
                decCipher.init(Cipher.DECRYPT_MODE, decKey, new GCMParameterSpec(128, nonce));
                return decCipher.doFinal(ct);
            } catch (Exception e) {
                throw new IOException("AEAD open failed", e);
            }
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[]... parts) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] p : parts) mac.update(p);
        return mac.doFinal();
    }

    private static void copyUnsigned32(byte[] src, byte[] dst, int dstOff) {
        int off = 0;
        int len = src.length;
        while (len > 32 && src[off] == 0) { off++; len--; }
        int copyLen = Math.min(32, len);
        System.arraycopy(src, off + len - copyLen, dst, dstOff + (32 - copyLen), copyLen);
    }

    private static byte[] encodeEcPub(ECPublicKey pub) {
        byte[] out = new byte[65];
        out[0] = 0x04;
        copyUnsigned32(pub.getW().getAffineX().toByteArray(), out, 1);
        copyUnsigned32(pub.getW().getAffineY().toByteArray(), out, 33);
        return out;
    }

    private static PublicKey decodeEcPub(byte[] raw, ECParameterSpec params) throws Exception {
        if (raw.length != 65 || raw[0] != 0x04) throw new IOException("Bad EC public key");
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(raw, 1, 33));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(raw, 33, 65));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), params));
    }

    private static String extractCookieValue(String header, String name) {
        if (header == null) return "";
        String prefix = name + "=";
        for (String part : header.split(";")) {
            String p = part.trim();
            if (p.startsWith(prefix)) return p.substring(prefix.length()).trim();
        }
        return "";
    }

    static MuxClient dialPlainAead(Socket rawSocket, String hostHeader, String password, byte[] pinBytes, boolean splitFirst) throws IOException {
        try {
            rawSocket.setTcpNoDelay(true);
            rawSocket.setSoTimeout(3500);
            DataInputStream in = new DataInputStream(new BufferedInputStream(rawSocket.getInputStream(), 65536));
            BufferedOutputStream out = new BufferedOutputStream(rawSocket.getOutputStream(), 65536);

            SecureRandom sr = new SecureRandom();
            byte[] keyBytes = new byte[16];
            sr.nextBytes(keyBytes);
            String wsKey = Base64.getEncoder().encodeToString(keyBytes);
            byte[] wsKeyBytes = wsKey.getBytes(StandardCharsets.ISO_8859_1);

            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"), sr);
            KeyPair kp = kpg.generateKeyPair();
            ECPublicKey cPub = (ECPublicKey) kp.getPublic();
            byte[] clientPub = encodeEcPub(cPub);

            long ts = System.currentTimeMillis() / 1000L;
            byte[] tsBytes = new byte[8];
            for (int i = 0; i < 8; i++) tsBytes[i] = (byte) ((ts >>> (56 - 8 * i)) & 0xFF);

            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(password.getBytes(StandardCharsets.UTF_8));
            md.update(pinBytes);
            byte[] psk = md.digest();

            byte[] clientMac = hmacSha256(psk, "relay-aead-v1-c2s".getBytes(StandardCharsets.ISO_8859_1), wsKeyBytes, tsBytes, clientPub);
            byte[] sidRaw = new byte[105];
            System.arraycopy(tsBytes, 0, sidRaw, 0, 8);
            System.arraycopy(clientPub, 0, sidRaw, 8, 65);
            System.arraycopy(clientMac, 0, sidRaw, 73, 32);
            String sid = Base64.getUrlEncoder().withoutPadding().encodeToString(sidRaw);

            String reqStr = "GET /ws HTTP/1.1\r\n"
                    + "Host: " + hostHeader + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Cookie: _sid=" + sid + "\r\n"
                    + "User-Agent: Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36\r\n\r\n";
            byte[] reqBytes = reqStr.getBytes(StandardCharsets.ISO_8859_1);
            if (splitFirst && reqBytes.length > 4) {
                out.write(reqBytes, 0, 1);
                out.flush();
                try { Thread.sleep(60); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
                out.write(reqBytes, 1, reqBytes.length - 1);
                out.flush();
            } else {
                out.write(reqBytes);
                out.flush();
            }

            String status = LocalProxy.line(in);
            if (!status.matches("HTTP/1\\.[01] 101.*")) {
                if (status.matches("HTTP/1\\.[01] (400|404|405|501|502).*")) {
                    throw new UnsupportedMuxException(status);
                }
                throw new IOException("WS-AEAD upgrade failed: " + status);
            }
            String gotAccept = null;
            String setCookie = null;
            for (int i = 0; i < 64; i++) {
                String hdr = LocalProxy.line(in);
                if (hdr.isEmpty()) break;
                int k = hdr.indexOf(':');
                if (k > 0) {
                    String name = hdr.substring(0, k).trim();
                    String val = hdr.substring(k + 1).trim();
                    if (name.equalsIgnoreCase("Sec-WebSocket-Accept")) gotAccept = val;
                    else if (name.equalsIgnoreCase("Set-Cookie") && setCookie == null) setCookie = val;
                }
            }
            if (!wsAccept(wsKey).equals(gotAccept)) throw new IOException("WS-AEAD accept mismatch");
            String respSid = extractCookieValue(setCookie, "_sid");
            byte[] respRaw = Base64.getUrlDecoder().decode(respSid);
            if (respRaw.length != 97) throw new IOException("WS-AEAD bad server sid");
            byte[] serverPub = Arrays.copyOfRange(respRaw, 0, 65);
            byte[] serverMac = Arrays.copyOfRange(respRaw, 65, 97);
            byte[] wantMac = hmacSha256(psk, "relay-aead-v1-s2c".getBytes(StandardCharsets.ISO_8859_1), wsKeyBytes, tsBytes, clientPub, serverPub);
            if (!MessageDigest.isEqual(serverMac, wantMac)) throw new IOException("WS-AEAD server auth mismatch");

            PublicKey sPub = decodeEcPub(serverPub, cPub.getParams());
            KeyAgreement ka = KeyAgreement.getInstance("ECDH");
            ka.init(kp.getPrivate());
            ka.doPhase(sPub, true);
            byte[] rawShared = ka.generateSecret();
            byte[] shared = new byte[32];
            copyUnsigned32(rawShared, shared, 0);

            byte[] prk = hmacSha256(psk, shared, wsKeyBytes, tsBytes);
            byte[] c2sKey = hmacSha256(prk, "c2s-key".getBytes(StandardCharsets.ISO_8859_1));
            byte[] c2sIv = Arrays.copyOf(hmacSha256(prk, "c2s-iv".getBytes(StandardCharsets.ISO_8859_1)), 12);
            byte[] s2cKey = hmacSha256(prk, "s2c-key".getBytes(StandardCharsets.ISO_8859_1));
            byte[] s2cIv = Arrays.copyOf(hmacSha256(prk, "s2c-iv".getBytes(StandardCharsets.ISO_8859_1)), 12);
            MuxAead aead = new MuxAead(c2sKey, c2sIv, s2cKey, s2cIv);
            return new MuxClient(rawSocket, in, out, sr.nextLong() | 1L, aead);
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException("WS-AEAD handshake error", ex);
        }
    }

    private static final class OutItem {
        final int wsOpcode;
        final int type;
        final int streamId;
        final byte[] data;
        final int frameNum;
        OutItem(int wsOpcode, int type, int streamId, byte[] data, int frameNum) {
            this.wsOpcode = wsOpcode;
            this.type = type;
            this.streamId = streamId;
            this.data = data;
            this.frameNum = frameNum;
        }
    }

    private final Socket transport;
    private final DataInputStream in;
    private final BufferedOutputStream out;
    private final MuxAead aead;
    private final Object queueLock = new Object();
    private final ArrayDeque<OutItem> highQ = new ArrayDeque<>();
    private final ArrayDeque<OutItem> bulkQ = new ArrayDeque<>();
    private long rngState;
    private final ConcurrentHashMap<Integer, MuxSocket> streams = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(0);
    private final AtomicInteger activeStreams = new AtomicInteger(0);
    private final AtomicLong recentBytes = new AtomicLong(0);
    private final AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
    private final AtomicLong lastRecvNanos = new AtomicLong(System.nanoTime());
    private volatile boolean closed;

    private MuxClient(Socket rawSocket, DataInputStream in, BufferedOutputStream out, long rngSeed, MuxAead aead) throws IOException {
        this.transport = rawSocket;
        this.in = in;
        this.out = out;
        this.rngState = rngSeed;
        this.aead = aead;
        this.transport.setSoTimeout(0);
        startThreads();
    }

    private void startThreads() {
        Thread writer = new Thread(this::writeLoop, "relay-mux-write");
        writer.setDaemon(true);
        writer.start();

        Thread reader = new Thread(this::readLoop, "relay-mux-read");
        reader.setDaemon(true);
        reader.start();

        Thread ka = new Thread(this::keepaliveLoop, "relay-mux-ka");
        ka.setDaemon(true);
        ka.start();
    }

    MuxClient(Socket tlsSocket, String hostHeader, String authHeader) throws IOException {
        this.transport = tlsSocket;
        this.aead = null;
        this.transport.setTcpNoDelay(true);
        this.transport.setSoTimeout(6000);
        this.in = new DataInputStream(new BufferedInputStream(tlsSocket.getInputStream(), 65536));
        this.out = new BufferedOutputStream(tlsSocket.getOutputStream(), 65536);

        SecureRandom sr = new SecureRandom();
        this.rngState = sr.nextLong() | 1L;
        byte[] keyBytes = new byte[16];
        sr.nextBytes(keyBytes);
        String wsKey = Base64.getEncoder().encodeToString(keyBytes);

        StringBuilder req = new StringBuilder();
        req.append("GET /ws HTTP/1.1\r\n");
        req.append("Host: ").append(hostHeader).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        if (authHeader != null && !authHeader.isEmpty()) {
            req.append("Authorization: ").append(authHeader).append("\r\n");
        }
        req.append("User-Agent: Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36\r\n\r\n");
        out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        String status = LocalProxy.line(in);
        if (status.contains(" 407 ") || status.contains(" 401 ")) {
            throw new ProtocolException("407");
        }
        if (!status.matches("HTTP/1\\.[01] 101.*")) {
            if (status.matches("HTTP/1\\.[01] (400|404|405|501|502).*")) {
                throw new UnsupportedMuxException(status);
            }
            throw new IOException("WS upgrade failed: " + status);
        }
        String gotAccept = null;
        for (int i = 0; i < 64; i++) {
            String hdr = LocalProxy.line(in);
            if (hdr.isEmpty()) break;
            int k = hdr.indexOf(':');
            if (k > 0 && hdr.substring(0, k).trim().equalsIgnoreCase("Sec-WebSocket-Accept")) {
                gotAccept = hdr.substring(k + 1).trim();
            }
        }
        if (!wsAccept(wsKey).equals(gotAccept)) {
            throw new IOException("WS accept mismatch");
        }
        this.transport.setSoTimeout(0);
        startThreads();
    }

    private long nextRand() {
        long x = rngState;
        x ^= (x << 13);
        x ^= (x >>> 7);
        x ^= (x << 17);
        rngState = x;
        return x;
    }

    long loadScore() {
        int active = activeStreams.get();
        if (active == 0) return 0L;
        long bytes = recentBytes.get();
        if (System.nanoTime() - lastActivityNanos.get() > 500_000_000L) {
            recentBytes.set(0L);
            bytes = 0L;
        }
        long bulkPenalty = Math.min(64L, bytes / (128L * 1024L));
        int bulkQueued;
        synchronized (queueLock) { bulkQueued = bulkQ.size(); }
        return active * 4L + bulkPenalty + bulkQueued * 2L;
    }

    private static String wsAccept(String key) throws IOException {
        try {
            byte[] sha = MessageDigest.getInstance("SHA-1")
                    .digest((key.trim() + WS_GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(sha);
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    boolean isAlive() {
        return !closed && !transport.isClosed();
    }

    private int randIn(int minV, int maxV) {
        return minV + (int) (Math.floorMod(nextRand(), (long) (maxV - minV + 1)));
    }

    private int padLenFor(int type, int dataLen, int frameNum) {
        if (type == MUX_OPEN || type == MUX_OPEN_OK || type == MUX_PING || type == MUX_PONG) {
            return randIn(32, 160);
        }
        if (type == MUX_DATA) {
            if (frameNum <= 4 || dataLen < 1024) return randIn(40, 220);
            return 0;
        }
        return randIn(8, 48);
    }

    private void writeWsFrameUnflushed(int opcode, byte[] payload) throws IOException {
        int plen = payload.length;
        int hdrLen = 2 + (plen >= 126 ? (plen <= 65535 ? 2 : 8) : 0) + 4;
        byte[] frame = new byte[hdrLen + plen];
        frame[0] = (byte) (0x80 | (opcode & 0x0F));
        int pos = 2;
        if (plen < 126) {
            frame[1] = (byte) (0x80 | plen);
        } else if (plen <= 65535) {
            frame[1] = (byte) (0x80 | 126);
            frame[2] = (byte) ((plen >>> 8) & 0xFF);
            frame[3] = (byte) (plen & 0xFF);
            pos = 4;
        } else {
            frame[1] = (byte) (0x80 | 127);
            long l = plen;
            for (int i = 0; i < 8; i++) frame[2 + i] = (byte) ((l >>> (56 - 8 * i)) & 0xFF);
            pos = 10;
        }
        long r = nextRand();
        byte m0 = (byte) r, m1 = (byte) (r >>> 8), m2 = (byte) (r >>> 16), m3 = (byte) (r >>> 24);
        frame[pos] = m0; frame[pos + 1] = m1; frame[pos + 2] = m2; frame[pos + 3] = m3;
        pos += 4;
        int i = 0;
        for (; i + 4 <= plen; i += 4) {
            frame[pos + i] = (byte) (payload[i] ^ m0);
            frame[pos + i + 1] = (byte) (payload[i + 1] ^ m1);
            frame[pos + i + 2] = (byte) (payload[i + 2] ^ m2);
            frame[pos + i + 3] = (byte) (payload[i + 3] ^ m3);
        }
        for (; i < plen; i++) {
            int k = i & 3;
            byte mk = k == 0 ? m0 : k == 1 ? m1 : k == 2 ? m2 : m3;
            frame[pos + i] = (byte) (payload[i] ^ mk);
        }
        out.write(frame);
    }

    private void writeLoop() {
        try {
            int batch = 0;
            while (!closed) {
                OutItem item;
                boolean emptyAfter;
                synchronized (queueLock) {
                    while (!closed && highQ.isEmpty() && bulkQ.isEmpty()) {
                        try { queueLock.wait(); } catch (InterruptedException ie) { return; }
                    }
                    if (closed) return;
                    if (!highQ.isEmpty()) {
                        item = highQ.pollFirst();
                    } else {
                        item = bulkQ.pollFirst();
                        queueLock.notifyAll();
                    }
                    emptyAfter = highQ.isEmpty() && bulkQ.isEmpty();
                }
                if (item.wsOpcode != 0x02) {
                    writeWsFrameUnflushed(item.wsOpcode, item.data);
                } else {
                    int len = item.data.length;
                    int pad = padLenFor(item.type, len, item.frameNum);
                    byte[] buf = new byte[10 + len + pad];
                    buf[0] = (byte) item.type;
                    buf[1] = (byte) ((item.streamId >>> 24) & 0xFF);
                    buf[2] = (byte) ((item.streamId >>> 16) & 0xFF);
                    buf[3] = (byte) ((item.streamId >>> 8) & 0xFF);
                    buf[4] = (byte) (item.streamId & 0xFF);
                    buf[5] = (byte) ((len >>> 24) & 0xFF);
                    buf[6] = (byte) ((len >>> 16) & 0xFF);
                    buf[7] = (byte) ((len >>> 8) & 0xFF);
                    buf[8] = (byte) (len & 0xFF);
                    buf[9] = (byte) pad;
                    if (len > 0) System.arraycopy(item.data, 0, buf, 10, len);
                    for (int p = 0; p < pad; p += 8) {
                        long rv = nextRand();
                        int rem = Math.min(8, pad - p);
                        for (int j = 0; j < rem; j++) buf[10 + len + p + j] = (byte) (rv >>> (j * 8));
                    }
                    byte[] wire = aead != null ? aead.seal(buf) : buf;
                    writeWsFrameUnflushed(0x02, wire);
                }
                batch++;
                if (emptyAfter || batch >= 4) {
                    out.flush();
                    batch = 0;
                }
            }
        } catch (IOException ignored) {
            close();
        }
    }

    private void enqueueWsPong(byte[] payload) {
        synchronized (queueLock) {
            if (closed) return;
            highQ.addLast(new OutItem(0x0A, 0, 0, payload, 0));
            queueLock.notifyAll();
        }
    }

    private void sendMuxFrame(int type, int streamId, byte[] data, int off, int len, int frameNum) throws IOException {
        if (closed) throw new IOException("Mux closed");
        byte[] cp = len == 0 ? new byte[0] : Arrays.copyOfRange(data, off, off + len);
        // Only out-of-band control frames bypass bulkQ; all MUX_DATA and MUX_FIN stay strictly in-order.
        boolean isControl = type == MUX_OPEN || type == MUX_OPEN_OK || type == MUX_WINDOW
                || type == MUX_PING || type == MUX_PONG || type == MUX_CLOSE;
        if (type == MUX_DATA && len > 0) {
            recentBytes.addAndGet(len);
            lastActivityNanos.set(System.nanoTime());
        }
        synchronized (queueLock) {
            if (!isControl) {
                while (!closed && bulkQ.size() >= 64) {
                    try { queueLock.wait(); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                }
                if (closed) throw new IOException("Mux closed");
                bulkQ.addLast(new OutItem(0x02, type, streamId, cp, frameNum));
            } else {
                if (closed) throw new IOException("Mux closed");
                highQ.addLast(new OutItem(0x02, type, streamId, cp, frameNum));
            }
            queueLock.notifyAll();
        }
    }

    private byte[] wsReadBinary() throws IOException {
        while (true) {
            int b0 = in.readUnsignedByte();
            int b1 = in.readUnsignedByte();
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long plen = b1 & 0x7F;
            if (plen == 126) {
                plen = in.readUnsignedShort();
            } else if (plen == 127) {
                plen = in.readLong();
            }
            if (plen < 0 || plen > MAX_FRAME) throw new IOException("WS frame too large: " + plen);
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                in.readFully(mask);
            }
            byte[] payload = new byte[(int) plen];
            if (plen > 0) {
                in.readFully(payload);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                }
            }
            if (opcode == 0x08) return null;
            if (opcode == 0x09) {
                enqueueWsPong(payload);
                continue;
            }
            if (opcode == 0x0A) continue;
            if (opcode == 0x02) return payload;
        }
    }

    private void readLoop() {
        try {
            while (!closed) {
                byte[] raw = wsReadBinary();
                if (raw == null) break;
                if (aead != null) {
                    raw = aead.open(raw);
                }
                lastRecvNanos.set(System.nanoTime());
                if (raw.length < 10) break;
                int type = raw[0] & 0xFF;
                int id = ((raw[1] & 0xFF) << 24) | ((raw[2] & 0xFF) << 16) | ((raw[3] & 0xFF) << 8) | (raw[4] & 0xFF);
                int dlen = ((raw[5] & 0xFF) << 24) | ((raw[6] & 0xFF) << 16) | ((raw[7] & 0xFF) << 8) | (raw[8] & 0xFF);
                int plen = raw[9] & 0xFF;
                if (dlen < 0 || 10 + dlen + plen > raw.length) break;

                if (type == MUX_PING) {
                    try { sendMuxFrame(MUX_PONG, 0, raw, 0, 0, 0); } catch (IOException ignored) {}
                } else if (type == MUX_PONG) {
                    // lastRecvNanos already updated
                } else if (type == MUX_OPEN_OK) {
                    MuxSocket s = streams.get(id);
                    if (s != null) s.completeOpen(true);
                } else if (type == MUX_DATA) {
                    if (dlen > 0) {
                        recentBytes.addAndGet(dlen);
                        lastActivityNanos.set(System.nanoTime());
                    }
                    MuxSocket s = streams.get(id);
                    if (s != null && dlen > 0) {
                        byte[] copy = new byte[dlen];
                        System.arraycopy(raw, 10, copy, 0, dlen);
                        s.pushData(copy);
                    }
                } else if (type == MUX_FIN) {
                    MuxSocket s = streams.get(id);
                    if (s != null) s.markRemoteFin();
                } else if (type == MUX_CLOSE) {
                    MuxSocket s = streams.remove(id);
                    if (s != null) {
                        activeStreams.decrementAndGet();
                        s.forceClose();
                    }
                } else if (type == MUX_WINDOW && dlen >= 4) {
                    int delta = ((raw[10] & 0xFF) << 24) | ((raw[11] & 0xFF) << 16) | ((raw[12] & 0xFF) << 8) | (raw[13] & 0xFF);
                    MuxSocket s = streams.get(id);
                    if (s != null && delta > 0) s.addWindow(delta);
                }
            }
        } catch (IOException ignored) {
        } finally {
            close();
        }
    }

    private void keepaliveLoop() {
        try {
            while (!closed) {
                Thread.sleep(20000);
                if (closed) return;
                long sent = System.nanoTime();
                sendMuxFrame(MUX_PING, 0, new byte[0], 0, 0, 0);
                Thread.sleep(8000);
                if (!closed && lastRecvNanos.get() < sent) {
                    close();
                    return;
                }
            }
        } catch (Exception ignored) {
            close();
        }
    }

    Socket openStream(String dst, int timeoutMs) throws IOException {
        if (closed) throw new IOException("Mux closed");
        int id = nextId.incrementAndGet();
        MuxSocket s = new MuxSocket(id);
        streams.put(id, s);
        activeStreams.incrementAndGet();
        if (closed) {
            if (streams.remove(id) != null) activeStreams.decrementAndGet();
            throw new IOException("Mux closed");
        }
        byte[] dstBytes = dst.getBytes(StandardCharsets.UTF_8);
        try {
            sendMuxFrame(MUX_OPEN, id, dstBytes, 0, dstBytes.length, 0);
        } catch (IOException ex) {
            if (streams.remove(id) != null) activeStreams.decrementAndGet();
            s.forceClose();
            throw ex;
        }
        if (!s.awaitOpen(timeoutMs)) {
            if (streams.remove(id) != null) activeStreams.decrementAndGet();
            s.forceClose();
            try { sendMuxFrame(MUX_CLOSE, id, new byte[0], 0, 0, 0); } catch (IOException ignored) {}
            throw new IOException("Mux open failed");
        }
        return s;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        synchronized (queueLock) {
            highQ.clear();
            bulkQ.clear();
            queueLock.notifyAll();
        }
        try { transport.close(); } catch (IOException ignored) {}
        for (MuxSocket s : streams.values()) s.forceClose();
        streams.clear();
        activeStreams.set(0);
    }

    private final class MuxSocket extends Socket {
        private final int id;
        private final CountDownLatch openLatch = new CountDownLatch(1);
        private volatile boolean openOk;
        private final Object recvLock = new Object();
        private final ArrayDeque<byte[]> recvQueue = new ArrayDeque<>();
        private int recvOffset;
        private boolean recvEof;
        private boolean recvClosed;
        private int consumed;
        private volatile int soTimeoutMs;

        private final Object sendLock = new Object();
        private long sendWin = INIT_WIN;
        private boolean sendClosed;
        private int frameCount;
        private final AtomicBoolean sockClosed = new AtomicBoolean(false);

        private final InputStream muxIn = new InputStream() {
            private final byte[] one = new byte[1];
            @Override public int read() throws IOException {
                int n = read(one, 0, 1);
                return n < 0 ? -1 : (one[0] & 0xFF);
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                int credit = 0;
                int copied;
                synchronized (recvLock) {
                    long deadline = soTimeoutMs > 0 ? System.nanoTime() + soTimeoutMs * 1_000_000L : 0L;
                    while (recvQueue.isEmpty() && !recvEof && !recvClosed) {
                        if (deadline > 0L) {
                            long remMs = (deadline - System.nanoTime()) / 1_000_000L;
                            if (remMs <= 0L) throw new SocketTimeoutException("Read timed out");
                            try { recvLock.wait(remMs); } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedIOException();
                            }
                        } else {
                            try { recvLock.wait(); } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedIOException();
                            }
                        }
                    }
                    if (recvQueue.isEmpty()) return -1;
                    byte[] front = recvQueue.peekFirst();
                    int avail = front.length - recvOffset;
                    copied = Math.min(len, avail);
                    System.arraycopy(front, recvOffset, b, off, copied);
                    recvOffset += copied;
                    if (recvOffset >= front.length) {
                        recvQueue.pollFirst();
                        recvOffset = 0;
                    }
                    consumed += copied;
                    if (consumed >= WIN_BATCH) {
                        credit = consumed;
                        consumed = 0;
                    }
                }
                if (credit > 0 && !sockClosed.get() && !closed) {
                    byte[] wb = new byte[]{
                        (byte) ((credit >>> 24) & 0xFF),
                        (byte) ((credit >>> 16) & 0xFF),
                        (byte) ((credit >>> 8) & 0xFF),
                        (byte) (credit & 0xFF)
                    };
                    try { sendMuxFrame(MUX_WINDOW, id, wb, 0, 4, 0); } catch (IOException ignored) {}
                }
                return copied;
            }
        };

        private final OutputStream muxOut = new OutputStream() {
            private final byte[] one = new byte[1];
            @Override public void write(int b) throws IOException {
                one[0] = (byte) b;
                write(one, 0, 1);
            }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                int pos = off;
                int rem = len;
                while (rem > 0) {
                    int n;
                    int fnum;
                    synchronized (sendLock) {
                        while (sendWin <= 0 && !sendClosed && !closed) {
                            try { sendLock.wait(); } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedIOException();
                            }
                        }
                        if (sendClosed || closed) throw new SocketException("Stream closed");
                        n = (int) Math.min(Math.min(rem, MAX_CHUNK), sendWin);
                        sendWin -= n;
                        fnum = ++frameCount;
                    }
                    sendMuxFrame(MUX_DATA, id, b, pos, n, fnum);
                    pos += n;
                    rem -= n;
                }
            }
            @Override public void flush() {}
        };

        MuxSocket(int id) { this.id = id; }

        void completeOpen(boolean ok) {
            this.openOk = ok;
            this.openLatch.countDown();
        }

        boolean awaitOpen(int timeoutMs) throws IOException {
            try {
                if (!openLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) return false;
                return openOk && !sockClosed.get();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }

        void pushData(byte[] data) {
            synchronized (recvLock) {
                if (!recvClosed) {
                    recvQueue.addLast(data);
                    recvLock.notifyAll();
                }
            }
        }

        void markRemoteFin() {
            synchronized (recvLock) {
                recvEof = true;
                recvLock.notifyAll();
            }
        }

        void addWindow(int delta) {
            synchronized (sendLock) {
                sendWin += delta;
                sendLock.notifyAll();
            }
        }

        void forceClose() {
            sockClosed.set(true);
            openLatch.countDown();
            synchronized (recvLock) {
                recvClosed = true;
                recvQueue.clear();
                recvLock.notifyAll();
            }
            synchronized (sendLock) {
                sendClosed = true;
                sendLock.notifyAll();
            }
        }

        @Override public InputStream getInputStream() { return muxIn; }
        @Override public OutputStream getOutputStream() { return muxOut; }
        @Override public void setSoTimeout(int timeout) { soTimeoutMs = timeout; }
        @Override public int getSoTimeout() { return soTimeoutMs; }
        @Override public void setTcpNoDelay(boolean on) {}
        @Override public void setKeepAlive(boolean on) {}
        @Override public boolean isClosed() { return sockClosed.get() || closed; }
        @Override public boolean isConnected() { return !isClosed(); }

        @Override
        public void shutdownOutput() throws IOException {
            synchronized (sendLock) {
                if (sendClosed) return;
                sendClosed = true;
                sendLock.notifyAll();
            }
            if (!closed) {
                try { sendMuxFrame(MUX_FIN, id, new byte[0], 0, 0, 0); } catch (IOException ignored) {}
            }
        }

        @Override
        public void close() {
            if (!sockClosed.compareAndSet(false, true)) return;
            if (streams.remove(id) != null) activeStreams.decrementAndGet();
            forceClose();
            if (!closed) {
                try { sendMuxFrame(MUX_CLOSE, id, new byte[0], 0, 0, 0); } catch (IOException ignored) {}
            }
        }
    }
}
