// windows/native/MetaDivert.cs
// C# / .NET 10 / Windows Relay — scoped Meta-only userspace TCP & QUIC->TCP fallback over WinDivert 2.2
using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;

namespace Relay;

/// <summary>
/// Pure-C# userspace IPv4/IPv6 TCP + ICMP/ICMPv6 Port Unreachable bridge for Meta-scoped
/// outbound packets, forwarding streams over Relay's local HTTP CONNECT proxy (127.0.0.1:port).
/// Decoupled from WinDivert so the entire protocol state machine is unit-tested without elevation.
/// </summary>
internal sealed class MetaPacketBridge : IDisposable
{
    private const int FlagFin = 0x01;
    private const int FlagSyn = 0x02;
    private const int FlagRst = 0x04;
    private const int FlagPsh = 0x08;
    private const int FlagAck = 0x10;

    private const int StSynRcvd = 1;
    private const int StEstablished = 2;
    private const int StCloseWait = 3;
    private const int StFinWait = 4;
    private const int StLastAck = 5;
    private const int StTimeWait = 6;
    private const int StClosed = 7;

    private const int MaxSessions = 512;
    private const int DefaultMss = 1400;
    private const int LocalRecvWindow = 256 * 1024;
    private const int LocalWScale = 6; // 256 KB >> 6 = 4096
    private const int MaxOooSegments = 32;
    private const int MaxSniSniffBytes = 4096;
    private const int SniSniffTimeoutMs = 150;
    private const long IdleTimeoutMs = 30L * 60L * 1000L; // persistent Messenger/MQTT sockets
    private const long HalfClosedTimeoutMs = 60L * 1000L;
    private const long TimeWaitMs = 4000L;
    private const long InitialRtoMs = 250L;
    private const long MaxRtoMs = 4000L;
    private const int MaxRetransmits = 8;

    private readonly int _proxyPort;
    private readonly Action<byte[], int, uint, uint, bool> _injectInbound;
    private readonly ConcurrentDictionary<FlowKey, TcpSession> _sessions = new();
    private readonly System.Threading.Timer _timer;
    private volatile bool _closed;
    private int _ipIdSeq = Random.Shared.Next(1, 65535);
    private int _isnSeq = Random.Shared.Next();

    internal MetaPacketBridge(int proxyPort, Action<byte[], int, uint, uint, bool> injectInbound)
    {
        _proxyPort = proxyPort;
        _injectInbound = injectInbound;
        _timer = new System.Threading.Timer(_ => SweepTimers(), null, 150, 150);
    }

    internal bool IsClosed => _closed;

    public void Dispose()
    {
        if (_closed) return;
        _closed = true;
        try { _timer.Dispose(); } catch { }
        foreach (var kv in _sessions)
        {
            if (_sessions.TryRemove(kv.Key, out var s))
                s.Abort(sendRst: false);
        }
    }

    internal void HandleOutbound(ReadOnlySpan<byte> pkt, uint ifIdx, uint subIfIdx)
    {
        if (_closed || pkt.Length < 20) return;
        int version = (pkt[0] >> 4) & 0x0F;
        if (version == 4) HandleIpv4(pkt, ifIdx, subIfIdx);
        else if (version == 6) HandleIpv6(pkt, ifIdx, subIfIdx);
    }

    private void HandleIpv4(ReadOnlySpan<byte> pkt, uint ifIdx, uint subIfIdx)
    {
        int ihl = (pkt[0] & 0x0F) * 4;
        if (ihl < 20 || pkt.Length < ihl) return;
        int totalLen = BinaryPrimitives.ReadUInt16BigEndian(pkt[2..4]);
        if (totalLen < ihl || totalLen > pkt.Length) totalLen = pkt.Length;
        byte proto = pkt[9];
        var srcIp = pkt.Slice(12, 4);
        var dstIp = pkt.Slice(16, 4);
        if (!MetaRoutes.Contains(dstIp)) return;

        if (proto == 17)
        {
            // UDP 443 (Meta QUIC/HTTP3) -> immediate ICMP Port Unreachable for instant TCP fallback
            if (totalLen >= ihl + 8)
            {
                int dstPort = BinaryPrimitives.ReadUInt16BigEndian(pkt.Slice(ihl + 2, 2));
                if (dstPort == 443)
                    SendIcmp4PortUnreachable(pkt[..totalLen], ihl, srcIp, dstIp, ifIdx, subIfIdx);
            }
            return;
        }
        if (proto != 6 || totalLen < ihl + 20) return;
        HandleTcp(false, srcIp.ToArray(), dstIp.ToArray(), pkt.Slice(ihl, totalLen - ihl), ifIdx, subIfIdx);
    }

    private void HandleIpv6(ReadOnlySpan<byte> pkt, uint ifIdx, uint subIfIdx)
    {
        if (pkt.Length < 40) return;
        int payloadLen = BinaryPrimitives.ReadUInt16BigEndian(pkt[4..6]);
        int totalLen = Math.Min(pkt.Length, 40 + payloadLen);
        byte nextHeader = pkt[6];
        var srcIp = pkt.Slice(8, 16);
        var dstIp = pkt.Slice(24, 16);
        if (!MetaRoutes.Contains(dstIp)) return;

        if (nextHeader == 17)
        {
            if (totalLen >= 48)
            {
                int dstPort = BinaryPrimitives.ReadUInt16BigEndian(pkt.Slice(42, 2));
                if (dstPort == 443)
                    SendIcmp6PortUnreachable(pkt[..totalLen], srcIp, dstIp, ifIdx, subIfIdx);
            }
            return;
        }
        if (nextHeader != 6 || totalLen < 60) return;
        HandleTcp(true, srcIp.ToArray(), dstIp.ToArray(), pkt.Slice(40, totalLen - 40), ifIdx, subIfIdx);
    }

