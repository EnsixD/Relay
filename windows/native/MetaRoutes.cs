// windows/native/MetaRoutes.cs
// C# / .NET 10 / Windows Relay
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.RegularExpressions;
using Microsoft.Win32;

namespace Relay;

/// <summary>
/// Verified Meta/Facebook IP prefixes (AS32934, AS54115, AS63293), Meta domain rules,
/// TLS ClientHello SNI parser, WinDivert filter builder, and Store AppContainer loopback exemption helper.
/// </summary>
internal static class MetaRoutes
{
    internal readonly struct Prefix
    {
        public readonly string Address;
        public readonly int PrefixLength;
        public readonly bool IsV6;
        public readonly byte[] Network;
        public readonly IPAddress StartIp;
        public readonly IPAddress EndIp;

        public Prefix(string address, int prefixLength, bool isV6)
        {
            Address = address;
            PrefixLength = prefixLength;
            IsV6 = isV6;
            var ip = IPAddress.Parse(address);
            if ((ip.AddressFamily == AddressFamily.InterNetworkV6) != isV6)
                throw new ArgumentException($"Address family mismatch for {address}");
            Network = ip.GetAddressBytes();
            var start = (byte[])Network.Clone();
            var end = (byte[])Network.Clone();
            int totalBits = Network.Length * 8;
            for (int bit = prefixLength; bit < totalBits; bit++)
            {
                int b = bit >> 3;
                int mask = 1 << (7 - (bit & 7));
                start[b] = (byte)(start[b] & ~mask);
                end[b] = (byte)(end[b] | mask);
            }
            StartIp = new IPAddress(start);
            EndIp = new IPAddress(end);
        }

        public bool Matches(ReadOnlySpan<byte> ip)
        {
            if (ip.Length != Network.Length) return false;
            int fullBytes = PrefixLength >> 3;
            for (int i = 0; i < fullBytes; i++)
                if (ip[i] != Network[i]) return false;
            int remBits = PrefixLength & 7;
            if (remBits != 0)
            {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                return (ip[fullBytes] & mask) == (Network[fullBytes] & mask);
            }
            return true;
        }
    }

    // Collapsed RIR-verified Meta Platforms IPv4 blocks (AS32934 + AS54115 + AS63293).
    internal static readonly Prefix[] IPv4 =
    [
        new("31.13.24.0", 21, false),
        new("31.13.64.0", 18, false),
        new("45.64.40.0", 22, false),
        new("57.141.0.0", 16, false),
        new("57.142.0.0", 15, false),
        new("57.144.0.0", 14, false),
        new("57.148.0.0", 15, false),
        new("66.220.144.0", 20, false),
        new("69.63.176.0", 20, false),
        new("69.171.224.0", 19, false),
        new("74.119.76.0", 22, false),
        new("102.132.96.0", 19, false),
        new("102.221.188.0", 22, false),
        new("103.4.96.0", 22, false),
        new("129.134.0.0", 16, false),
        new("157.240.0.0", 16, false),
        new("163.70.128.0", 17, false),
        new("163.77.128.0", 17, false),
        new("163.114.128.0", 20, false),
        new("173.252.64.0", 18, false),
        new("179.60.192.0", 22, false),
        new("185.60.216.0", 22, false),
        new("185.89.216.0", 22, false),
        new("199.201.64.0", 22, false),
        new("204.15.20.0", 22, false),
    ];

    // Collapsed RIR-verified Meta Platforms IPv6 blocks.
    internal static readonly Prefix[] IPv6 =
    [
        new("2620:0:1c00::", 40, true),
        new("2620:10d:c090::", 44, true),
        new("2a03:2880::", 29, true),
        new("2c0f:ef78::", 32, true),
    ];

    internal static readonly string[] MetaDomains =
    [
        "facebook.com",
        "messenger.com",
        "fbcdn.net",
        "fbsbx.com",
        "fb.com",
        "fb.me",
        "facebook.net",
        "meta.com",
        "m.me",
        "tfbnw.net",
        "workplace.com",
        "accountkit.com",
    ];

    private static readonly HashSet<string> MetaDomainSet = new(MetaDomains, StringComparer.OrdinalIgnoreCase);

