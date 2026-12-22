package ru.relay.app;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import javax.net.ssl.*;

/**
 * Pure-Java SSLEngine-backed Socket that splits the initial TLS ClientHello at
 * the TLS record layer (including mid-SNI multi-record splitting) or TCP segment
 * layer so mobile carrier DPI (e.g. Beeline, MTS, Megafon, Tele2) cannot drop it.
 */
final class SplitTlsSocket extends Socket {
    static final int MODE_TLS13_REC5_SPRINT_90 = 0;
    static final int MODE_TLS13_REC5_SPRINT_180 = 1;
    static final int MODE_TLS13_INTACT_SPRINT = 2;
    static final int MODE_TLS12_REC5_BEGET = 3;
    static final int MODE_TLS13_MIDSNI_SPRINT = 4;
    static final int MODE_TLS12_MIDSNI_TIMEWEB = 5;
    static final int MODE_TLS12_TCP3_FOTA = 6;
    static final int MODE_TLS13_REC5_PLAIN = 7;
    static final int MODE_COUNT = 8;

    private static final int SPLIT_NONE = 0;
    private static final int SPLIT_REC5 = 1;
    private static final int SPLIT_REC_MULTI = 2;
    private static final int SPLIT_TCP3 = 3;

    private final Socket raw;
    private final InputStream rawIn;
    private final OutputStream rawOut;
    private final SSLEngine engine;
    private final String coverSniUsed;
    private final Object engineLock = new Object();
    private final Object readLock = new Object();
    private final Object writeLock = new Object();

    private ByteBuffer netIn;
    private ByteBuffer appIn;
    private ByteBuffer netOut;
    private volatile boolean closed;
    private final InputStream tlsIn = new TlsInputStream();
    private final OutputStream tlsOut = new TlsOutputStream();

    static boolean isIpLiteral(String host) {
        return host != null && (host.contains(":") || host.matches("[0-9.]+"));
    }

    static String modeName(int mode) {
        switch (mode) {
            case MODE_TLS13_REC5_SPRINT_90: return "t0-tls13-rec5-sprint-90";
            case MODE_TLS13_REC5_SPRINT_180: return "t1-tls13-rec5-sprint-180";
            case MODE_TLS13_INTACT_SPRINT: return "t2-tls13-intact-sprint";
            case MODE_TLS12_REC5_BEGET: return "t3-tls12-rec5-beget-120";
            case MODE_TLS13_MIDSNI_SPRINT: return "t4-tls13-midsni-sprint";
            case MODE_TLS12_MIDSNI_TIMEWEB: return "t5-tls12-midsni-timeweb";
            case MODE_TLS12_TCP3_FOTA: return "t6-tls12-tcp3-fota";
            case MODE_TLS13_REC5_PLAIN: return "t7-tls13-rec5-plain";
            default: return "mode-" + mode;
        }
    }

    static String coverSniForMode(int mode) {
        switch (mode) {
            case MODE_TLS13_REC5_SPRINT_90:
            case MODE_TLS13_REC5_SPRINT_180:
            case MODE_TLS13_INTACT_SPRINT:
            case MODE_TLS13_MIDSNI_SPRINT: return "sprinthost.ru";
            case MODE_TLS12_REC5_BEGET: return "beget.com";
            case MODE_TLS12_MIDSNI_TIMEWEB: return "timeweb.ru";
            case MODE_TLS12_TCP3_FOTA: return "fota-cloud-dn.ospserver.net";
            default: return null;
        }
    }

    private static int splitKindForMode(int mode) {
        switch (mode) {
            case MODE_TLS13_INTACT_SPRINT: return SPLIT_NONE;
            case MODE_TLS13_MIDSNI_SPRINT:
            case MODE_TLS12_MIDSNI_TIMEWEB: return SPLIT_REC_MULTI;
            case MODE_TLS12_TCP3_FOTA: return SPLIT_TCP3;
            default: return SPLIT_REC5;
        }
    }

    private static int baseDelayForMode(int mode) {
        switch (mode) {
            case MODE_TLS13_INTACT_SPRINT: return 0;
            case MODE_TLS13_REC5_SPRINT_90: return 90;
            case MODE_TLS13_REC5_SPRINT_180: return 180;
            case MODE_TLS13_MIDSNI_SPRINT:
            case MODE_TLS12_TCP3_FOTA: return 100;
            default: return 120;
        }
    }

    private static boolean isTls12Only(int mode) {
        return mode == MODE_TLS12_REC5_BEGET
                || mode == MODE_TLS12_MIDSNI_TIMEWEB
                || mode == MODE_TLS12_TCP3_FOTA;
    }

    static boolean isModeApplicable(int mode, boolean pinned, String host) {
        if (mode == MODE_TLS13_REC5_PLAIN || mode == MODE_TLS12_TCP3_FOTA) return true;
        return pinned && isIpLiteral(host);
    }