    private void HandleTcp(bool ipv6, byte[] srcIp, byte[] dstIp, ReadOnlySpan<byte> tcp, uint ifIdx, uint subIfIdx)
    {
        int srcPort = BinaryPrimitives.ReadUInt16BigEndian(tcp[0..2]);
        int dstPort = BinaryPrimitives.ReadUInt16BigEndian(tcp[2..4]);
        uint seq = BinaryPrimitives.ReadUInt32BigEndian(tcp[4..8]);
        uint ack = BinaryPrimitives.ReadUInt32BigEndian(tcp[8..12]);
        int dataOff = ((tcp[12] >> 4) & 0x0F) * 4;
        if (dataOff < 20 || dataOff > tcp.Length) return;
        int flags = tcp[13];
        int win = BinaryPrimitives.ReadUInt16BigEndian(tcp[14..16]);
        var payload = tcp[dataOff..];

        var key = new FlowKey(ipv6, srcIp, srcPort, dstIp, dstPort);
        bool isSyn = (flags & FlagSyn) != 0 && (flags & FlagAck) == 0;
        bool isRst = (flags & FlagRst) != 0;

        if (!_sessions.TryGetValue(key, out var session))
        {
            if (isRst) return;
            if (!isSyn)
            {
                uint rstSeq = (flags & FlagAck) != 0 ? ack : 0;
                uint rstAck = unchecked(seq + (uint)payload.Length + (((flags & FlagFin) != 0) ? 1u : 0u));
                int rstFlags = (flags & FlagAck) != 0 ? FlagRst : (FlagRst | FlagAck);
                SendTcpPacket(ipv6, dstIp, dstPort, srcIp, srcPort, rstSeq, rstAck, rstFlags, 0, default, default, ifIdx, subIfIdx);
                return;
            }
            if (_sessions.Count >= MaxSessions)
            {
                SendTcpPacket(ipv6, dstIp, dstPort, srcIp, srcPort, 0, unchecked(seq + 1), FlagRst | FlagAck, 0, default, default, ifIdx, subIfIdx);
                return;
            }
            int peerMss = DefaultMss;
            int peerWScale = -1;
            ParseSynOptions(tcp.Slice(20, dataOff - 20), ref peerMss, ref peerWScale);
            uint isn = NextIsn();
            var created = new TcpSession(this, key, seq, isn, peerMss, peerWScale, win, ifIdx, subIfIdx);
            if (_sessions.TryAdd(key, created))
                created.SendSynAck();
            return;
        }

        if (isSyn && session.HandleDuplicateOrReusedSyn(seq, win, tcp.Slice(20, dataOff - 20), ifIdx, subIfIdx))
            return;

        session.OnClientPacket(seq, ack, flags, win, payload, ifIdx, subIfIdx);
    }

    private static void ParseSynOptions(ReadOnlySpan<byte> opts, ref int mss, ref int wscale)
    {
        int i = 0;
        while (i < opts.Length)
        {
            byte kind = opts[i];
            if (kind == 0) break;
            if (kind == 1) { i++; continue; }
            if (i + 1 >= opts.Length) break;
            int len = opts[i + 1];
            if (len < 2 || i + len > opts.Length) break;
            if (kind == 2 && len == 4)
            {
                int v = BinaryPrimitives.ReadUInt16BigEndian(opts.Slice(i + 2, 2));
                if (v >= 536) mss = Math.Min(DefaultMss, v);
            }
            else if (kind == 3 && len == 3)
            {
                wscale = Math.Min(14, (int)opts[i + 2]);
            }
            i += len;
        }
    }

    private uint NextIsn()
    {
        int v = Interlocked.Add(ref _isnSeq, 64000 + Random.Shared.Next(1, 32768));
        return unchecked((uint)v);
    }

    private ushort NextIpId() => unchecked((ushort)Interlocked.Increment(ref _ipIdSeq));

    private void SweepTimers()
    {
        if (_closed) return;
        long now = Environment.TickCount64;
        foreach (var kv in _sessions)
            kv.Value.OnTick(now);
    }

    private void RemoveSession(FlowKey key, TcpSession session)
    {
        _sessions.TryRemove(new KeyValuePair<FlowKey, TcpSession>(key, session));
    }

    private void SendIcmp4PortUnreachable(ReadOnlySpan<byte> orig, int origIhl, ReadOnlySpan<byte> clientIp, ReadOnlySpan<byte> metaIp, uint ifIdx, uint subIfIdx)
    {
        int quoteLen = Math.Min(orig.Length, origIhl + 8);
        int icmpLen = 8 + quoteLen;
        int totalLen = 20 + icmpLen;
        var outPkt = new byte[totalLen];
        outPkt[0] = 0x45;
        BinaryPrimitives.WriteUInt16BigEndian(outPkt.AsSpan(2, 2), (ushort)totalLen);
        BinaryPrimitives.WriteUInt16BigEndian(outPkt.AsSpan(4, 2), NextIpId());
        outPkt[6] = 0x40; // DF
        outPkt[8] = 64;   // TTL
        outPkt[9] = 1;    // ICMP
        metaIp.CopyTo(outPkt.AsSpan(12, 4));
        clientIp.CopyTo(outPkt.AsSpan(16, 4));
        BinaryPrimitives.WriteUInt16BigEndian(outPkt.AsSpan(10, 2), Checksum(outPkt.AsSpan(0, 20)));

        outPkt[20] = 3; // Destination Unreachable
        outPkt[21] = 3; // Port Unreachable
        orig[..quoteLen].CopyTo(outPkt.AsSpan(28, quoteLen));
        BinaryPrimitives.WriteUInt16BigEndian(outPkt.AsSpan(22, 2), Checksum(outPkt.AsSpan(20, icmpLen)));
        _injectInbound(outPkt, totalLen, ifIdx, subIfIdx, false);
    }

    private void SendIcmp6PortUnreachable(ReadOnlySpan<byte> orig, ReadOnlySpan<byte> clientIp, ReadOnlySpan<byte> metaIp, uint ifIdx, uint subIfIdx)
    {
        int quoteLen = Math.Min(orig.Length, 1232);
        int icmpLen = 8 + quoteLen;
        int totalLen = 40 + icmpLen;
        var outPkt = new byte[totalLen];
        outPkt[0] = 0x60;
        BinaryPrimitives.WriteUInt16BigEndian(outPkt.AsSpan(4, 2), (ushort)icmpLen);
        outPkt[6] = 58; // ICMPv6
        outPkt[7] = 64; // Hop limit
        metaIp.CopyTo(outPkt.AsSpan(8, 16));
        clientIp.CopyTo(outPkt.AsSpan(24, 16));

        outPkt[40] = 1; // Destination Unreachable
        outPkt[41] = 4; // Port Unreachable
        orig[..quoteLen].CopyTo(outPkt.AsSpan(48, quoteLen));
        BinaryPrimitives.WriteUInt16BigEndian(outPkt.AsSpan(42, 2), PseudoChecksumV6(metaIp, clientIp, 58, outPkt.AsSpan(40, icmpLen)));
        _injectInbound(outPkt, totalLen, ifIdx, subIfIdx, true);
    }

