// android/network/src/main/java/ru/relay/app/MetaTun.java
// Java / Android API 28-36 / Relay network module
package ru.relay.app;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Userspace IPv4/IPv6 TCP + QUIC-fallback bridge for scoped Meta/Facebook TUN routes.
 * Forwards captured TCP flows via LocalProxy (HTTP CONNECT to 127.0.0.1:<port>) using
 * TLS ClientHello SNI when available, and rejects UDP with ICMP Port Unreachable so
 * Meta's mvfst/QUIC falls back to TCP immediately.
 */
final class MetaTun implements Closeable {
    private static final int MTU = 1500;
    private static final int IPV4_MSS = MTU - 40;
    private static final int IPV6_MSS = MTU - 60;
    private static final int MAX_UPLOAD_BUF = 256 * 1024;
    private static final int MAX_IN_FLIGHT = 256 * 1024;
    private static final int MAX_OOO_SEGMENTS = 32;
    private static final int MAX_FLOWS = 256;
    private static final int SNI_MAX_BYTES = 4096;
    private static final long SNI_WAIT_MS = 150L;
    private static final int OUR_WSCALE = 7;
    private static final long ESTABLISHED_IDLE_NS = TimeUnit.MINUTES.toNanos(30);
    private static final long CLOSING_IDLE_NS = TimeUnit.SECONDS.toNanos(12);
    private static final long TIME_WAIT_NS = TimeUnit.SECONDS.toNanos(4);

    private static final int FLAG_FIN = 0x01;
    private static final int FLAG_SYN = 0x02;
    private static final int FLAG_RST = 0x04;
    private static final int FLAG_PSH = 0x08;
    private static final int FLAG_ACK = 0x10;