    internal static readonly string[] MetaMsixPrefixes =
    [
        "FACEBOOK.FACEBOOK_",
        "FACEBOOK.317180B0BB486_",
        "Facebook.Messenger_",
    ];

    internal static bool Contains(ReadOnlySpan<byte> ip)
    {
        if (ip.Length == 4)
        {
            foreach (var p in IPv4) if (p.Matches(ip)) return true;
            return false;
        }
        if (ip.Length == 16)
        {
            // Handle IPv4-mapped IPv6 ::ffff:a.b.c.d
            bool v4Mapped = true;
            for (int i = 0; i < 10; i++) if (ip[i] != 0) { v4Mapped = false; break; }
            if (v4Mapped && ip[10] == 0xFF && ip[11] == 0xFF)
                return Contains(ip[12..]);
            foreach (var p in IPv6) if (p.Matches(ip)) return true;
            return false;
        }
        return false;
    }

    internal static bool Contains(IPAddress? addr)
    {
        if (addr is null) return false;
        Span<byte> buf = stackalloc byte[16];
        return addr.TryWriteBytes(buf, out int len) && Contains(buf[..len]);
    }

    internal static bool IsMetaHost(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return false;
        var host = raw.Trim().ToLowerInvariant()
            .Replace('\u3002', '.').Replace('\uff0e', '.').Replace('\uff61', '.')
            .TrimEnd('.');
        if (host.Length > 2 && host[0] == '[' && host[^1] == ']') host = host[1..^1];
        if (host.Length == 0) return false;
        if (IPAddress.TryParse(host, out var ip)) return Contains(ip);
        var name = host;
        while (name.Length > 0)
        {
            if (MetaDomainSet.Contains(name)) return true;
            int dot = name.IndexOf('.');
            if (dot < 0) break;
            name = name[(dot + 1)..];
        }
        return false;
    }

    internal static string BuildWinDivertFilter(string? excludeIp = null)
    {
        var sb = new StringBuilder(2200);
        sb.Append("outbound and !loopback and !impostor and (tcp or udp.DstPort == 443) and ((");
        for (int i = 0; i < IPv4.Length; i++)
        {
            if (i > 0) sb.Append(" or ");
            sb.Append("(ip.DstAddr >= ").Append(IPv4[i].StartIp).Append(" and ip.DstAddr <= ").Append(IPv4[i].EndIp).Append(')');
        }
        sb.Append(") or (");
        for (int i = 0; i < IPv6.Length; i++)
        {
            if (i > 0) sb.Append(" or ");
            sb.Append("(ipv6.DstAddr >= ").Append(IPv6[i].StartIp).Append(" and ipv6.DstAddr <= ").Append(IPv6[i].EndIp).Append(')');
        }
        sb.Append("))");
        if (!string.IsNullOrWhiteSpace(excludeIp) && IPAddress.TryParse(excludeIp.Trim(), out var ex))
        {
            if (ex.AddressFamily == AddressFamily.InterNetwork)
                sb.Append(" and ip.DstAddr != ").Append(ex);
            else if (ex.AddressFamily == AddressFamily.InterNetworkV6)
                sb.Append(" and ipv6.DstAddr != ").Append(ex);
        }
        return sb.ToString();
    }

    /// <summary>Returns expected TLS record total length (5 + recLen) if buf starts with TLS handshake, else -1.</summary>
    internal static int TlsRecordLength(ReadOnlySpan<byte> buf)
    {
        if (buf.Length < 5) return -1;
        if (buf[0] != 0x16 || buf[1] != 0x03) return -1;
        int recLen = (buf[3] << 8) | buf[4];
        if (recLen < 4 || recLen > 16384) return -1;
        return 5 + recLen;
    }