    private void SendTcpPacket(
        bool ipv6, byte[] srcIp, int srcPort, byte[] dstIp, int dstPort,
        uint seq, uint ack, int flags, int advertisedWin,
        ReadOnlySpan<byte> options, ReadOnlySpan<byte> payload,
        uint ifIdx, uint subIfIdx)
    {
        int ipHdrLen = ipv6 ? 40 : 20;
        int tcpHdrLen = 20 + options.Length;
        int tcpLen = tcpHdrLen + payload.Length;
        int totalLen = ipHdrLen + tcpLen;
        var pkt = new byte[totalLen];

        if (!ipv6)
        {
            pkt[0] = 0x45;
            BinaryPrimitives.WriteUInt16BigEndian(pkt.AsSpan(2, 2), (ushort)totalLen);
            BinaryPrimitives.WriteUInt16BigEndian(pkt.AsSpan(4, 2), NextIpId());
            pkt[6] = 0x40;
            pkt[8] = 64;
            pkt[9] = 6;
            srcIp.AsSpan(0, 4).CopyTo(pkt.AsSpan(12, 4));
            dstIp.AsSpan(0, 4).CopyTo(pkt.AsSpan(16, 4));
            BinaryPrimitives.WriteUInt16BigEndian(pkt.AsSpan(10, 2), Checksum(pkt.AsSpan(0, 20)));
        }
        else
        {
            pkt[0] = 0x60;
            BinaryPrimitives.WriteUInt16BigEndian(pkt.AsSpan(4, 2), (ushort)tcpLen);
            pkt[6] = 6;
            pkt[7] = 64;
            srcIp.AsSpan(0, 16).CopyTo(pkt.AsSpan(8, 16));
            dstIp.AsSpan(0, 16).CopyTo(pkt.AsSpan(24, 16));
        }

        var tcp = pkt.AsSpan(ipHdrLen, tcpLen);
        BinaryPrimitives.WriteUInt16BigEndian(tcp[0..2], (ushort)srcPort);
        BinaryPrimitives.WriteUInt16BigEndian(tcp[2..4], (ushort)dstPort);
        BinaryPrimitives.WriteUInt32BigEndian(tcp[4..8], seq);
        BinaryPrimitives.WriteUInt32BigEndian(tcp[8..12], ack);
        tcp[12] = (byte)((tcpHdrLen / 4) << 4);
        tcp[13] = (byte)(flags & 0xFF);
        BinaryPrimitives.WriteUInt16BigEndian(tcp[14..16], (ushort)Math.Clamp(advertisedWin, 0, 65535));
        if (!options.IsEmpty) options.CopyTo(tcp[20..]);
        if (!payload.IsEmpty) payload.CopyTo(tcp[tcpHdrLen..]);

        ushort csum = ipv6
            ? PseudoChecksumV6(srcIp, dstIp, 6, tcp)
            : PseudoChecksumV4(srcIp, dstIp, 6, tcp);
        BinaryPrimitives.WriteUInt16BigEndian(tcp[16..18], csum);

        _injectInbound(pkt, totalLen, ifIdx, subIfIdx, ipv6);
    }

    internal static ushort Checksum(ReadOnlySpan<byte> data)
    {
        uint sum = 0;
        int i = 0;
        while (i + 1 < data.Length)
        {
            sum += (uint)((data[i] << 8) | data[i + 1]);
            i += 2;
        }
        if (i < data.Length) sum += (uint)(data[i] << 8);
        while ((sum >> 16) != 0) sum = (sum & 0xFFFF) + (sum >> 16);
        return (ushort)~sum;
    }

    internal static ushort PseudoChecksumV4(ReadOnlySpan<byte> src, ReadOnlySpan<byte> dst, int proto, ReadOnlySpan<byte> payload)
    {
        uint sum = 0;
        sum += (uint)((src[0] << 8) | src[1]);
        sum += (uint)((src[2] << 8) | src[3]);
        sum += (uint)((dst[0] << 8) | dst[1]);
        sum += (uint)((dst[2] << 8) | dst[3]);
        sum += (uint)proto;
        sum += (uint)payload.Length;
        return FinishChecksum(sum, payload);
    }

    internal static ushort PseudoChecksumV6(ReadOnlySpan<byte> src, ReadOnlySpan<byte> dst, int proto, ReadOnlySpan<byte> payload)
    {
        uint sum = 0;
        for (int i = 0; i < 16; i += 2) sum += (uint)((src[i] << 8) | src[i + 1]);
        for (int i = 0; i < 16; i += 2) sum += (uint)((dst[i] << 8) | dst[i + 1]);
        sum += (uint)(payload.Length >> 16);
        sum += (uint)(payload.Length & 0xFFFF);
        sum += (uint)proto;
        return FinishChecksum(sum, payload);
    }

    private static ushort FinishChecksum(uint sum, ReadOnlySpan<byte> data)
    {
        int i = 0;
        while (i + 1 < data.Length)
        {
            sum += (uint)((data[i] << 8) | data[i + 1]);
            i += 2;
        }
        if (i < data.Length) sum += (uint)(data[i] << 8);
        while ((sum >> 16) != 0) sum = (sum & 0xFFFF) + (sum >> 16);
        return (ushort)~sum;
    }

    private static bool SeqLt(uint a, uint b) => unchecked((int)(a - b)) < 0;
    private static bool SeqLte(uint a, uint b) => unchecked((int)(a - b)) <= 0;
    private static bool SeqGt(uint a, uint b) => unchecked((int)(a - b)) > 0;
    private static int SeqDiff(uint a, uint b) => unchecked((int)(a - b));

