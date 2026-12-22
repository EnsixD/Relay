package ru.relay.app;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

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

    private static final int INIT_WIN = 1024 * 1024;
    private static final int WIN_BATCH = 256 * 1024;
    private static final int MAX_CHUNK = 32 * 1024;
    private static final int MAX_FRAME = 131072;

    static final class UnsupportedMuxException extends IOException {
        UnsupportedMuxException(String msg) { super(msg); }
    }

    private final Socket transport;
    private final DataInputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();
    private final SecureRandom rng = new SecureRandom();
    private final ConcurrentHashMap<Integer, MuxSocket> streams = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(0);
    private final AtomicLong lastRecvNanos = new AtomicLong(System.nanoTime());
    private volatile boolean closed;

    MuxClient(Socket tlsSocket, String hostHeader, String authHeader) throws IOException {
        this.transport = tlsSocket;
        this.transport.setTcpNoDelay(true);
        this.transport.setSoTimeout(6000);
        this.in = new DataInputStream(new BufferedInputStream(tlsSocket.getInputStream(), 65536));
        this.out = tlsSocket.getOutputStream();

        byte[] keyBytes = new byte[16];
        rng.nextBytes(keyBytes);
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

        Thread reader = new Thread(this::readLoop, "relay-mux-read");
        reader.setDaemon(true);
        reader.start();

        Thread ka = new Thread(this::keepaliveLoop, "relay-mux-ka");
        ka.setDaemon(true);
        ka.start();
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
        return minV + rng.nextInt(maxV - minV + 1);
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

    private void wsWriteFrame(int opcode, byte[] payload) throws IOException {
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
        byte[] mask = new byte[4];
        rng.nextBytes(mask);
        System.arraycopy(mask, 0, frame, pos, 4);
        pos += 4;
        for (int i = 0; i < plen; i++) {
            frame[pos + i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        synchronized (writeLock) {
            if (closed) throw new IOException("Mux closed");
            out.write(frame);
            out.flush();
        }
    }

    private void sendMuxFrame(int type, int streamId, byte[] data, int off, int len, int frameNum) throws IOException {
        if (closed) throw new IOException("Mux closed");
        int pad = padLenFor(type, len, frameNum);
        byte[] buf = new byte[10 + len + pad];
        buf[0] = (byte) type;
        buf[1] = (byte) ((streamId >>> 24) & 0xFF);
        buf[2] = (byte) ((streamId >>> 16) & 0xFF);
        buf[3] = (byte) ((streamId >>> 8) & 0xFF);
        buf[4] = (byte) (streamId & 0xFF);
        buf[5] = (byte) ((len >>> 24) & 0xFF);
        buf[6] = (byte) ((len >>> 16) & 0xFF);
        buf[7] = (byte) ((len >>> 8) & 0xFF);
        buf[8] = (byte) (len & 0xFF);
        buf[9] = (byte) pad;
        if (len > 0) System.arraycopy(data, off, buf, 10, len);
        if (pad > 0) {
            byte[] rp = new byte[pad];
            rng.nextBytes(rp);
            System.arraycopy(rp, 0, buf, 10 + len, pad);
        }
        try {
            wsWriteFrame(0x02, buf);
        } catch (IOException e) {
            close();
            throw e;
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
                try { wsWriteFrame(0x0A, payload); } catch (IOException ignored) {}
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
                    if (s != null) s.forceClose();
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
        if (closed) {
            streams.remove(id);
            throw new IOException("Mux closed");
        }
        byte[] dstBytes = dst.getBytes(StandardCharsets.UTF_8);
        try {
            sendMuxFrame(MUX_OPEN, id, dstBytes, 0, dstBytes.length, 0);
        } catch (IOException ex) {
            streams.remove(id);
            s.forceClose();
            throw ex;
        }
        if (!s.awaitOpen(timeoutMs)) {
            streams.remove(id);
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
        try { transport.close(); } catch (IOException ignored) {}
        for (MuxSocket s : streams.values()) s.forceClose();
        streams.clear();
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
            streams.remove(id);
            forceClose();
            if (!closed) {
                try { sendMuxFrame(MUX_CLOSE, id, new byte[0], 0, 0, 0); } catch (IOException ignored) {}
            }
        }
    }
}