    SplitTlsSocket(Socket raw, SSLContext ctx, String host, int port, boolean pinned, int mode, int timeoutMs)
            throws IOException {
        this(raw, ctx, host, port, pinned, mode, timeoutMs, 0);
    }

    SplitTlsSocket(Socket raw, SSLContext ctx, String host, int port, boolean pinned, int mode, int timeoutMs, int extraDelayMs)
            throws IOException {
        this.raw = raw;
        this.raw.setTcpNoDelay(true);
        this.raw.setSoTimeout(timeoutMs);
        this.rawIn = raw.getInputStream();
        this.rawOut = raw.getOutputStream();

        String coverSni = (pinned && isIpLiteral(host)) ? coverSniForMode(mode) : null;
        this.coverSniUsed = coverSni;
        String peerHost = coverSni != null ? coverSni : host;
        this.engine = ctx.createSSLEngine(peerHost, port);
        this.engine.setUseClientMode(true);

        if (isTls12Only(mode)) {
            this.engine.setEnabledProtocols(new String[]{"TLSv1.2"});
        }

        SSLParameters params = this.engine.getSSLParameters();
        if (coverSni != null) {
            params.setServerNames(Collections.singletonList(new SNIHostName(coverSni)));
            if (mode != MODE_TLS13_INTACT_SPRINT) {
                try {
                    params.setApplicationProtocols(new String[]{"http/1.1"});
                } catch (Throwable ignored) {
                    // Older Android API (<29) without SSLParameters.setApplicationProtocols
                }
            }
        }
        if (!pinned) {
            params.setEndpointIdentificationAlgorithm("HTTPS");
        }
        this.engine.setSSLParameters(params);

        SSLSession sess = this.engine.getSession();
        int pktSize = Math.max(16665, sess.getPacketBufferSize());
        int appSize = Math.max(16384, sess.getApplicationBufferSize());
        this.netIn = ByteBuffer.allocate(pktSize * 2);
        this.netIn.flip(); // empty, ready for reading
        this.appIn = ByteBuffer.allocate(appSize * 2);
        this.appIn.flip(); // empty, ready for reading
        this.netOut = ByteBuffer.allocate(pktSize * 2);

        try {
            doHandshake(mode, coverSni, extraDelayMs);
        } catch (IOException ex) {
            closeQuietly();
            throw ex;
        }
    }

    private void doHandshake(int mode, String coverSni, int extraDelayMs) throws IOException {
        ByteBuffer empty = ByteBuffer.allocate(0);
        boolean sentClientHello = false;
        int splitKind = splitKindForMode(mode);
        int delayMs = splitKind == SPLIT_NONE ? 0 : (baseDelayForMode(mode) + Math.max(0, extraDelayMs));

        engine.beginHandshake();
        SSLEngineResult.HandshakeStatus hs = engine.getHandshakeStatus();

        while (hs != SSLEngineResult.HandshakeStatus.FINISHED
                && hs != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
            switch (hs) {
                case NEED_TASK: {
                    Runnable task;
                    while ((task = engine.getDelegatedTask()) != null) task.run();
                    hs = engine.getHandshakeStatus();
                    break;
                }
                case NEED_WRAP: {
                    netOut.clear();
                    SSLEngineResult res = engine.wrap(empty, netOut);
                    if (res.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        netOut = ByteBuffer.allocate(netOut.capacity() * 2);
                        continue;
                    }
                    if (res.getStatus() == SSLEngineResult.Status.CLOSED) {
                        throw new SSLHandshakeException("TLS engine closed during handshake");
                    }
                    netOut.flip();
                    if (netOut.hasRemaining()) {
                        byte[] pkt = new byte[netOut.remaining()];
                        netOut.get(pkt);
                        if (!sentClientHello && splitKind != SPLIT_NONE && pkt.length > 10 && pkt[0] == 0x16) {
                            sentClientHello = true;
                            writeSplitClientHello(pkt, splitKind, delayMs, coverSni);
                        } else {
                            sentClientHello = true;
                            rawOut.write(pkt);
                            rawOut.flush();
                        }
                    }
                    hs = res.getHandshakeStatus();
                    break;
                }
                case NEED_UNWRAP: {
                    appIn.compact();
                    SSLEngineResult res = engine.unwrap(netIn, appIn);
                    appIn.flip();
                    if (res.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        appIn = growReadable(appIn, Math.max(appIn.capacity() * 2, engine.getSession().getApplicationBufferSize() * 2));
                        continue;
                    }
                    if (res.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                        if (readMoreNet() < 0) {
                            throw new SSLHandshakeException("EOF during TLS handshake");
                        }
                        continue;
                    }
                    if (res.getStatus() == SSLEngineResult.Status.CLOSED) {
                        throw new SSLHandshakeException("Peer closed connection during TLS handshake");
                    }
                    hs = res.getHandshakeStatus();
                    break;
                }
                default:
                    hs = engine.getHandshakeStatus();
                    break;
            }
        }
    }