    private readonly struct FlowKey : IEquatable<FlowKey>
    {
        public readonly bool IsV6;
        public readonly byte[] ClientIp;
        public readonly int ClientPort;
        public readonly byte[] ServerIp;
        public readonly int ServerPort;
        private readonly int _hash;

        public FlowKey(bool ipv6, byte[] clientIp, int clientPort, byte[] serverIp, int serverPort)
        {
            IsV6 = ipv6;
            ClientIp = clientIp;
            ClientPort = clientPort;
            ServerIp = serverIp;
            ServerPort = serverPort;
            var hc = new HashCode();
            hc.Add(ipv6);
            hc.AddBytes(clientIp);
            hc.Add(clientPort);
            hc.AddBytes(serverIp);
            hc.Add(serverPort);
            _hash = hc.ToHashCode();
        }

        public bool Equals(FlowKey other) =>
            IsV6 == other.IsV6 &&
            ClientPort == other.ClientPort &&
            ServerPort == other.ServerPort &&
            ClientIp.AsSpan().SequenceEqual(other.ClientIp) &&
            ServerIp.AsSpan().SequenceEqual(other.ServerIp);

        public override bool Equals(object? obj) => obj is FlowKey fk && Equals(fk);
        public override int GetHashCode() => _hash;

        public string ServerIpText => new IPAddress(ServerIp).ToString();
    }

    private sealed class SentSeg
    {
        public readonly uint Seq;
        public readonly int Flags;
        public readonly byte[] Payload;
        public readonly int SeqLen;
        public long SentAt;
        public long Rto;
        public int Retries;

        public SentSeg(uint seq, int flags, byte[] payload, long now)
        {
            Seq = seq;
            Flags = flags;
            Payload = payload;
            SeqLen = payload.Length + ((flags & FlagSyn) != 0 ? 1 : 0) + ((flags & FlagFin) != 0 ? 1 : 0);
            SentAt = now;
            Rto = InitialRtoMs;
        }
    }

    private sealed class TcpSession
    {
        private readonly MetaPacketBridge _owner;
        private readonly FlowKey _key;
        private readonly object _gate = new();
        private readonly Queue<byte[]> _uploadQueue = new();
        private readonly SortedDictionary<int, byte[]> _ooo = new();
        private readonly List<SentSeg> _retx = new();

        private uint _clientIsn;
        private uint _rcvNxt;
        private uint _sndUna;
        private uint _sndNxt;
        private int _peerMss;
        private bool _wscaleEnabled;
        private int _peerWScale;
        private int _peerWin;
        private uint _ifIdx;
        private uint _subIfIdx;

        private int _state = StSynRcvd;
        private bool _clientFin;
        private bool _serverFin;
        private bool _upstreamStarted;
        private int _dupAckCount;
        private int _uploadBuffered;
        private long _lastActivity;
        private long _establishedAt;
        private long _stateEnteredAt;
        private Socket? _upstreamSocket;

        public TcpSession(MetaPacketBridge owner, FlowKey key, uint clientSynSeq, uint serverIsn,
            int peerMss, int peerWScale, int initWin, uint ifIdx, uint subIfIdx)
        {
            _owner = owner;
            _key = key;
            _clientIsn = clientSynSeq;
            _rcvNxt = unchecked(clientSynSeq + 1);
            _sndUna = serverIsn;
            _sndNxt = serverIsn;
            _peerMss = Math.Max(536, Math.Min(DefaultMss, peerMss));
            _wscaleEnabled = peerWScale >= 0;
            _peerWScale = Math.Max(0, peerWScale);
            _peerWin = Math.Max(4096, initWin);
            _ifIdx = ifIdx;
            _subIfIdx = subIfIdx;
            _lastActivity = Environment.TickCount64;
            _stateEnteredAt = _lastActivity;
        }

        private int AdvertisedWindowLocked()
        {
            int avail = Math.Max(0, LocalRecvWindow - _uploadBuffered);
            return _wscaleEnabled ? Math.Min(65535, avail >> LocalWScale) : Math.Min(65535, avail);
        }

        public void SendSynAck()
        {
            lock (_gate)
            {
                if (_state != StSynRcvd) return;
                long now = Environment.TickCount64;
                var opts = BuildSynAckOptionsLocked();
                var seg = new SentSeg(_sndNxt, FlagSyn | FlagAck, [], now);
                _sndNxt = unchecked(_sndNxt + 1);
                _retx.Add(seg);
                _owner.SendTcpPacket(_key.IsV6, _key.ServerIp, _key.ServerPort, _key.ClientIp, _key.ClientPort,
                    seg.Seq, _rcvNxt, seg.Flags, AdvertisedWindowLocked(), opts, default, _ifIdx, _subIfIdx);
            }
        }

        private byte[] BuildSynAckOptionsLocked()
        {
            if (_wscaleEnabled)
            {
                return
                [
                    2, 4, (byte)(DefaultMss >> 8), (byte)(DefaultMss & 0xFF),
                    1,
                    3, 3, LocalWScale
                ];
            }
            return [2, 4, (byte)(DefaultMss >> 8), (byte)(DefaultMss & 0xFF)];
        }

        public bool HandleDuplicateOrReusedSyn(uint synSeq, int win, ReadOnlySpan<byte> opts, uint ifIdx, uint subIfIdx)
        {
            lock (_gate)
            {
                _ifIdx = ifIdx;
                _subIfIdx = subIfIdx;
                if (_state == StSynRcvd && synSeq == _clientIsn)
                {
                    _lastActivity = Environment.TickCount64;
                    var synOpts = BuildSynAckOptionsLocked();
                    _owner.SendTcpPacket(_key.IsV6, _key.ServerIp, _key.ServerPort, _key.ClientIp, _key.ClientPort,
                        _sndUna, _rcvNxt, FlagSyn | FlagAck, AdvertisedWindowLocked(), synOpts, default, _ifIdx, _subIfIdx);
                    return true;
                }
                if (_state == StTimeWait || _state == StClosed)
                {
                    _owner.RemoveSession(_key, this);
                    int peerMss = DefaultMss;
                    int peerWScale = -1;
                    ParseSynOptions(opts, ref peerMss, ref peerWScale);
                    var fresh = new TcpSession(_owner, _key, synSeq, _owner.NextIsn(), peerMss, peerWScale, win, ifIdx, subIfIdx);
                    if (_owner._sessions.TryAdd(_key, fresh))
                        fresh.SendSynAck();
                    return true;
                }
                return false;
            }
        }