    private final InputStream tunIn;
    private final OutputStream tunOut;
    private final String proxyHost;
    private final int proxyPort;
    private final Object writeLock = new Object();
    private final ConcurrentHashMap<FlowKey, TcpFlow> flows = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "relay-meta-flow");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "relay-meta-timer");
        t.setDaemon(true);
        return t;
    });
    private final SecureRandom rng = new SecureRandom();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Thread reader;
    private int ipv4Id = 1;

    MetaTun(FileDescriptor fd, int proxyPort) {
        this(new FileInputStream(fd), new FileOutputStream(fd), "127.0.0.1", proxyPort);
    }

    MetaTun(InputStream in, OutputStream out, String proxyHost, int proxyPort) {
        this.tunIn = in;
        this.tunOut = out;
        this.proxyHost = proxyHost;
        this.proxyPort = proxyPort;
        this.timer.scheduleWithFixedDelay(this::tick, 100, 100, TimeUnit.MILLISECONDS);
        this.reader = new Thread(this::readLoop, "relay-meta-tun");
        this.reader.setDaemon(true);
        this.reader.start();
    }

    boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        timer.shutdownNow();
        reader.interrupt();
        for (TcpFlow flow : new ArrayList<>(flows.values())) {
            flow.abort(false);
        }
        flows.clear();
        workers.shutdownNow();
    }

    private void readLoop() {
        byte[] buf = new byte[Math.max(MTU + 64, 4096)];
        try {
            while (!closed.get()) {
                int n = tunIn.read(buf);
                if (n < 0) break;
                if (n < 20) continue;
                int ver = (buf[0] >>> 4) & 0x0F;
                if (ver == 4) {
                    handleIpv4(buf, n);
                } else if (ver == 6) {
                    handleIpv6(buf, n);
                }
            }
        } catch (IOException ignored) {
            // TUN descriptor closed on stop/reconfigure.
        } finally {
            close();
        }
    }

    private void handleIpv4(byte[] pkt, int len) {
        int ihl = (pkt[0] & 0x0F) * 4;
        if (ihl < 20 || ihl > len) return;
        int totalLen = u16(pkt, 2);
        if (totalLen < ihl || totalLen > len) return;
        int frag = u16(pkt, 6);
        if ((frag & 0x1FFF) != 0) return; // Ignore non-first fragments.
        int proto = pkt[9] & 0xFF;
        if (proto == 6) {
            byte[] src = Arrays.copyOfRange(pkt, 12, 16);
            byte[] dst = Arrays.copyOfRange(pkt, 16, 20);
            handleTcp(false, src, dst, pkt, ihl, totalLen - ihl);
        } else if (proto == 17) {
            sendIcmp4PortUnreachable(pkt, ihl, totalLen);
        }
    }

    private void handleIpv6(byte[] pkt, int len) {
        if (len < 40) return;
        int payloadLen = u16(pkt, 4);
        int totalLen = 40 + payloadLen;
        if (totalLen > len) return;
        int next = pkt[6] & 0xFF;
        int off = 40;
        // Walk standard IPv6 extension headers with strict bounds checks.
        for (int hops = 0; hops < 8; hops++) {
            if (next == 6 || next == 17) break;
            if (next == 0 || next == 43 || next == 60) {
                if (off + 8 > totalLen) return;
                int extLen = ((pkt[off + 1] & 0xFF) + 1) * 8;
                if (off + extLen > totalLen) return;
                next = pkt[off] & 0xFF;
                off += extLen;
            } else {
                return;
            }
        }
        if (next == 6) {
            byte[] src = Arrays.copyOfRange(pkt, 8, 24);
            byte[] dst = Arrays.copyOfRange(pkt, 24, 40);
            handleTcp(true, src, dst, pkt, off, totalLen - off);
        } else if (next == 17) {
            sendIcmp6PortUnreachable(pkt, totalLen);
        }
    }

    private void handleTcp(boolean ipv6, byte[] srcIp, byte[] dstIp, byte[] pkt, int tcpOff, int tcpLen) {
        if (tcpLen < 20) return;
        int srcPort = u16(pkt, tcpOff);
        int dstPort = u16(pkt, tcpOff + 2);
        if (srcPort == 0 || dstPort == 0) return;
        int seq = i32(pkt, tcpOff + 4);
        int ack = i32(pkt, tcpOff + 8);
        int dataOff = ((pkt[tcpOff + 12] >>> 4) & 0x0F) * 4;
        if (dataOff < 20 || dataOff > tcpLen) return;
        int flags = pkt[tcpOff + 13] & 0xFF;
        int win = u16(pkt, tcpOff + 14);
        int payloadOff = tcpOff + dataOff;
        int payloadLen = tcpLen - dataOff;

        FlowKey key = new FlowKey(ipv6, srcIp, srcPort, dstIp, dstPort);
        boolean isSyn = (flags & FLAG_SYN) != 0 && (flags & FLAG_ACK) == 0;
        boolean isRst = (flags & FLAG_RST) != 0;

        if (isSyn) {
            int maxMss = ipv6 ? IPV6_MSS : IPV4_MSS;
            int peerMss = maxMss;
            int peerWscale = -1;
            int optPos = tcpOff + 20;
            int optEnd = tcpOff + dataOff;
            while (optPos < optEnd) {
                int kind = pkt[optPos] & 0xFF;
                if (kind == 0) break;
                if (kind == 1) {
                    optPos++;
                    continue;
                }
                if (optPos + 1 >= optEnd) break;
                int optLen = pkt[optPos + 1] & 0xFF;
                if (optLen < 2 || optPos + optLen > optEnd) break;
                if (kind == 2 && optLen == 4) {
                    int offered = u16(pkt, optPos + 2);
                    peerMss = Math.max(536, Math.min(maxMss, offered));
                } else if (kind == 3 && optLen == 3) {
                    peerWscale = Math.min(14, pkt[optPos + 2] & 0xFF);
                }
                optPos += optLen;
            }
            TcpFlow existing = flows.get(key);
            if (existing != null) {
                if (existing.matchesInitialSyn(seq)) {
                    existing.resendSynAck();
                    return;
                }
                existing.abort(false);
                flows.remove(key, existing);
            }
            if (flows.size() >= MAX_FLOWS) {
                sendStatelessRst(key, seq, ack, flags, 1);
                return;
            }
            TcpFlow created = new TcpFlow(key, seq, peerMss, peerWscale, win);
            flows.put(key, created);
            created.sendSynAck();
            return;
        }

        TcpFlow flow = flows.get(key);
        if (flow == null) {
            if (!isRst) {
                int segLen = payloadLen + ((flags & FLAG_FIN) != 0 ? 1 : 0);
                sendStatelessRst(key, seq, ack, flags, segLen);
            }
            return;
        }
        flow.onPacket(seq, ack, flags, win, pkt, payloadOff, payloadLen);
    }

    private void tick() {
        if (closed.get()) return;
        long now = System.nanoTime();
        for (TcpFlow flow : flows.values()) {
            flow.onTick(now);
        }
    }

    private void sendStatelessRst(FlowKey key, int segSeq, int segAck, int flags, int segLen) {
        if ((flags & FLAG_ACK) != 0) {
            writeTcpPacket(key, segAck, 0, FLAG_RST, 0, null, null, 0, 0);
        } else {
            writeTcpPacket(key, 0, segSeq + Math.max(1, segLen), FLAG_RST | FLAG_ACK, 0, null, null, 0, 0);
        }
    }

    private void sendIcmp4PortUnreachable(byte[] orig, int ihl, int origLen) {
        int quoteLen = Math.min(origLen, ihl + 8);
        int icmpLen = 8 + quoteLen;
        int totalLen = 20 + icmpLen;
        byte[] out = new byte[totalLen];
        out[0] = 0x45;
        put16(out, 2, totalLen);
        int id;
        synchronized (writeLock) {
            id = ipv4Id++ & 0xFFFF;
        }
        put16(out, 4, id);
        out[6] = 0x40; // DF
        out[8] = 64;   // TTL
        out[9] = 1;    // ICMP
        // Src = original Dst, Dst = original Src
        System.arraycopy(orig, 16, out, 12, 4);
        System.arraycopy(orig, 12, out, 16, 4);
        put16(out, 10, checksum(out, 0, 20, 0));

        out[20] = 3; // Destination Unreachable
        out[21] = 3; // Port Unreachable
        System.arraycopy(orig, 0, out, 28, quoteLen);
        put16(out, 22, checksum(out, 20, icmpLen, 0));
        writeRawPacket(out, totalLen);
    }

    private void sendIcmp6PortUnreachable(byte[] orig, int origLen) {
        int quoteLen = Math.min(origLen, 1280 - 40 - 8);
        int icmpLen = 8 + quoteLen;
        int totalLen = 40 + icmpLen;
        byte[] out = new byte[totalLen];
        out[0] = 0x60;
        put16(out, 4, icmpLen);
        out[6] = 58; // ICMPv6
        out[7] = 64; // Hop Limit
        System.arraycopy(orig, 24, out, 8, 16);
        System.arraycopy(orig, 8, out, 24, 16);

        out[40] = 1; // Destination Unreachable
        out[41] = 4; // Port Unreachable
        System.arraycopy(orig, 0, out, 48, quoteLen);
        int pseudo = ipv6PseudoSum(out, 8, 24, 58, icmpLen);
        put16(out, 42, checksum(out, 40, icmpLen, pseudo));
        writeRawPacket(out, totalLen);
    }

    private void writeTcpPacket(FlowKey key, int seq, int ack, int flags, int win,
                                byte[] options, byte[] data, int dataOff, int dataLen) {
        int optLen = options == null ? 0 : options.length;
        int tcpHdrLen = 20 + optLen;
        int tcpLen = tcpHdrLen + dataLen;
        if (!key.ipv6) {
            int totalLen = 20 + tcpLen;
            byte[] out = new byte[totalLen];
            out[0] = 0x45;
            put16(out, 2, totalLen);
            int id;
            synchronized (writeLock) {
                id = ipv4Id++ & 0xFFFF;
            }
            put16(out, 4, id);
            out[6] = 0x40;
            out[8] = 64;
            out[9] = 6; // TCP
            // Reverse direction: packet comes FROM dstIp:dstPort TO srcIp:srcPort
            System.arraycopy(key.dstIp, 0, out, 12, 4);
            System.arraycopy(key.srcIp, 0, out, 16, 4);
            put16(out, 10, checksum(out, 0, 20, 0));

            put16(out, 20, key.dstPort);
            put16(out, 22, key.srcPort);
            put32(out, 24, seq);
            put32(out, 28, ack);
            out[32] = (byte) ((tcpHdrLen / 4) << 4);
            out[33] = (byte) flags;
            put16(out, 34, win);
            if (optLen > 0) System.arraycopy(options, 0, out, 40, optLen);
            if (dataLen > 0) System.arraycopy(data, dataOff, out, 20 + tcpHdrLen, dataLen);

            int pseudo = ipv4PseudoSum(out, 12, 16, 6, tcpLen);
            put16(out, 36, checksum(out, 20, tcpLen, pseudo));
            writeRawPacket(out, totalLen);
        } else {
            int totalLen = 40 + tcpLen;
            byte[] out = new byte[totalLen];
            out[0] = 0x60;
            put16(out, 4, tcpLen);
            out[6] = 6; // TCP
            out[7] = 64;
            System.arraycopy(key.dstIp, 0, out, 8, 16);
            System.arraycopy(key.srcIp, 0, out, 24, 16);

            put16(out, 40, key.dstPort);
            put16(out, 42, key.srcPort);
            put32(out, 44, seq);
            put32(out, 48, ack);
            out[52] = (byte) ((tcpHdrLen / 4) << 4);
            out[53] = (byte) flags;
            put16(out, 54, win);
            if (optLen > 0) System.arraycopy(options, 0, out, 60, optLen);
            if (dataLen > 0) System.arraycopy(data, dataOff, out, 40 + tcpHdrLen, dataLen);

            int pseudo = ipv6PseudoSum(out, 8, 24, 6, tcpLen);
            put16(out, 56, checksum(out, 40, tcpLen, pseudo));
            writeRawPacket(out, totalLen);
        }
    }

    private void writeRawPacket(byte[] pkt, int len) {
        if (closed.get()) return;
        synchronized (writeLock) {
            if (closed.get()) return;
            try {
                tunOut.write(pkt, 0, len);
            } catch (IOException ignored) {
                // Handled by readLoop exit.
            }
        }
    }

    private static final class SentSeg {
        final int seq;
        final int flags;
        final byte[] options;
        byte[] data;
        int off;
        int len;
        final int seqLen; // len + (SYN/FIN ? 1 : 0)
        long sentNanos;
        int retries;

        SentSeg(int seq, int flags, byte[] options, byte[] data, int off, int len, int seqLen, long now) {
            this.seq = seq;
            this.flags = flags;
            this.options = options;
            this.data = data;
            this.off = off;
            this.len = len;
            this.seqLen = seqLen;
            this.sentNanos = now;
        }
    }

    private final class TcpFlow {
        private static final int ST_SYN_RCVD = 0;
        private static final int ST_ESTABLISHED = 1;
        private static final int ST_CLOSE_WAIT = 2;
        private static final int ST_FIN_WAIT_1 = 3;
        private static final int ST_FIN_WAIT_2 = 4;
        private static final int ST_CLOSING = 5;
        private static final int ST_LAST_ACK = 6;
        private static final int ST_TIME_WAIT = 7;
        private static final int ST_CLOSED = 8;

        final FlowKey key;
        final int initialClientSeq;
        final int peerMss;
        final int peerWscale;
        final int ourWscale;
        final byte[] synAckOptions;

        int state = ST_SYN_RCVD;
        int rcvNxt;
        int sndUna;
        int sndNxt;
        long peerWin;
        int dupAckCount;
        long lastActivityNanos = System.nanoTime();
        long timeWaitStartNanos;
        long zeroWinSinceNanos;
        boolean clientFinReceived;
        boolean serverFinQueued;
        boolean dialStarted;
        boolean upstreamConnected;
        boolean uploadEofSent;
        boolean lastAdvertisedLowWin;

        // Upload buffering (client -> upstream)
        final ArrayDeque<byte[]> uploadQueue = new ArrayDeque<>();
        int uploadBytes;
        final ByteArrayOutputStream sniBuf = new ByteArrayOutputStream(512);
        long establishedAtNanos;

        // Out-of-order client segments (seq relative to rcvNxt via modular comparison)
        final TreeMap<Integer, byte[]> ooo = new TreeMap<>(MetaTun::seqCompare);
        int oooBytes;
        boolean oooFin;
        int oooFinSeq;

        // Unacked server -> client segments
        final ArrayDeque<SentSeg> unacked = new ArrayDeque<>();
        volatile Socket upstream;

        TcpFlow(FlowKey key, int synSeq, int peerMss, int offeredWscale, int initialWin) {
            this.key = key;
            this.initialClientSeq = synSeq;
            this.rcvNxt = synSeq + 1;
            this.peerMss = peerMss;
            this.peerWin = initialWin & 0xFFFFL;
            if (offeredWscale >= 0) {
                this.peerWscale = offeredWscale;
                this.ourWscale = OUR_WSCALE;
                this.synAckOptions = new byte[]{
                    2, 4, (byte) (peerMss >>> 8), (byte) peerMss,
                    1, 3, 3, (byte) OUR_WSCALE
                };
            } else {
                this.peerWscale = 0;
                this.ourWscale = 0;
                this.synAckOptions = new byte[]{
                    2, 4, (byte) (peerMss >>> 8), (byte) peerMss
                };
            }
            int iss = rng.nextInt();
            this.sndUna = iss;
            this.sndNxt = iss;
        }

        synchronized boolean matchesInitialSyn(int seq) {
            return state == ST_SYN_RCVD && seq == initialClientSeq;
        }

        synchronized void sendSynAck() {
            if (state != ST_SYN_RCVD || !unacked.isEmpty()) return;
            long now = System.nanoTime();
            int seq = sndNxt;
            sndNxt = seq + 1;
            SentSeg seg = new SentSeg(seq, FLAG_SYN | FLAG_ACK, synAckOptions, null, 0, 0, 1, now);
            unacked.addLast(seg);
            // RFC 7323: SYN-ACK window field is always unscaled.
            int synWin = Math.min(MAX_UPLOAD_BUF, 65535);
            writeTcpPacket(key, seq, rcvNxt, seg.flags, synWin, synAckOptions, null, 0, 0);
        }

        synchronized void resendSynAck() {
            if (state != ST_SYN_RCVD || unacked.isEmpty()) return;
            SentSeg head = unacked.peekFirst();
            head.sentNanos = System.nanoTime();
            int synWin = Math.min(MAX_UPLOAD_BUF, 65535);
            writeTcpPacket(key, head.seq, rcvNxt, head.flags, synWin, synAckOptions, null, 0, 0);
        }

        private int advertisedWinLocked() {
            int free = Math.max(0, MAX_UPLOAD_BUF - uploadBytes - oooBytes);
            int scaled = free >>> ourWscale;
            if (scaled > 65535) scaled = 65535;
            lastAdvertisedLowWin = free < peerMss * 2;
            return scaled;
        }

        synchronized void onPacket(int seq, int ack, int flags, int rawWin,
                                   byte[] pkt, int payloadOff, int payloadLen) {
            if (state == ST_CLOSED) return;
            lastActivityNanos = System.nanoTime();

            if ((flags & FLAG_RST) != 0) {
                abort(false);
                return;
            }

            // Update peer send window (scaled once past SYN-ACK).
            if ((flags & FLAG_ACK) != 0) {
                long prevWin = peerWin;
                long nextWin = (state == ST_SYN_RCVD) ? (rawWin & 0xFFFFL) : ((rawWin & 0xFFFFL) << peerWscale);
                boolean reopened = prevWin == 0 && nextWin > 0;
                peerWin = nextWin;
                if (peerWin > 0) zeroWinSinceNanos = 0;
                else if (zeroWinSinceNanos == 0) zeroWinSinceNanos = lastActivityNanos;

                if (seqAfter(ack, sndUna) && !seqAfter(ack, sndNxt)) {
                    sndUna = ack;
                    dupAckCount = 0;
                    acknowledgeLocked(ack);
                    if (state == ST_SYN_RCVD) {
                        state = ST_ESTABLISHED;
                        establishedAtNanos = lastActivityNanos;
                        peerWin = (rawWin & 0xFFFFL) << peerWscale;
                    } else if (state == ST_FIN_WAIT_1 && unacked.isEmpty()) {
                        state = ST_FIN_WAIT_2;
                    } else if (state == ST_CLOSING && unacked.isEmpty()) {
                        enterTimeWaitLocked(lastActivityNanos);
                    } else if (state == ST_LAST_ACK && unacked.isEmpty()) {
                        finishClosedLocked();
                        return;
                    }
                    notifyAll();
                } else if (ack == sndUna && nextWin == prevWin && payloadLen == 0
                        && (flags & FLAG_FIN) == 0 && !unacked.isEmpty()) {
                    dupAckCount++;
                    if (dupAckCount == 3) {
                        SentSeg head = unacked.peekFirst();
                        if (head != null) {
                            head.sentNanos = lastActivityNanos;
                            int w = (head.flags & FLAG_SYN) != 0 ? Math.min(MAX_UPLOAD_BUF, 65535) : advertisedWinLocked();
                            writeTcpPacket(key, head.seq, rcvNxt, head.flags, w, head.options, head.data, head.off, head.len);
                        }
                    }
                }
                if (reopened) notifyAll();
            }

            if (state == ST_SYN_RCVD || state == ST_TIME_WAIT) {
                if (state == ST_TIME_WAIT && ((flags & FLAG_FIN) != 0 || payloadLen > 0)) {
                    writeTcpPacket(key, sndNxt, rcvNxt, FLAG_ACK, advertisedWinLocked(), null, null, 0, 0);
                }
                return;
            }

            boolean hasFin = (flags & FLAG_FIN) != 0;
            boolean progressed = false;

            if (payloadLen > 0) {
                progressed = acceptPayloadLocked(seq, pkt, payloadOff, payloadLen);
            }
            if (hasFin && !clientFinReceived) {
                int finSeq = seq + payloadLen;
                if (finSeq == rcvNxt) {
                    rcvNxt++;
                    clientFinReceived = true;
                    progressed = true;
                    onClientFinLocked();
                } else if (seqAfter(finSeq, rcvNxt)) {
                    oooFin = true;
                    oooFinSeq = finSeq;
                }
            }
            if (progressed && oooFin && !clientFinReceived && oooFinSeq == rcvNxt) {
                oooFin = false;
                rcvNxt++;
                clientFinReceived = true;
                onClientFinLocked();
            }

            if (progressed || payloadLen > 0 || hasFin) {
                writeTcpPacket(key, sndNxt, rcvNxt, FLAG_ACK, advertisedWinLocked(), null, null, 0, 0);
            }

            maybeStartDialLocked(lastActivityNanos);
        }

        private boolean acceptPayloadLocked(int seq, byte[] pkt, int off, int len) {
            if (clientFinReceived) return false;
            int diff = seq - rcvNxt;
            if (diff <= 0) {
                int overlap = -diff;
                if (overlap >= len) return false; // Pure duplicate retransmit.
                int takeOff = off + overlap;
                int takeLen = len - overlap;
                appendInOrderLocked(pkt, takeOff, takeLen);
                drainOooLocked();
                return true;
            }
            // Out-of-order future segment within receive window.
            if (diff + len <= MAX_UPLOAD_BUF && ooo.size() < MAX_OOO_SEGMENTS && oooBytes + len <= MAX_UPLOAD_BUF) {
                byte[] existing = ooo.get(seq);
                if (existing == null || existing.length < len) {
                    if (existing != null) oooBytes -= existing.length;
                    byte[] copy = Arrays.copyOfRange(pkt, off, off + len);
                    ooo.put(seq, copy);
                    oooBytes += len;
                }
            }
            return false;
        }

        private void appendInOrderLocked(byte[] pkt, int off, int len) {
            rcvNxt += len;
            if (!dialStarted) {
                sniBuf.write(pkt, off, len);
                uploadBytes += len;
            } else {
                byte[] copy = Arrays.copyOfRange(pkt, off, off + len);
                uploadQueue.addLast(copy);
                uploadBytes += len;
                notifyAll();
            }
        }

        private void drainOooLocked() {
            while (!ooo.isEmpty()) {
                Map.Entry<Integer, byte[]> first = ooo.firstEntry();
                int s = first.getKey();
                byte[] d = first.getValue();
                int diff = s - rcvNxt;
                if (diff > 0) break;
                ooo.remove(s);
                oooBytes -= d.length;
                int overlap = -diff;
                if (overlap < d.length) {
                    appendInOrderLocked(d, overlap, d.length - overlap);
                }
            }
        }

        private void onClientFinLocked() {
            if (state == ST_ESTABLISHED) {
                state = ST_CLOSE_WAIT;
            } else if (state == ST_FIN_WAIT_1) {
                state = unacked.isEmpty() ? ST_TIME_WAIT : ST_CLOSING;
                if (state == ST_TIME_WAIT) enterTimeWaitLocked(System.nanoTime());
            } else if (state == ST_FIN_WAIT_2) {
                enterTimeWaitLocked(System.nanoTime());
            }
            notifyAll();
        }

        private void maybeStartDialLocked(long now) {
            if (dialStarted || state == ST_CLOSED || state == ST_TIME_WAIT) return;
            int buffered = sniBuf.size();
            boolean ready = false;
            String sni = null;
            if (buffered > 0) {
                byte[] preview = sniBuf.toByteArray();
                int expected = MetaRoutes.tlsRecordLength(preview, preview.length);
                if (expected < 0) {
                    // Not a TLS ClientHello (e.g. WCCConnectionMEM Noise/XMPP on 5222/80 or HTTP) -> dial immediately.
                    ready = true;
                } else if (preview.length >= expected || preview.length >= SNI_MAX_BYTES
                        || clientFinReceived || (now - establishedAtNanos) >= TimeUnit.MILLISECONDS.toNanos(SNI_WAIT_MS)) {
                    sni = MetaRoutes.extractTlsSni(preview, preview.length);
                    ready = true;
                }
            } else if (clientFinReceived || (establishedAtNanos > 0
                    && (now - establishedAtNanos) >= TimeUnit.MILLISECONDS.toNanos(SNI_WAIT_MS))) {
                ready = true;
            }
            if (!ready) return;
            dialStarted = true;
            byte[] initial = sniBuf.toByteArray();
            sniBuf.reset();
            if (initial.length > 0) {
                uploadQueue.addFirst(initial);
            }
            final String targetHost = (sni != null) ? sni : key.dstHost();
            try {
                workers.execute(() -> runUpstream(targetHost));
            } catch (RejectedExecutionException ex) {
                abort(true);
            }
        }

        private void acknowledgeLocked(int ack) {
            while (!unacked.isEmpty()) {
                SentSeg head = unacked.peekFirst();
                int end = head.seq + head.seqLen;
                if (!seqAfter(end, ack)) {
                    unacked.pollFirst();
                    continue;
                }
                // Partial ACK inside a data segment
                if (seqAfter(ack, head.seq) && head.len > 0 && (head.flags & FLAG_SYN) == 0) {
                    int covered = Math.min(head.len, ack - head.seq);
                    head.off += covered;
                    head.len -= covered;
                    // Adjust seq by replacing head
                    SentSeg trimmed = new SentSeg(head.seq + covered, head.flags, null,
                            head.data, head.off, head.len, head.seqLen - covered, head.sentNanos);
                    trimmed.retries = head.retries;
                    unacked.pollFirst();
                    unacked.addFirst(trimmed);
                }
                break;
            }
        }

        synchronized void onTick(long now) {
            if (state == ST_CLOSED) {
                flows.remove(key, this);
                return;
            }
            if (state == ST_TIME_WAIT) {
                if (now - timeWaitStartNanos >= TIME_WAIT_NS) {
                    finishClosedLocked();
                }
                return;
            }
            if (state == ST_ESTABLISHED && !dialStarted) {
                maybeStartDialLocked(now);
            }
            long idleLimit = (state == ST_ESTABLISHED) ? ESTABLISHED_IDLE_NS : CLOSING_IDLE_NS;
            if (now - lastActivityNanos >= idleLimit) {
                abort(state != ST_SYN_RCVD);
                return;
            }
            SentSeg head = unacked.peekFirst();
            if (head != null) {
                long rto = TimeUnit.MILLISECONDS.toNanos(Math.min(4000L, 200L << Math.min(head.retries, 5)));
                if (now - head.sentNanos >= rto) {
                    if (head.retries >= 8) {
                        abort(true);
                        return;
                    }
                    head.retries++;
                    head.sentNanos = now;
                    int w = (head.flags & FLAG_SYN) != 0 ? Math.min(MAX_UPLOAD_BUF, 65535) : advertisedWinLocked();
                    writeTcpPacket(key, head.seq, rcvNxt, head.flags, w, head.options, head.data, head.off, head.len);
                }
            } else if (peerWin == 0 && zeroWinSinceNanos > 0 && now - zeroWinSinceNanos >= TimeUnit.MILLISECONDS.toNanos(300)) {
                // Zero-window probe (keep-alive style ACK with seq-1 prompts kernel window advertisement).
                zeroWinSinceNanos = now;
                writeTcpPacket(key, sndNxt - 1, rcvNxt, FLAG_ACK, advertisedWinLocked(), null, null, 0, 0);
            }
        }

        private void runUpstream(String targetHost) {
            Socket s = null;
            try {
                s = dialLocalProxy(targetHost, key.dstPort);
                List<byte[]> initialChunks = new ArrayList<>();
                boolean initialEof = false;
                synchronized (this) {
                    if (state == ST_CLOSED || closed.get()) {
                        closeQuietly(s);
                        return;
                    }
                    upstream = s;
                    upstreamConnected = true;
                    while (!uploadQueue.isEmpty()) {
                        byte[] c = uploadQueue.pollFirst();
                        uploadBytes -= c.length;
                        initialChunks.add(c);
                    }
                    if (clientFinReceived && !uploadEofSent) {
                        uploadEofSent = true;
                        initialEof = true;
                    }
                }
                if (!initialChunks.isEmpty()) {
                    OutputStream out = s.getOutputStream();
                    for (byte[] c : initialChunks) out.write(c);
                    out.flush();
                }
                if (initialEof) {
                    try { s.shutdownOutput(); } catch (IOException ignored) {}
                } else {
                    final Socket connected = s;
                    try {
                        workers.execute(() -> uploadLoop(connected));
                    } catch (RejectedExecutionException ex) {
                        abort(true);
                        return;
                    }
                }
                downloadLoop(s);
            } catch (Exception ex) {
                abort(true);
                closeQuietly(s);
            }
        }

        private Socket dialLocalProxy(String host, int port) throws IOException {
            Socket s = new Socket(Proxy.NO_PROXY);
            try {
                s.setTcpNoDelay(true);
                s.setKeepAlive(true);
                s.connect(new InetSocketAddress(proxyHost, proxyPort), 5000);
                s.setSoTimeout(15000);
                String hp = (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
                String req = "CONNECT " + hp + " HTTP/1.1\r\nHost: " + hp + "\r\n\r\n";
                OutputStream out = s.getOutputStream();
                out.write(req.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                InputStream in = s.getInputStream();
                String status = readHttpLine(in);
                if (!status.matches("HTTP/1\\.[01] 200.*")) {
                    throw new IOException("Proxy CONNECT rejected: " + status);
                }
                skipHttpHeaders(in);
                s.setSoTimeout(0);
                return s;
            } catch (IOException ex) {
                closeQuietly(s);
                throw ex;
            }
        }

        private void uploadLoop(Socket s) {
            try {
                OutputStream out = s.getOutputStream();
                for (;;) {
                    byte[] chunk;
                    boolean sendEof = false;
                    boolean sendWinUpdate = false;
                    synchronized (this) {
                        while (uploadQueue.isEmpty() && !clientFinReceived
                                && state != ST_CLOSED && state != ST_TIME_WAIT && !closed.get()) {
                            wait();
                        }
                        if (state == ST_CLOSED || state == ST_TIME_WAIT || closed.get()) return;
                        chunk = uploadQueue.pollFirst();
                        if (chunk != null) {
                            uploadBytes -= chunk.length;
                            int free = MAX_UPLOAD_BUF - uploadBytes - oooBytes;
                            if (lastAdvertisedLowWin && free >= MAX_UPLOAD_BUF / 2) {
                                sendWinUpdate = true;
                            }
                        } else if (clientFinReceived && !uploadEofSent) {
                            uploadEofSent = true;
                            sendEof = true;
                        } else {
                            return;
                        }
                    }
                    if (chunk != null) {
                        out.write(chunk);
                        out.flush();
                        if (sendWinUpdate) {
                            synchronized (this) {
                                if (state != ST_CLOSED && state != ST_TIME_WAIT) {
                                    writeTcpPacket(key, sndNxt, rcvNxt, FLAG_ACK, advertisedWinLocked(), null, null, 0, 0);
                                }
                            }
                        }
                    } else if (sendEof) {
                        try { s.shutdownOutput(); } catch (IOException ignored) {}
                        return;
                    }
                }
            } catch (Exception ex) {
                abort(true);
            }
        }

        private void downloadLoop(Socket s) {
            byte[] buf = new byte[32768];
            try {
                InputStream in = s.getInputStream();
                for (;;) {
                    int n = in.read(buf);
                    if (n < 0) break;
                    if (n == 0) continue;
                    int pos = 0;
                    while (pos < n) {
                        int segLen;
                        int segSeq;
                        int ackNum;
                        int advWin;
                        byte[] payload;
                        synchronized (this) {
                            while (!closed.get() && state != ST_CLOSED && state != ST_TIME_WAIT) {
                                long inFlight = (sndNxt - sndUna) & 0xFFFFFFFFL;
                                long avail = Math.min(peerWin, MAX_IN_FLIGHT) - inFlight;
                                if (avail > 0) break;
                                wait(250);
                            }
                            if (closed.get() || state == ST_CLOSED || state == ST_TIME_WAIT) return;
                            long inFlight = (sndNxt - sndUna) & 0xFFFFFFFFL;
                            long avail = Math.min(peerWin, MAX_IN_FLIGHT) - inFlight;
                            segLen = (int) Math.min(Math.min(n - pos, peerMss), Math.max(1L, avail));
                            payload = Arrays.copyOfRange(buf, pos, pos + segLen);
                            segSeq = sndNxt;
                            sndNxt = segSeq + segLen;
                            ackNum = rcvNxt;
                            advWin = advertisedWinLocked();
                            long now = System.nanoTime();
                            lastActivityNanos = now;
                            int fl = FLAG_ACK | ((pos + segLen == n) ? FLAG_PSH : 0);
                            unacked.addLast(new SentSeg(segSeq, fl, null, payload, 0, segLen, segLen, now));
                            writeTcpPacket(key, segSeq, ackNum, fl, advWin, null, payload, 0, segLen);
                        }
                        pos += segLen;
                    }
                }
                sendServerFin();
            } catch (Exception ex) {
                synchronized (this) {
                    if (state != ST_CLOSED && state != ST_TIME_WAIT && !serverFinQueued) {
                        abort(true);
                    }
                }
            }
        }

        private synchronized void sendServerFin() {
            if (state == ST_CLOSED || state == ST_TIME_WAIT || serverFinQueued) return;
            serverFinQueued = true;
            long now = System.nanoTime();
            lastActivityNanos = now;
            int seq = sndNxt;
            sndNxt = seq + 1;
            int fl = FLAG_FIN | FLAG_ACK;
            unacked.addLast(new SentSeg(seq, fl, null, null, 0, 0, 1, now));
            if (state == ST_ESTABLISHED) state = ST_FIN_WAIT_1;
            else if (state == ST_CLOSE_WAIT) state = ST_LAST_ACK;
            writeTcpPacket(key, seq, rcvNxt, fl, advertisedWinLocked(), null, null, 0, 0);
        }

        private void enterTimeWaitLocked(long now) {
            state = ST_TIME_WAIT;
            timeWaitStartNanos = now;
            unacked.clear();
            uploadQueue.clear();
            ooo.clear();
            oooBytes = 0;
            uploadBytes = 0;
            closeQuietly(upstream);
            upstream = null;
            notifyAll();
        }

        private void finishClosedLocked() {
            state = ST_CLOSED;
            unacked.clear();
            uploadQueue.clear();
            ooo.clear();
            oooBytes = 0;
            uploadBytes = 0;
            closeQuietly(upstream);
            upstream = null;
            flows.remove(key, this);
            notifyAll();
        }

        synchronized void abort(boolean sendRst) {
            if (state == ST_CLOSED) return;
            if (sendRst) {
                writeTcpPacket(key, sndNxt, rcvNxt, FLAG_RST | FLAG_ACK, 0, null, null, 0, 0);
            }
            finishClosedLocked();
        }
    }

    static final class FlowKey {
        final boolean ipv6;
        final byte[] srcIp;
        final int srcPort;
        final byte[] dstIp;
        final int dstPort;
        private final int hash;

        FlowKey(boolean ipv6, byte[] srcIp, int srcPort, byte[] dstIp, int dstPort) {
            this.ipv6 = ipv6;
            this.srcIp = srcIp;
            this.srcPort = srcPort;
            this.dstIp = dstIp;
            this.dstPort = dstPort;
            int h = ipv6 ? 1 : 0;
            h = 31 * h + Arrays.hashCode(srcIp);
            h = 31 * h + srcPort;
            h = 31 * h + Arrays.hashCode(dstIp);
            h = 31 * h + dstPort;
            this.hash = h;
        }

        String dstHost() {
            try {
                return InetAddress.getByAddress(dstIp).getHostAddress();
            } catch (UnknownHostException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FlowKey)) return false;
            FlowKey k = (FlowKey) o;
            return ipv6 == k.ipv6 && srcPort == k.srcPort && dstPort == k.dstPort
                    && Arrays.equals(srcIp, k.srcIp) && Arrays.equals(dstIp, k.dstIp);
        }
    }

    private static boolean seqAfter(int a, int b) { return (a - b) > 0; }
    private static int seqCompare(int a, int b) { return Integer.compare(a - b, 0); }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int i32(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static void put16(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    static int ipv4PseudoSum(byte[] buf, int srcOff, int dstOff, int proto, int len) {
        int sum = 0;
        sum += u16(buf, srcOff) + u16(buf, srcOff + 2);
        sum += u16(buf, dstOff) + u16(buf, dstOff + 2);
        sum += proto + len;
        return sum;
    }

    static int ipv6PseudoSum(byte[] buf, int srcOff, int dstOff, int proto, int len) {
        int sum = 0;
        for (int i = 0; i < 16; i += 2) sum += u16(buf, srcOff + i);
        for (int i = 0; i < 16; i += 2) sum += u16(buf, dstOff + i);
        sum += (len >>> 16) + (len & 0xFFFF) + proto;
        return sum;
    }

    static int checksum(byte[] buf, int off, int len, int initialSum) {
        long sum = initialSum & 0xFFFFFFFFL;
        int end = off + len;
        int p = off;
        while (p + 1 < end) {
            sum += ((buf[p] & 0xFF) << 8) | (buf[p + 1] & 0xFF);
            p += 2;
        }
        if (p < end) {
            sum += (buf[p] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        return (~(int) sum) & 0xFFFF;
    }

    static String readHttpLine(InputStream in) throws IOException {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 8192; i++) {
            int b = in.read();
            if (b < 0) throw new EOFException();
            if (b == 10) return text.toString();
            if (b != 13) text.append((char) b);
        }
        throw new IOException("Header too long");
    }

    static void skipHttpHeaders(InputStream in) throws IOException {
        for (int i = 0; i < 100; i++) {
            if (readHttpLine(in).isEmpty()) return;
        }
        throw new IOException("Too many headers");
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (IOException ignored) {}
    }
}