    private static int indexOfBytes(byte[] hay, int off, int len, byte[] needle) {
        if (needle.length == 0 || needle.length > len) return -1;
        int limit = off + len - needle.length;
        outer:
        for (int i = off; i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i - off;
        }
        return -1;
    }

    private void writeSplitClientHello(byte[] pkt, int splitKind, int delayMs, String coverSni) throws IOException {
        if (splitKind == SPLIT_REC5 || splitKind == SPLIT_REC_MULTI) {
            int recLen = ((pkt[3] & 0xFF) << 8) | (pkt[4] & 0xFF);
            if (recLen > 9 && 5 + recLen <= pkt.length) {
                int[] cuts = new int[]{5};
                if (splitKind == SPLIT_REC_MULTI) {
                    int sniMid = -1;
                    if (coverSni != null && !coverSni.isEmpty()) {
                        byte[] needle = coverSni.getBytes(StandardCharsets.US_ASCII);
                        int idx = indexOfBytes(pkt, 5, recLen, needle);
                        if (idx > 10 && idx + needle.length < recLen) {
                            sniMid = idx + needle.length / 2;
                        }
                    }
                    if (sniMid > 5) cuts = new int[]{5, sniMid};
                    else if (recLen > 50) cuts = new int[]{5, 45};
                }
                int pos = 0;
                for (int cut : cuts) {
                    int segLen = cut - pos;
                    byte[] rec = new byte[5 + segLen];
                    rec[0] = pkt[0];
                    rec[1] = pkt[1];
                    rec[2] = pkt[2];
                    rec[3] = (byte) ((segLen >>> 8) & 0xFF);
                    rec[4] = (byte) (segLen & 0xFF);
                    System.arraycopy(pkt, 5 + pos, rec, 5, segLen);
                    rawOut.write(rec);
                    rawOut.flush();
                    sleepQuietly(delayMs);
                    pos = cut;
                }
                int rem = recLen - pos;
                int tail = pkt.length - (5 + recLen);
                byte[] last = new byte[5 + rem + tail];
                last[0] = pkt[0];
                last[1] = pkt[1];
                last[2] = pkt[2];
                last[3] = (byte) ((rem >>> 8) & 0xFF);
                last[4] = (byte) (rem & 0xFF);
                System.arraycopy(pkt, 5 + pos, last, 5, rem);
                if (tail > 0) System.arraycopy(pkt, 5 + recLen, last, 5 + rem, tail);
                rawOut.write(last);
                rawOut.flush();
                return;
            }
        }
        // TCP-level 3-segment (1B + mid-SNI + rest) or 2-byte segment split fallback
        int[] tcpCuts = new int[]{2};
        if (splitKind == SPLIT_TCP3 && coverSni != null && !coverSni.isEmpty()) {
            byte[] needle = coverSni.getBytes(StandardCharsets.US_ASCII);
            int idx = indexOfBytes(pkt, 0, pkt.length, needle);
            if (idx > 10 && idx + needle.length < pkt.length) {
                tcpCuts = new int[]{1, idx + needle.length / 2};
            }
        }
        int pos = 0;
        for (int cut : tcpCuts) {
            if (cut <= pos || cut >= pkt.length) continue;
            rawOut.write(pkt, pos, cut - pos);
            rawOut.flush();
            sleepQuietly(delayMs);
            pos = cut;
        }
        rawOut.write(pkt, pos, pkt.length - pos);
        rawOut.flush();
    }