        public void OnClientPacket(uint seq, uint ack, int flags, int rawWin, ReadOnlySpan<byte> payload, uint ifIdx, uint subIfIdx)
        {
            bool startUpstream = false;
            bool needAck = false;
            lock (_gate)
            {
                if (_state == StClosed) return;
                _ifIdx = ifIdx;
                _subIfIdx = subIfIdx;
                long now = Environment.TickCount64;
                _lastActivity = now;

                if ((flags & FlagRst) != 0)
                {
                    FinishClosedLocked();
                    return;
                }

                if ((flags & FlagAck) != 0)
                {
                    int scaledWin = _wscaleEnabled ? (rawWin << _peerWScale) : rawWin;
                    if (SeqGt(ack, _sndUna) && SeqLte(ack, _sndNxt))
                    {
                        _sndUna = ack;
                        _dupAckCount = 0;
                        _peerWin = scaledWin;
                        while (_retx.Count > 0 && SeqLte(unchecked(_retx[0].Seq + (uint)_retx[0].SeqLen), _sndUna))
                            _retx.RemoveAt(0);
                        if (_state == StSynRcvd && _sndUna == _sndNxt)
                        {
                            _state = StEstablished;
                            _establishedAt = now;
                            _stateEnteredAt = now;
                            if (_key.ServerPort != 443 && !_upstreamStarted)
                            {
                                _upstreamStarted = true;
                                startUpstream = true;
                            }
                        }
                        else if (_state == StLastAck && _sndUna == _sndNxt)
                        {
                            FinishClosedLocked();
                            return;
                        }
                        else if (_state == StFinWait && _serverFin && _clientFin && _sndUna == _sndNxt)
                        {
                            EnterTimeWaitLocked(now);
                        }
                        Monitor.PulseAll(_gate);
                    }
                    else if (ack == _sndUna)
                    {
                        if (scaledWin != _peerWin)
                        {
                            _peerWin = scaledWin;
                            Monitor.PulseAll(_gate);
                        }
                        if (payload.IsEmpty && (flags & FlagFin) == 0 && _retx.Count > 0)
                        {
                            _dupAckCount++;
                            if (_dupAckCount == 3)
                            {
                                var head = _retx[0];
                                head.SentAt = now;
                                RetransmitSegmentLocked(head);
                            }
                        }
                    }
                }

                if (_state == StTimeWait)
                {
                    if ((flags & FlagFin) != 0 || !payload.IsEmpty)
                        SendAckLocked();
                    return;
                }

                if (!payload.IsEmpty)
                {
                    if (AcceptPayloadLocked(seq, payload))
                        needAck = true;
                    else
                        needAck = true; // duplicate/OOO ACK
                }

                if ((flags & FlagFin) != 0)
                {
                    uint finSeq = unchecked(seq + (uint)payload.Length);
                    if (finSeq == _rcvNxt)
                    {
                        if (!_clientFin)
                        {
                            _clientFin = true;
                            _rcvNxt = unchecked(_rcvNxt + 1);
                            if (_state == StEstablished) { _state = StCloseWait; _stateEnteredAt = now; }
                            else if (_state == StFinWait) { EnterTimeWaitLocked(now); }
                            Monitor.PulseAll(_gate);
                        }
                        needAck = true;
                    }
                    else if (SeqGt(finSeq, _rcvNxt))
                    {
                        needAck = true;
                    }
                }

                if (!_upstreamStarted && _state is StEstablished or StCloseWait)
                {
                    if (_key.ServerPort != 443 || ShouldStartTlsUpstreamLocked())
                    {
                        _upstreamStarted = true;
                        startUpstream = true;
                    }
                }

                if (needAck) SendAckLocked();
            }

            if (startUpstream)
                _ = Task.Run(RunUpstream);
        }

        private bool AcceptPayloadLocked(uint seq, ReadOnlySpan<byte> data)
        {
            int diff = SeqDiff(seq, _rcvNxt);
            if (diff <= 0)
            {
                int skip = -diff;
                if (skip >= data.Length) return false;
                var fresh = data[skip..].ToArray();
                EnqueueUploadLocked(fresh);
                _rcvNxt = unchecked(_rcvNxt + (uint)fresh.Length);
                DrainOooLocked();
                return true;
            }
            if (diff <= LocalRecvWindow && _ooo.Count < MaxOooSegments)
            {
                // Store relative to _rcvNxt via unsigned key mapping: use exact sequence offset key
                int oooKey = unchecked((int)seq);
                if (!_ooo.ContainsKey(oooKey))
                    _ooo[oooKey] = data.ToArray();
            }
            return false;
        }

        private void DrainOooLocked()
        {
            while (_ooo.Count > 0)
            {
                bool progressed = false;
                int matchedKey = 0;
                byte[]? matchedVal = null;
                foreach (var kv in _ooo)
                {
                    uint s = unchecked((uint)kv.Key);
                    int diff = SeqDiff(s, _rcvNxt);
                    if (diff <= 0)
                    {
                        matchedKey = kv.Key;
                        matchedVal = kv.Value;
                        progressed = true;
                        break;
                    }
                }
                if (!progressed || matchedVal is null) break;
                _ooo.Remove(matchedKey);
                int skip = -SeqDiff(unchecked((uint)matchedKey), _rcvNxt);
                if (skip < matchedVal.Length)
                {
                    var slice = skip == 0 ? matchedVal : matchedVal[skip..];
                    EnqueueUploadLocked(slice);
                    _rcvNxt = unchecked(_rcvNxt + (uint)slice.Length);
                }
            }
        }

        private void EnqueueUploadLocked(byte[] chunk)
        {
            _uploadQueue.Enqueue(chunk);
            _uploadBuffered += chunk.Length;
            Monitor.PulseAll(_gate);
        }

        private bool ShouldStartTlsUpstreamLocked()
        {
            if (_clientFin || _uploadBuffered >= MaxSniSniffBytes) return true;
            if (_uploadBuffered == 0) return false;
            var sniff = PeekUploadLocked(MaxSniSniffBytes);
            if (sniff.Length >= 1 && sniff[0] != 0x16) return true;
            int expectedLen = MetaRoutes.TlsRecordLength(sniff);
            if (expectedLen < 0) return sniff.Length >= 5;
            if (sniff.Length >= expectedLen) return true;
            return MetaRoutes.ExtractTlsSni(sniff) is not null;
        }

        private byte[] PeekUploadLocked(int maxBytes)
        {
            int want = Math.Min(maxBytes, _uploadBuffered);
            var buf = new byte[want];
            int pos = 0;
            foreach (var c in _uploadQueue)
            {
                int copy = Math.Min(c.Length, want - pos);
                Buffer.BlockCopy(c, 0, buf, pos, copy);
                pos += copy;
                if (pos >= want) break;
            }
            return buf;
        }