    /// <summary>Parses TLS ClientHello SNI from the first record in buf, returning null if incomplete or not a public hostname.</summary>
    internal static string? ExtractTlsSni(ReadOnlySpan<byte> buf)
    {
        if (buf.Length < 43) return null;
        if (buf[0] != 0x16 || buf[1] != 0x03) return null;
        int recLen = (buf[3] << 8) | buf[4];
        int recEnd = Math.Min(buf.Length, 5 + recLen);
        if (recEnd < 9 || buf[5] != 0x01) return null;
        int hsLen = (buf[6] << 16) | (buf[7] << 8) | buf[8];
        int end = Math.Min(recEnd, 9 + hsLen);
        int pos = 9 + 2 + 32; // client_version(2) + random(32)
        if (pos >= end) return null;
        int sidLen = buf[pos];
        pos += 1 + sidLen;
        if (pos + 2 > end) return null;
        int csLen = (buf[pos] << 8) | buf[pos + 1];
        pos += 2 + csLen;
        if (pos >= end) return null;
        int compLen = buf[pos];
        pos += 1 + compLen;
        if (pos + 2 > end) return null;
        int extTotal = (buf[pos] << 8) | buf[pos + 1];
        pos += 2;
        int extEnd = Math.Min(end, pos + extTotal);
        while (pos + 4 <= extEnd)
        {
            int extType = (buf[pos] << 8) | buf[pos + 1];
            int extLen = (buf[pos + 2] << 8) | buf[pos + 3];
            pos += 4;
            if (pos + extLen > extEnd) return null;
            if (extType == 0 && extLen >= 5)
            {
                int listLen = (buf[pos] << 8) | buf[pos + 1];
                int listEnd = Math.Min(pos + extLen, pos + 2 + listLen);
                int p = pos + 2;
                while (p + 3 <= listEnd)
                {
                    int nameType = buf[p];
                    int nameLen = (buf[p + 1] << 8) | buf[p + 2];
                    p += 3;
                    if (p + nameLen > listEnd) return null;
                    if (nameType == 0 && nameLen > 0 && nameLen <= 253)
                    {
                        var host = Encoding.ASCII.GetString(buf.Slice(p, nameLen)).ToLowerInvariant();
                        return IsValidPublicSni(host) ? host : null;
                    }
                    p += nameLen;
                }
            }
            pos += extLen;
        }
        return null;
    }

    internal static bool IsValidPublicSni(string? host)
    {
        if (string.IsNullOrEmpty(host) || host.Length > 253) return false;
        if (host[0] is '.' or '-' || host[^1] is '.' or '-') return false;
        int dot = host.LastIndexOf('.');
        if (dot <= 0 || dot == host.Length - 1) return false;
        bool allDigitsAndDots = true;
        int labelLen = 0;
        for (int i = 0; i < host.Length; i++)
        {
            char c = host[i];
            if (c == '.')
            {
                if (labelLen == 0 || labelLen > 63) return false;
                labelLen = 0;
                continue;
            }
            bool digit = c is >= '0' and <= '9';
            bool letter = c is (>= 'a' and <= 'z') or (>= 'A' and <= 'Z');
            if (!digit && !letter && c != '-') return false;
            if (!digit) allDigitsAndDots = false;
            labelLen++;
        }
        if (labelLen == 0 || labelLen > 63 || allDigitsAndDots) return false;
        var tld = host[(dot + 1)..];
        return tld is not ("local" or "localhost" or "lan" or "arpa");
    }

    internal static string[] FindMetaMsixFamilies()
    {
        var found = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            const string regPath = @"Software\Classes\Local Settings\Software\Microsoft\Windows\CurrentVersion\AppModel\Repository\Packages";
            using var root = Registry.CurrentUser.OpenSubKey(regPath);
            if (root is null) return [];
            foreach (var subName in root.GetSubKeyNames())
            {
                if (!MetaMsixPrefixes.Any(p => subName.StartsWith(p, StringComparison.OrdinalIgnoreCase)))
                    continue;
                var parts = subName.Split('_');
                if (parts.Length >= 5)
                    found.Add($"{parts[0]}_{parts[^1]}");
            }
        }
        catch { }
        return [.. found];
    }

    internal static void EnsureStoreLoopbackExempt(IEnumerable<string> families)
    {
        foreach (var raw in families)
        {
            var family = (raw ?? "").Trim();
            if (!Regex.IsMatch(family, @"^[A-Za-z0-9._-]{3,120}_[a-z0-9]{13}$"))
                continue;
            try
            {
                var psi = new ProcessStartInfo("CheckNetIsolation.exe")
                {
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                };
                psi.ArgumentList.Add("LoopbackExempt");
                psi.ArgumentList.Add("-a");
                psi.ArgumentList.Add("-n=" + family);
                using var proc = Process.Start(psi);
                proc?.WaitForExit(3000);
            }
            catch { }
        }
    }
}