    private static void sleepQuietly(int ms) throws IOException {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted during TLS split");
        }
    }

    private int readMoreNet() throws IOException {
        netIn.compact();
        if (!netIn.hasRemaining()) {
            netIn.flip();
            netIn = growReadable(netIn, netIn.capacity() * 2);
            netIn.compact();
        }
        int n = rawIn.read(netIn.array(), netIn.arrayOffset() + netIn.position(), netIn.remaining());
        if (n > 0) netIn.position(netIn.position() + n);
        netIn.flip();
        return n;
    }

    private static ByteBuffer growReadable(ByteBuffer buf, int newCap) {
        ByteBuffer bigger = ByteBuffer.allocate(newCap);
        bigger.put(buf);
        bigger.flip();
        return bigger;
    }

    private void drainWrapIfNeeded() throws IOException {
        synchronized (writeLock) {
            ByteBuffer empty = ByteBuffer.allocate(0);
            while (true) {
                byte[] toSend = null;
                boolean again = false;
                synchronized (engineLock) {
                    SSLEngineResult.HandshakeStatus hs = engine.getHandshakeStatus();
                    if (hs == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                        Runnable t;
                        while ((t = engine.getDelegatedTask()) != null) t.run();
                        again = true;
                    } else if (hs == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                        netOut.clear();
                        SSLEngineResult r = engine.wrap(empty, netOut);
                        if (r.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                            netOut = ByteBuffer.allocate(netOut.capacity() * 2);
                            again = true;
                        } else {
                            netOut.flip();
                            if (netOut.hasRemaining()) {
                                toSend = new byte[netOut.remaining()];
                                netOut.get(toSend);
                            }
                            again = r.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP
                                    || r.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK;
                        }
                    }
                }
                if (toSend != null) {
                    rawOut.write(toSend);
                    rawOut.flush();
                }
                if (!again) break;
            }
        }
    }

    private final class TlsInputStream extends InputStream {
        private final byte[] one = new byte[1];

        @Override
        public int read() throws IOException {
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            synchronized (readLock) {
                while (!appIn.hasRemaining()) {
                    if (closed) return -1;
                    SSLEngineResult res;
                    boolean needWrap = false;
                    synchronized (engineLock) {
                        appIn.compact();
                        res = engine.unwrap(netIn, appIn);
                        appIn.flip();
                        if (res.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                            Runnable t;
                            while ((t = engine.getDelegatedTask()) != null) t.run();
                        }
                        if (res.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                            needWrap = true;
                        }
                    }
                    if (needWrap) {
                        try { drainWrapIfNeeded(); } catch (IOException ignored) {}
                    }
                    if (res.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        appIn = growReadable(appIn, appIn.capacity() * 2);
                        continue;
                    }
                    if (res.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                        if (readMoreNet() < 0) return -1;
                        continue;
                    }
                    if (res.getStatus() == SSLEngineResult.Status.CLOSED) {
                        if (appIn.hasRemaining()) break;
                        return -1;
                    }
                    // OK with 0 app bytes (e.g. TLS 1.3 NewSessionTicket): loop to unwrap next record
                }
                int count = Math.min(len, appIn.remaining());
                appIn.get(b, off, count);
                return count;
            }
        }
    }

    private final class TlsOutputStream extends OutputStream {
        private final byte[] one = new byte[1];

        @Override
        public void write(int b) throws IOException {
            one[0] = (byte) b;
            write(one, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len == 0) return;
            if (closed) throw new SocketException("Socket closed");
            synchronized (writeLock) {
                ByteBuffer src = ByteBuffer.wrap(b, off, len);
                while (src.hasRemaining()) {
                    byte[] chunk = null;
                    synchronized (engineLock) {
                        netOut.clear();
                        SSLEngineResult res = engine.wrap(src, netOut);
                        if (res.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                            netOut = ByteBuffer.allocate(netOut.capacity() * 2);
                            continue;
                        }
                        if (res.getStatus() == SSLEngineResult.Status.CLOSED) {
                            throw new SocketException("TLS output closed");
                        }
                        if (res.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                            Runnable t;
                            while ((t = engine.getDelegatedTask()) != null) t.run();
                        }
                        netOut.flip();
                        if (netOut.hasRemaining()) {
                            chunk = new byte[netOut.remaining()];
                            netOut.get(chunk);
                        }
                    }
                    if (chunk != null) {
                        rawOut.write(chunk);
                    }
                }
            }
        }

        @Override
        public void flush() throws IOException {
            synchronized (writeLock) {
                rawOut.flush();
            }
        }
    }

    private void closeQuietly() {
        closed = true;
        try { raw.close(); } catch (IOException ignored) {}
    }

    String coverSni() { return coverSniUsed; }

    @Override public InputStream getInputStream() { return tlsIn; }
    @Override public OutputStream getOutputStream() { return tlsOut; }
    @Override public void setSoTimeout(int timeout) throws SocketException { raw.setSoTimeout(timeout); }
    @Override public int getSoTimeout() throws SocketException { return raw.getSoTimeout(); }
    @Override public void setTcpNoDelay(boolean on) throws SocketException { raw.setTcpNoDelay(on); }
    @Override public void setKeepAlive(boolean on) throws SocketException { raw.setKeepAlive(on); }
    @Override public boolean isClosed() { return closed || raw.isClosed(); }
    @Override public boolean isConnected() { return raw.isConnected(); }

    @Override
    public void shutdownOutput() throws IOException {
        synchronized (writeLock) {
            synchronized (engineLock) {
                engine.closeOutbound();
            }
            try { drainWrapIfNeeded(); } catch (IOException ignored) {}
            try { raw.shutdownOutput(); } catch (IOException ignored) {}
        }
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            synchronized (engineLock) {
                engine.closeOutbound();
            }
        } catch (Exception ignored) {}
        raw.close();
    }
}