        public void OnTick(long now)
        {
            bool startUpstream = false;
            lock (_gate)
            {
                if (_state == StClosed)
                {
                    _owner.RemoveSession(_key, this);
                    return;
                }
                if (_state == StTimeWait)
                {
                    if (now - _stateEnteredAt >= TimeWaitMs)
                        FinishClosedLocked();
                    return;
                }
                if (_state == StEstablished && !_upstreamStarted && _key.ServerPort == 443 &&
                    now - _establishedAt >= SniSniffTimeoutMs)
                {
                    _upstreamStarted = true;
                    startUpstream = true;
                }
                long idleLimit = _state is StCloseWait or StFinWait or StLastAck ? HalfClosedTimeoutMs : IdleTimeoutMs;
                if (now - _lastActivity >= idleLimit)
                {
                    AbortLocked(sendRst: true);
                    return;
                }
                if (_retx.Count > 0)
                {
                    var head = _retx[0];
                    if (now - head.SentAt >= head.Rto)
                    {
                        if (head.Retries >= MaxRetransmits)
                        {
                            AbortLocked(sendRst: true);
                            return;
                        }
                        head.Retries++;
                        head.Rto = Math.Min(MaxRtoMs, head.Rto * 2);
                        head.SentAt = now;
                        RetransmitSegmentLocked(head);
                    }
                }
            }
            if (startUpstream)
                _ = Task.Run(RunUpstream);
        }

        private void RetransmitSegmentLocked(SentSeg seg)
        {
            ReadOnlySpan<byte> opts = (seg.Flags & FlagSyn) != 0 ? BuildSynAckOptionsLocked() : default;
            _owner.SendTcpPacket(_key.IsV6, _key.ServerIp, _key.ServerPort, _key.ClientIp, _key.ClientPort,
                seg.Seq, _rcvNxt, seg.Flags, AdvertisedWindowLocked(), opts, seg.Payload, _ifIdx, _subIfIdx);
        }

        private void SendAckLocked()
        {
            _owner.SendTcpPacket(_key.IsV6, _key.ServerIp, _key.ServerPort, _key.ClientIp, _key.ClientPort,
                _sndNxt, _rcvNxt, FlagAck, AdvertisedWindowLocked(), default, default, _ifIdx, _subIfIdx);
        }

        private void RunUpstream()
        {
            string targetHost;
            List<byte[]> initialChunks = [];
            bool initialFin;
            lock (_gate)
            {
                if (_state == StClosed || _owner._closed) return;
                var sniff = PeekUploadLocked(MaxSniSniffBytes);
                string? sni = MetaRoutes.ExtractTlsSni(sniff);
                targetHost = sni ?? (_key.IsV6 ? "[" + _key.ServerIpText + "]" : _key.ServerIpText);
                while (_uploadQueue.Count > 0)
                {
                    var c = _uploadQueue.Dequeue();
                    _uploadBuffered -= c.Length;
                    initialChunks.Add(c);
                }
                initialFin = _clientFin;
            }

            Socket? sock = null;
            try
            {
                sock = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
                sock.SendTimeout = 15000;
                sock.ReceiveTimeout = 15000;
                sock.Connect(IPAddress.Loopback, _owner._proxyPort);

                var connectReq = $"CONNECT {targetHost}:{_key.ServerPort} HTTP/1.1\r\nHost: {targetHost}:{_key.ServerPort}\r\n\r\n";
                SendAll(sock, Encoding.ASCII.GetBytes(connectReq));
                if (!ReadHttpConnectOk(sock, out var leftover))
                {
                    CloseSocketQuietly(sock);
                    Abort(sendRst: true);
                    return;
                }
                sock.SendTimeout = 0;
                sock.ReceiveTimeout = 0;

                lock (_gate)
                {
                    if (_state == StClosed || _owner._closed)
                    {
                        CloseSocketQuietly(sock);
                        return;
                    }
                    _upstreamSocket = sock;
                }

                // Flush initialClientHello/initial payload synchronously before starting download
                // so fast responses cannot close the socket before initial bytes are written.
                foreach (var c in initialChunks)
                    SendAll(sock, c);
                if (initialChunks.Count > 0)
                {
                    lock (_gate)
                    {
                        if (_state is not (StClosed or StTimeWait)) SendAckLocked();
                    }
                }
                if (initialFin)
                {
                    try { sock.Shutdown(SocketShutdown.Send); } catch { }
                }

                if (leftover.Length > 0 && !SendServerData(leftover, leftover.Length))
                {
                    Abort(sendRst: false);
                    return;
                }

                _ = Task.Run(() => UploadLoop(sock));
                DownloadLoop(sock);
            }
            catch
            {
                CloseSocketQuietly(sock);
                Abort(sendRst: true);
            }
        }

        private static void SendAll(Socket s, byte[] data)
        {
            int off = 0;
            while (off < data.Length)
            {
                int n = s.Send(data, off, data.Length - off, SocketFlags.None);
                if (n <= 0) throw new IOException("Upstream proxy closed during write");
                off += n;
            }
        }

        private static bool ReadHttpConnectOk(Socket s, out byte[] leftover)
        {
            leftover = [];
            var buf = new byte[4096];
            int total = 0;
            while (total < buf.Length)
            {
                int n = s.Receive(buf, total, buf.Length - total, SocketFlags.None);
                if (n <= 0) return false;
                total += n;
                int sep = IndexOfHeaderEnd(buf, total);
                if (sep >= 0)
                {
                    var headers = Encoding.ASCII.GetString(buf, 0, sep);
                    int nl = headers.IndexOf('\n');
                    var statusLine = nl >= 0 ? headers[..nl] : headers;
                    if (!statusLine.Contains(" 200")) return false;
                    int bodyOff = sep + 4;
                    if (bodyOff < total)
                    {
                        leftover = new byte[total - bodyOff];
                        Buffer.BlockCopy(buf, bodyOff, leftover, 0, leftover.Length);
                    }
                    return true;
                }
            }
            return false;
        }

        private static int IndexOfHeaderEnd(byte[] buf, int len)
        {
            for (int i = 0; i <= len - 4; i++)
                if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n')
                    return i;
            return -1;
        }

        private void UploadLoop(Socket s)
        {
            try
            {
                while (true)
                {
                    byte[]? chunk = null;
                    bool sendHalfClose = false;
                    lock (_gate)
                    {
                        while (!_owner._closed && _state is not (StClosed or StTimeWait) && _uploadQueue.Count == 0 && !_clientFin)
                            Monitor.Wait(_gate, 500);
                        if (_owner._closed || _state is StClosed or StTimeWait) return;
                        if (_uploadQueue.Count > 0)
                        {
                            chunk = _uploadQueue.Dequeue();
                            _uploadBuffered -= chunk.Length;
                            if (_uploadBuffered <= LocalRecvWindow / 2)
                                SendAckLocked();
                        }
                        else if (_clientFin)
                        {
                            sendHalfClose = true;
                        }
                    }
                    if (chunk is not null)
                    {
                        SendAll(s, chunk);
                    }
                    else if (sendHalfClose)
                    {
                        try { s.Shutdown(SocketShutdown.Send); } catch { }
                        return;
                    }
                }
            }
            catch
            {
                Abort(sendRst: true);
            }
        }

        private void DownloadLoop(Socket s)
        {
            var buf = new byte[16384];
            try
            {
                while (!_owner._closed)
                {
                    int n = s.Receive(buf, 0, buf.Length, SocketFlags.None);
                    if (n <= 0)
                    {
                        SendServerFin();
                        return;
                    }
                    if (!SendServerData(buf, n)) return;
                }
            }
            catch
            {
                bool graceful;
                lock (_gate) graceful = _state is StClosed or StTimeWait || _serverFin;
                if (!graceful) Abort(sendRst: true);
            }
        }

        private bool SendServerData(byte[] data, int len)
        {
            int off = 0;
            while (off < len)
            {
                lock (_gate)
                {
                    while (true)
                    {
                        if (_owner._closed || _state is StClosed or StTimeWait || _serverFin) return false;
                        int inFlight = SeqDiff(_sndNxt, _sndUna);
                        int effectiveWin = Math.Max(_peerMss, _peerWin);
                        int avail = effectiveWin - inFlight;
                        if (avail > 0 && _retx.Count < 128)
                        {
                            int segLen = Math.Min(Math.Min(_peerMss, avail), len - off);
                            var payload = new byte[segLen];
                            Buffer.BlockCopy(data, off, payload, 0, segLen);
                            int fl = FlagAck | (off + segLen >= len ? FlagPsh : 0);
                            long now = Environment.TickCount64;
                            var seg = new SentSeg(_sndNxt, fl, payload, now);
                            _sndNxt = unchecked(_sndNxt + (uint)segLen);
                            _retx.Add(seg);
                            _lastActivity = now;
                            _owner.SendTcpPacket(_key.IsV6, _key.ServerIp, _key.ServerPort, _key.ClientIp, _key.ClientPort,
                                seg.Seq, _rcvNxt, seg.Flags, AdvertisedWindowLocked(), default, payload, _ifIdx, _subIfIdx);
                            off += segLen;
                            break;
                        }
                        Monitor.Wait(_gate, 100);
                    }
                }
            }
            return true;
        }

        private void SendServerFin()
        {
            lock (_gate)
            {
                if (_state is StClosed or StTimeWait || _serverFin) return;
                _serverFin = true;
                long now = Environment.TickCount64;
                var seg = new SentSeg(_sndNxt, FlagFin | FlagAck, [], now);
                _sndNxt = unchecked(_sndNxt + 1);
                _retx.Add(seg);
                _lastActivity = now;
                _state = _clientFin ? StLastAck : StFinWait;
                _stateEnteredAt = now;
                _owner.SendTcpPacket(_key.IsV6, _key.ServerIp, _key.ServerPort, _key.ClientIp, _key.ClientPort,
                    seg.Seq, _rcvNxt, seg.Flags, AdvertisedWindowLocked(), default, default, _ifIdx, _subIfIdx);
                Monitor.PulseAll(_gate);
            }
        }

        public void Abort(bool sendRst)
        {
            lock (_gate) AbortLocked(sendRst);
        }

        private void AbortLocked(bool sendRst)
        {
            if (_state == StClosed) return;
            if (sendRst)
            {
                _owner.SendTcpPacket(_key.IsV6, _key.ServerIp, _key.ServerPort, _key.ClientIp, _key.ClientPort,
                    _sndNxt, _rcvNxt, FlagRst | FlagAck, 0, default, default, _ifIdx, _subIfIdx);
            }
            FinishClosedLocked();
        }

        private void EnterTimeWaitLocked(long now)
        {
            _state = StTimeWait;
            _stateEnteredAt = now;
            CloseSocketQuietly(_upstreamSocket);
            _upstreamSocket = null;
            Monitor.PulseAll(_gate);
        }

        private void FinishClosedLocked()
        {
            _state = StClosed;
            CloseSocketQuietly(_upstreamSocket);
            _upstreamSocket = null;
            _uploadQueue.Clear();
            _uploadBuffered = 0;
            _ooo.Clear();
            _retx.Clear();
            Monitor.PulseAll(_gate);
            _owner.RemoveSession(_key, this);
        }

        private static void CloseSocketQuietly(Socket? s)
        {
            if (s is null) return;
            try { s.Shutdown(SocketShutdown.Both); } catch { }
            try { s.Close(); } catch { }
            try { s.Dispose(); } catch { }
        }
    }
}

/// <summary>
/// WinDivert 2.2 driver host for <see cref="MetaPacketBridge"/>.
/// Loads WinDivert.dll from the bundled winws/ directory and intercepts ONLY outbound Meta IPv4/IPv6
/// TCP and UDP/443 (QUIC) packets at priority 100 (above winws2's priority 0).
/// </summary>
internal sealed class MetaDivert : IDisposable
{
    private const int WinDivertLayerNetwork = 0;
    private const int WinDivertShutdownBoth = 3;
    private static readonly IntPtr InvalidHandleValue = new(-1);

    // Exact 80-byte WinDivert 2.2 WINDIVERT_ADDRESS layout (x64 blittable, no unsafe blocks).
    [StructLayout(LayoutKind.Sequential)]
    internal struct WinDivertAddress
    {
        public long Timestamp;
        public uint Flags;
        public uint Reserved2;
        public uint IfIdx;
        public uint SubIfIdx;
        public ulong Reserved3A;
        public ulong Reserved3B;
        public ulong Reserved3C;
        public ulong Reserved3D;
        public ulong Reserved3E;
        public ulong Reserved3F;
        public ulong Reserved3G;

        public bool IsIPv6
        {
            readonly get => (Flags & (1u << 20)) != 0;
            set => Flags = value ? (Flags | (1u << 20)) : (Flags & ~(1u << 20));
        }
    }

    private static readonly object ResolverGate = new();
    private static bool _resolverInstalled;

    private static void EnsureDllResolver(string winwsDir)
    {
        lock (ResolverGate)
        {
            if (_resolverInstalled) return;
            var dllPath = Path.Combine(winwsDir, "WinDivert.dll");
            NativeLibrary.SetDllImportResolver(typeof(MetaDivert).Assembly, (name, _, _) =>
                string.Equals(name, "WinDivert.dll", StringComparison.OrdinalIgnoreCase) && File.Exists(dllPath)
                    ? NativeLibrary.Load(dllPath)
                    : IntPtr.Zero);
            _resolverInstalled = true;
        }
    }

    [DllImport("WinDivert.dll", CallingConvention = CallingConvention.Cdecl, SetLastError = true, CharSet = CharSet.Ansi)]
    private static extern IntPtr WinDivertOpen(string filter, int layer, short priority, ulong flags);

    [DllImport("WinDivert.dll", CallingConvention = CallingConvention.Cdecl, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool WinDivertRecv(IntPtr handle, byte[] pPacket, uint packetLen, out uint pRecvLen, ref WinDivertAddress pAddr);

    [DllImport("WinDivert.dll", CallingConvention = CallingConvention.Cdecl, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool WinDivertSend(IntPtr handle, byte[] pPacket, uint packetLen, out uint pSendLen, ref WinDivertAddress pAddr);

    [DllImport("WinDivert.dll", CallingConvention = CallingConvention.Cdecl, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool WinDivertShutdown(IntPtr handle, int how);

    [DllImport("WinDivert.dll", CallingConvention = CallingConvention.Cdecl, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool WinDivertClose(IntPtr handle);

    [DllImport("WinDivert.dll", CallingConvention = CallingConvention.Cdecl)]
    private static extern uint WinDivertHelperCalcChecksums(byte[] pPacket, uint packetLen, ref WinDivertAddress pAddr, ulong flags);

    [DllImport("WinDivert.dll", CallingConvention = CallingConvention.Cdecl, CharSet = CharSet.Ansi)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool WinDivertHelperCompileFilter(string filter, int layer, byte[] @object, uint objLen, out IntPtr errStr, out uint errPos);

    internal static bool VerifyFilterCompiles(string winwsDir, string filter)
    {
        EnsureDllResolver(winwsDir);
        var buf = new byte[65536];
        return WinDivertHelperCompileFilter(filter, WinDivertLayerNetwork, buf, (uint)buf.Length, out _, out _);
    }

    private readonly IntPtr _handle;
    private readonly MetaPacketBridge _bridge;
    private readonly Thread _recvThread;
    private readonly object _sendGate = new();
    private volatile bool _closed;

    private MetaDivert(IntPtr handle, int localProxyPort)
    {
        _handle = handle;
        _bridge = new MetaPacketBridge(localProxyPort, InjectInbound);
        _recvThread = new Thread(RecvLoop) { IsBackground = true, Name = "relay-meta-divert" };
        _recvThread.Start();
    }

    internal static MetaDivert? TryStart(string winwsDir, int localProxyPort, string? excludeProxyHost, out string? error)
    {
        error = null;
        if (localProxyPort is < 1 or > 65535)
        {
            error = "invalid local proxy port";
            return null;
        }
        if (!File.Exists(Path.Combine(winwsDir, "WinDivert.dll")))
        {
            error = "WinDivert.dll not found";
            return null;
        }
        try
        {
            EnsureDllResolver(winwsDir);
            var filter = MetaRoutes.BuildWinDivertFilter(excludeProxyHost);
            // Priority 100 sits above winws2 (priority 0) so Meta traffic is never desynced instead of proxied.
            var handle = WinDivertOpen(filter, WinDivertLayerNetwork, 100, 0);
            if (handle == IntPtr.Zero || handle == InvalidHandleValue)
            {
                error = $"WinDivertOpen failed (err={Marshal.GetLastWin32Error()})";
                return null;
            }
            return new MetaDivert(handle, localProxyPort);
        }
        catch (Exception ex)
        {
            error = $"{ex.GetType().Name}: {ex.Message}";
            return null;
        }
    }

    private void RecvLoop()
    {
        // 65535 B accommodates Windows LSO/TSO jumbo outbound segments cleanly.
        var buf = new byte[65535];
        while (!_closed)
        {
            var addr = new WinDivertAddress();
            if (!WinDivertRecv(_handle, buf, (uint)buf.Length, out uint recvLen, ref addr))
            {
                if (_closed) break;
                int err = Marshal.GetLastWin32Error();
                if (err is 995 or 6 or 232) break; // ERROR_OPERATION_ABORTED / INVALID_HANDLE / NO_DATA
                Thread.Sleep(5);
                continue;
            }
            if (recvLen > 0)
            {
                try
                {
                    _bridge.HandleOutbound(buf.AsSpan(0, (int)recvLen), addr.IfIdx, addr.SubIfIdx);
                }
                catch { }
            }
        }
    }

    private void InjectInbound(byte[] pkt, int len, uint ifIdx, uint subIfIdx, bool isV6)
    {
        if (_closed) return;
        var addr = new WinDivertAddress
        {
            IfIdx = ifIdx,
            SubIfIdx = subIfIdx,
            Flags = isV6 ? (1u << 20) : 0u, // Outbound=0 (inbound), Loopback=0, Impostor=0
        };
        WinDivertHelperCalcChecksums(pkt, (uint)len, ref addr, 0);
        lock (_sendGate)
        {
            if (_closed) return;
            WinDivertSend(_handle, pkt, (uint)len, out _, ref addr);
        }
    }

    public void Dispose()
    {
        if (_closed) return;
        _closed = true;
        try { WinDivertShutdown(_handle, WinDivertShutdownBoth); } catch { }
        try { _bridge.Dispose(); } catch { }
        try { _recvThread.Join(1500); } catch { }
        lock (_sendGate)
        {
            try { WinDivertClose(_handle); } catch { }
        }
    }
}
