using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using Relay;
using Microsoft.Win32;

var lease = new ProxyLease { Port = 44444, PacUrl = "http://127.0.0.1:44444/proxy.pac?v=one" };
var current = new Dictionary<string, ProxyLease.Entry?> {
    ["AutoConfigURL"] = new(RegistryValueKind.String, lease.PacUrl),
    ["ProxyServer"] = new(RegistryValueKind.String, "other:8080")
};
if (!lease.Owns("AutoConfigURL", current) || lease.Owns("ProxyEnable", current) ||
    lease.Owns("DefaultConnectionSettings", current)) throw new Exception("Manual proxy takeover");
current["ProxyServer"] = new(RegistryValueKind.String, "127.0.0.1:44444");
current["AutoConfigURL"] = new(RegistryValueKind.String, "https://other.example/proxy.pac");
if (lease.Owns("AutoConfigURL", current) || !lease.Owns("ProxyServer", current) ||
    lease.Owns("SavedLegacySettings", current)) throw new Exception("PAC takeover");
const string user = "user_pref(\"network.proxy.type\", 1);\r\n";
if (ProxyEngine.StripLegacyFirefoxOverride(user + "// Managed by Relay\r\nuser_pref(\"network.proxy.type\", 5);\r\n") != user)
    throw new Exception("Firefox user preference was lost");
if (ProxyEngine.WebUrl("example.org:8443/path").AbsoluteUri != "https://example.org:8443/path")
    throw new Exception("Valid URL rejected");
foreach (string bad in new[] {"", "file:///C:/test", "custom://host", "https://user:pass@example.com", "https://host\npath"})
{
    try { ProxyEngine.WebUrl(bad); throw new Exception("Invalid URL accepted"); }
    catch (FormatException) { }
}
Console.WriteLine("PASS ownership, Firefox and URL checks");

// Keep both IP services local, including the case where the first is silent.
using (var probe = new TcpListener(IPAddress.Loopback, 0))
using (var budget = new CancellationTokenSource(TimeSpan.FromSeconds(6)))
{
    probe.Start();
    int localPort = ((IPEndPoint)probe.LocalEndpoint).Port;
    async Task<TcpClient> AcceptProbe(string expected)
    {
        var client = await probe.AcceptTcpClientAsync(budget.Token);
        using var request = new StreamReader(client.GetStream(), Encoding.ASCII, leaveOpen:true);
        if (await request.ReadLineAsync(budget.Token) != $"GET http://{expected}/ HTTP/1.1")
            throw new Exception("Probe did not use configured loopback proxy");
        bool marker = false;
        while (await request.ReadLineAsync(budget.Token) is { Length: >0 } line)
            marker |= line.Equals("X-Relay-Probe: 1", StringComparison.OrdinalIgnoreCase);
        if (!marker) throw new Exception("Missing probe marker");
        return client;
    }
    var pending = ProxyEngine.ProbeLocalPortAsync(localPort, budget.Token);
    using var slow = await AcceptProbe("api.ipify.org");
    using var backup = await AcceptProbe("checkip.amazonaws.com");
    await backup.GetStream().WriteAsync("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n9\r\n192.0.2.1\r\n0\r\n\r\n"u8.ToArray());
    if ((await pending).Ip != "192.0.2.1") throw new Exception("Backup check failed");
    pending = ProxyEngine.ProbeLocalPortAsync(localPort, budget.Token);
    using var warm = await AcceptProbe("api.ipify.org");
    await Task.Delay(600, budget.Token);
    await warm.GetStream().WriteAsync("HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\n192.0.2.2"u8.ToArray());
    if ((await pending).Ip != "192.0.2.2" || probe.Pending()) throw new Exception("Repeated successful probe");
    using var abort = new CancellationTokenSource();
    pending = ProxyEngine.ProbeLocalPortAsync(localPort, abort.Token);
    using var cancelled = await AcceptProbe("api.ipify.org");
    abort.Cancel();
    try { await pending; throw new Exception("Cancellation ignored"); }
    catch (OperationCanceledException) { }
    Console.WriteLine("PASS loopback IP check, stalled primary, chunked response and cancellation");
}

// Test against a unique throwaway tree. No calls to WinINet setters, real
// Internet Settings, user environment or Relay's actual DPAPI lease.
var sandbox = @"Software\RelayLeaseTest-" + Guid.NewGuid().ToString("N");
var snapshot = Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N") + ".dat");
try
{
    using var root = Registry.CurrentUser.CreateSubKey(sandbox);
    using var web = root.CreateSubKey(@"Software\Microsoft\Windows\CurrentVersion\Internet Settings");
    using var blobs = web.CreateSubKey("Connections");
    using var env = root.CreateSubKey("Environment");
    void ApplyTest(int p)
    {
        string url = $"http://127.0.0.1:{p}/proxy.pac?v=test";
        ProxyLease.Apply(snapshot, p, url, () =>
        {
            web.SetValue("ProxyServer", $"127.0.0.1:{p}");
            web.SetValue("AutoConfigURL", url);
            web.SetValue("ProxyEnable", 1);
            web.SetValue("ProxyOverride", "<local>");
            blobs.SetValue("DefaultConnectionSettings", new byte[] { 4, 2 });
            foreach (var name in ProxyLease.EnvironmentNames)
                env.SetValue(name, name == "NO_PROXY" ? "localhost,127.0.0.1,::1,.local" : $"http://127.0.0.1:{p}");
        }, root);
    }
    ApplyTest(44111);
    ApplyTest(44112);
    if (!ProxyLease.Release(snapshot, root) || ProxyLease.Release(snapshot, root) ||
        web.ValueCount + blobs.ValueCount + env.ValueCount != 0) throw new Exception("Clean disconnect");
    web.SetValue("ProxyEnable", 0);
    web.SetValue("ProxyServer", "old:81");
    web.SetValue("AutoConfigURL", "https://previous.example/proxy.pac");
    blobs.SetValue("DefaultConnectionSettings", new byte[] { 9, 8, 7 });
    env.SetValue("HTTP_PROXY", "%TEST_HOST%:128", RegistryValueKind.ExpandString);
    ApplyTest(44111);
    env.SetValue("HTTPS_PROXY", "http://other:3128");
    ProxyLease.Release(snapshot, root);
    if (web.GetValue("ProxyEnable") is not 0 || web.GetValue("ProxyServer") as string != "old:81" ||
        web.GetValue("AutoConfigURL") as string != "https://previous.example/proxy.pac" ||
        blobs.GetValue("DefaultConnectionSettings") is not byte[] previous || !previous.SequenceEqual(new byte[] { 9, 8, 7 }) ||
        ProxyLease.Entry.Read(env, "HTTP_PROXY") != new ProxyLease.Entry(RegistryValueKind.ExpandString, "%TEST_HOST%:128") ||
        env.GetValue("HTTPS_PROXY") as string != "http://other:3128") throw new Exception("Previous settings lost");
    void ManualOnly()
    {
        ProxyLease.Apply(snapshot, 44113, "", () =>
        {
            web.DeleteValue("AutoConfigURL", false);
            web.SetValue("ProxyServer", "127.0.0.1:44113");
            web.SetValue("ProxyEnable", 1);
            blobs.SetValue("DefaultConnectionSettings", new byte[] { 1, 2, 3 });
        }, root);
    }
    ManualOnly();
    ManualOnly();
    ProxyLease.Release(snapshot, out var directPort, root);
    if (directPort != 0) throw new Exception("Direct HTTP enabled over the previous PAC");
    if (web.GetValue("AutoConfigURL") as string != "https://previous.example/proxy.pac" ||
        web.GetValue("ProxyEnable") is not 0 || web.GetValue("ProxyServer") as string != "old:81" ||
        blobs.GetValue("DefaultConnectionSettings") is not byte[] original || !original.SequenceEqual(new byte[] { 9, 8, 7 }))
        throw new Exception("Prior PAC lost after manual mode");
    ManualOnly();
    web.SetValue("AutoConfigURL", "https://external.example/proxy.pac");
    ProxyLease.Release(snapshot, out directPort, root);
    if (directPort != 0) throw new Exception("Direct HTTP enabled over an external PAC");
    if (web.GetValue("AutoConfigURL") as string != "https://external.example/proxy.pac")
        throw new Exception("Manual mode overwrote external PAC");
    web.SetValue("AutoConfigURL", "https://previous.example/proxy.pac");
    ApplyTest(44111);
    web.SetValue("ProxyServer", "other:3128");
    ProxyLease.Release(snapshot, root);
    if (web.GetValue("ProxyServer") as string != "other:3128" || web.GetValue("ProxyEnable") is not 1 ||
        web.GetValue("AutoConfigURL") as string != "https://previous.example/proxy.pac")
        throw new Exception("External manual takeover");
    web.DeleteValue("AutoConfigURL");
    ManualOnly();
    ProxyLease.Release(snapshot, out directPort, root);
    if (directPort != 0) throw new Exception("Direct HTTP enabled over the previous manual proxy");
    web.SetValue("ProxyEnable", 0);
    web.DeleteValue("ProxyServer");
    ManualOnly();
    ProxyLease.Release(snapshot, out directPort, root);
    if (directPort != 0) throw new Exception("Direct HTTP enabled over another proxy environment");
    foreach (string name in ProxyLease.EnvironmentNames) env.DeleteValue(name, false);
    ManualOnly();
    ProxyLease.Release(snapshot, out directPort, root);
    if (directPort != 44113 || web.GetValue("ProxyEnable") is not 0 ||
        ProxyLease.Release(snapshot, out directPort, root) || directPort != 0)
        throw new Exception("Direct HTTP must require exactly one owned release");
    Console.WriteLine("PASS isolated registry disconnect, port switch, restore, takeover and cached HTTP eligibility");
}
finally
{
    Registry.CurrentUser.DeleteSubKeyTree(sandbox, false);
    File.Delete(snapshot);
    File.Delete(snapshot + ".tmp");
}

// No external connections. Use WinHTTP's real PAC evaluator
// and the packaged Go executable, including its managed reconfiguration protocol.
var exe = Path.GetFullPath(args.Single());
using var socket = new TcpListener(IPAddress.Loopback, 0);
socket.Start();
int port = ((IPEndPoint)socket.LocalEndpoint).Port;
socket.Stop();
Process Start(string mode, IEnumerable<string> names)
{
    var psi = new ProcessStartInfo(exe) {
        UseShellExecute = false, CreateNoWindow = true,
        RedirectStandardInput = true, RedirectStandardOutput = true, StandardInputEncoding = new UTF8Encoding(false)
    };
    psi.ArgumentList.Add(mode);
    foreach (string name in names) psi.ArgumentList.Add(name);
    return Process.Start(psi)!;
}

var prefs = new RoutingPrefs {
    Direct = "https://example.net/path, *.force.localtest, пример.com, facebook.com, fbcdn.net",
    Force = "tanki.su, steamcommunity.com, ya.ru, force.localtest, force.test, warface.com"
};
var upstream = new ProxyConfig("http", "127.0.0.1", 1, "", "");
using var core = Start("managed", []);
string Read(Process proc) => proc.StandardOutput.ReadLineAsync().WaitAsync(TimeSpan.FromSeconds(5)).GetAwaiter().GetResult()
    ?? throw new Exception("Core closed its output.");
try
{
    for (int pass = 0; pass < 3; pass++)
    {
        prefs.Selective = pass == 1;
        prefs.Bypass = pass != 2;
        string config = WindowsRouting.Build(prefs, port, upstream);
        core.StandardInput.WriteLine(pass == 0 ? config : "routes " + WindowsRouting.Build(prefs, port));
        var answer = Read(core);
        if (answer != (pass == 0 ? $"READY {port}" : "ROUTES OK")) throw new Exception(answer);
        string url = $"http://127.0.0.1:{port}/proxy.pac?v={pass}";
        string[] direct = [
            "login.p1.tanki.su", "login.p6.tanki.su", "lesta.games", "store.steampowered.com", "steamcommunity.com",
            "lgc.lesta.ru", "auth.lesta.games", "www.lestagames.com", "korabli.su", "tanksblitz.ru", "vkplay.live", "app.vkplay.com",
            "cdn.epicgames.com", "warface.com", "auth.riotgames.com", "example.net", "foo.example.net", "force.localtest",
            "localhost", "myhost", "test.local", "10.1.1.1", "172.31.0.1", "192.168.9.9", "127.0.0.1", "::1", "fd01::2",
            "xn--e1afmkfd.com", "пример.com", "client.riotcdn.net", "blzddist1-a.akamaihd.net",
            "api.minecraft-services.net", "epicgames-download1.akamaized.net"
        ];
        string[] russian = ["2.16.20.0", "2.16.21.255", "2001:470:5:5c::1", "77.88.8.8",
                            "cdn.1440.space", "kp-config-smart-tv.akamaized.net", "epicgames-download1-12.file.myqcloud.com",
                            "news.ya.ru", "vk.com", "ya.ru", "test.su", "xn--e1afmkfd.xn--p1ai", "yastatic.net",
                            "Yandex.Cloud.", "img.wildberries.com", "x.tatar", "cdn.ozon.global", "static.vk.company"];
        string[] rest = ["sub.kp-config-smart-tv.akamaized.net", "1440.space.example", "tanki.su.example.com", "notsteamcommunity.com", "notlesta.games", "vkplay.com.example",
                         "yandex.cloud.example", "notriotcdn.net", "other.akamaized.net", "googleapis.com",
                         "random.akamaihd.net", "example.com", "1.1.1.1", "2606:4700:4700::1111"];
        var cases = new Dictionary<string, bool>();
        foreach (var host in direct) cases.Add(host, false);
        foreach (var host in russian) cases.Add(host, false);
        foreach (var host in rest) cases.Add(host, true);
        foreach (var host in new[] {"force.test", "abc.force.test", "www.youtube.com", "chatgpt.com", "auth.openai.com", "api.openai.com", "antigravity.google", "daily-cloudcode-pa.googleapis.com",
                                    "www.facebook.com", "edge-chat.facebook.com", "chat-e2ee-mini.facebook.com", "www.messenger.com", "static.xx.fbcdn.net", "lookaside.fbsbx.com",
                                    "57.144.244.1", "157.240.0.6", "2a03:2880:f11c:8083:face:b00c:0:25de"}) cases.Add(host, true);

        using var test = Start("test", cases.Keys);
        test.StandardInput.WriteLine(config);
        test.StandardInput.Close();
        foreach (var (host, proxy) in cases)
        {
            string action = Read(test);
            if (action != (proxy ? "proxy" : "direct")) throw new Exception($"Go {pass} {host}: {action}");
            if (!OperatingSystem.IsWindows()) continue;
            string selected = Pac.Resolve(url, host);
            if (selected != (proxy ? $"127.0.0.1:{port}" : "DIRECT"))
                throw new Exception($"WinHTTP {pass} {host}: {selected}");
        }
        Console.WriteLine($"PASS policy {pass}: {cases.Count} routes (Go{(OperatingSystem.IsWindows() ? " + WinHTTP" : "")})");
    }
}
finally
{
    core.StandardInput.Close();
    if (!core.WaitForExit(3000)) core.Kill();
}

// Exercise the actual Windows handoff on one port. No system proxy changes or
// public network calls. Check that the old connections cannot cross modes.
using (var budget = new CancellationTokenSource(TimeSpan.FromSeconds(15)))
{
    Process? worker = null;
    var config = WindowsRouting.Build(prefs, port, upstream);
    void Switch(bool connected)
    {
        var old = worker;
        worker = ProxyEngine.StartLocalProcess(exe, port, connected ? config : null,
            old is null ? null : () => ProxyEngine.StopLocalProcess(old), _ => { });
    }
    async Task<TcpClient> Open()
    {
        var client = new TcpClient();
        await client.ConnectAsync(IPAddress.Loopback, port, budget.Token);
        return client;
    }
    async Task<string> Exchange(byte[] bytes)
    {
        using var req = await Open();
        await req.GetStream().WriteAsync(bytes, budget.Token);
        using var reader = new StreamReader(req.GetStream());
        return await reader.ReadToEndAsync(budget.Token);
    }
    async Task ExpectClosed(TcpClient previous)
    {
        try
        {
            if (await previous.GetStream().ReadAsync(new byte[1], budget.Token) != 0)
                throw new Exception("Old connection survived proxy switch");
        }
        catch (IOException e) when (e.InnerException is SocketException) { }
    }
    try
    {
        Switch(true);
        for (int i = 0; i < 3; i++)
        {
            using var oldProxy = await Open();
            await oldProxy.GetStream().WriteAsync("CON"u8.ToArray(), budget.Token);
            Switch(false);
            await ExpectClosed(oldProxy);
            if (Pac.Resolve($"http://127.0.0.1:{port}/proxy.pac?off={i}", "github.com") != "DIRECT")
                throw new Exception("Cached PAC still uses Relay");
            string loop = $"CONNECT 127.0.0.1:{port} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n\r\n";
            if (!(await Exchange(Encoding.ASCII.GetBytes(loop))).StartsWith("HTTP/1.1 502"))
                throw new Exception("Cached HTTP accepted a private destination");
            if (await Exchange([5, 1, 0]) != "" ||
                await Exchange("GET http://127.0.0.1/ HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Relay-Probe: 1\r\n\r\n"u8.ToArray()) != "")
                throw new Exception("SOCKS or a probe used direct HTTP");
            using var oldDirect = await Open();
            await oldDirect.GetStream().WriteAsync("GET "u8.ToArray(), budget.Token);
            Switch(true);
            await ExpectClosed(oldDirect);
            if (Pac.Resolve($"http://127.0.0.1:{port}/proxy.pac?on={i}", "github.com") != $"127.0.0.1:{port}")
                throw new Exception("Proxy did not resume on the same address");
        }
        Switch(false);
        worker!.StandardInput.Close();
        if (!worker.WaitForExit(3000) || worker.ExitCode != 0) throw new Exception("Orphaned direct listener");
        using var released = new TcpListener(IPAddress.Loopback, port);
        released.Start();
        released.Stop();
        Console.WriteLine("PASS three on/off cycles, same port, stale sockets, PAC, no SOCKS, private hosts or orphan");
    }
    finally { ProxyEngine.StopLocalProcess(worker); }
}

// Verify MetaRoutes, WinDivert 2.2 ABI/filter compilation, and full MetaPacketBridge TCP/QUIC state machine.
if (Marshal.SizeOf<MetaDivert.WinDivertAddress>() != 80)
    throw new Exception("WinDivertAddress ABI size mismatch: " + Marshal.SizeOf<MetaDivert.WinDivertAddress>());
var winwsDir = Path.GetFullPath(Path.Combine(Path.GetDirectoryName(exe)!, "winws"));
if (!Directory.Exists(winwsDir))
    winwsDir = Path.GetFullPath(Path.Combine(Path.GetDirectoryName(exe)!, "..", "winws"));
if (OperatingSystem.IsWindows() && File.Exists(Path.Combine(winwsDir, "WinDivert.dll")))
{
    string flt = MetaRoutes.BuildWinDivertFilter("192.0.2.10");
    if (!MetaDivert.VerifyFilterCompiles(winwsDir, flt))
        throw new Exception("WinDivert filter failed to compile");
    Console.WriteLine($"PASS WinDivert 2.2 ABI (80 B) & Meta filter compile ({flt.Length} chars)");
}
MetaBridgeChecks.RunAll();
Console.WriteLine("PASS MetaPacketBridge (split PQ SNI, port 5222, IPv6, ICMPv4/v6 QUIC fallback, stateless RST)");

static class MetaBridgeChecks
{
    public static void RunAll()
    {
        if (!MetaRoutes.IsMetaHost("edge-chat.facebook.com") || !MetaRoutes.IsMetaHost("57.144.244.1") ||
            !MetaRoutes.IsMetaHost("2a03:2880:f11c:8083:face:b00c:0:25de") ||
            MetaRoutes.IsMetaHost("vk.com") || MetaRoutes.IsMetaHost("1.1.1.1"))
            throw new Exception("MetaRoutes prefix/domain mismatch");

        using var mockProxy = new TcpListener(IPAddress.Loopback, 0);
        mockProxy.Start();
        int mockPort = ((IPEndPoint)mockProxy.LocalEndpoint).Port;
        var connectTargets = new System.Collections.Concurrent.ConcurrentBag<string>();
        using var cts = new CancellationTokenSource();
        var acceptTask = Task.Run(async () =>
        {
            while (!cts.IsCancellationRequested)
            {
                TcpClient client;
                try { client = await mockProxy.AcceptTcpClientAsync(cts.Token); }
                catch { break; }
                _ = Task.Run(async () =>
                {
                    using (client)
                    {
                        client.NoDelay = true;
                        var stream = client.GetStream();
                        var hdr = new List<byte>();
                        var b = new byte[1];
                        while (hdr.Count < 4096)
                        {
                            int r = await stream.ReadAsync(b);
                            if (r <= 0) return;
                            hdr.Add(b[0]);
                            int c = hdr.Count;
                            if (c >= 4 && hdr[c - 4] == '\r' && hdr[c - 3] == '\n' && hdr[c - 2] == '\r' && hdr[c - 1] == '\n')
                                break;
                        }
                        var firstLine = Encoding.ASCII.GetString(hdr.ToArray()).Split('\r')[0];
                        var parts = firstLine.Split(' ');
                        if (parts.Length >= 2 && parts[0] == "CONNECT") connectTargets.Add(parts[1]);
                        await stream.WriteAsync(Encoding.ASCII.GetBytes("HTTP/1.1 200 Connection Established\r\n\r\n"));
                        var buf = new byte[8192];
                        while (true)
                        {
                            int n = await stream.ReadAsync(buf);
                            if (n <= 0) break;
                            await stream.WriteAsync(buf.AsMemory(0, n));
                        }
                    }
                });
            }
        });

        var inbox = new System.Collections.Concurrent.BlockingCollection<byte[]>();
        using var bridge = new MetaPacketBridge(mockPort, (pkt, len, _, _, _) =>
        {
            var copy = new byte[len];
            Buffer.BlockCopy(pkt, 0, copy, 0, len);
            inbox.Add(copy);
        });

        byte[] clientV4 = [192, 168, 1, 50];
        byte[] metaV4 = [57, 144, 244, 1];
        byte[] clientV6 = IPAddress.Parse("2001:db8::1").GetAddressBytes();
        byte[] metaV6 = IPAddress.Parse("2a03:2880:f11c:8083:face:b00c:0:25de").GetAddressBytes();

        // 1. IPv4 UDP 443 QUIC -> ICMPv4 Type 3 Code 3 Port Unreachable
        bridge.HandleOutbound(BuildUdpV4(clientV4, 51000, metaV4, 443, new byte[20]), 1, 0);
        if (!inbox.TryTake(out var icmp4, 1000) || (icmp4[0] >> 4) != 4 || icmp4[9] != 1 || icmp4[20] != 3 || icmp4[21] != 3)
            throw new Exception("Missing ICMPv4 Port Unreachable for QUIC");

        // 2. IPv6 UDP 443 QUIC -> ICMPv6 Type 1 Code 4 Port Unreachable
        bridge.HandleOutbound(BuildUdpV6(clientV6, 51001, metaV6, 443, new byte[20]), 1, 0);
        if (!inbox.TryTake(out var icmp6, 1000) || (icmp6[0] >> 4) != 6 || icmp6[6] != 58 || icmp6[40] != 1 || icmp6[41] != 4)
            throw new Exception("Missing ICMPv6 Port Unreachable for QUIC");

        // 3. Stateless RST on stale non-SYN packet
        bridge.HandleOutbound(BuildTcpV4(clientV4, 51002, metaV4, 443, 1000, 2000, 0x10, []), 1, 0);
        if (!inbox.TryTake(out var rst, 1000) || (rst[33] & 0x04) == 0)
            throw new Exception("Missing stateless RST");

        // 4. Split 1700-byte PQ TLS ClientHello SNI ("edge-mqtt.facebook.com") -> CONNECT by SNI + echo
        byte[] ch = BuildClientHello("edge-mqtt.facebook.com", 1700);
        bridge.HandleOutbound(BuildTcpV4(clientV4, 51003, metaV4, 443, 5000, 0, 0x02, []), 1, 0);
        if (!inbox.TryTake(out var synAck, 1500) || (synAck[33] & 0x12) != 0x12)
            throw new Exception("Missing SYN-ACK");
        uint srvSeq = System.Buffers.Binary.BinaryPrimitives.ReadUInt32BigEndian(synAck.AsSpan(24, 4)) + 1;
        bridge.HandleOutbound(BuildTcpV4(clientV4, 51003, metaV4, 443, 5001, srvSeq, 0x10, []), 1, 0);
        bridge.HandleOutbound(BuildTcpV4(clientV4, 51003, metaV4, 443, 5001, srvSeq, 0x18, ch[..1000]), 1, 0);
        bridge.HandleOutbound(BuildTcpV4(clientV4, 51003, metaV4, 443, 6001, srvSeq, 0x18, ch[1000..]), 1, 0);
        var echoed = CollectEcho(inbox, bridge, clientV4, 51003, metaV4, 443, 5001 + (uint)ch.Length, ch.Length, false);
        if (!echoed.SequenceEqual(ch)) throw new Exception("Split PQ ClientHello echo mismatch");
        if (!connectTargets.Contains("edge-mqtt.facebook.com:443"))
            throw new Exception("Expected CONNECT edge-mqtt.facebook.com:443, got: " + string.Join(", ", connectTargets));

        // 5. Port 5222 (Meta Noise/MQTT) piggybacked on 3rd ACK -> CONNECT 57.144.244.1:5222
        byte[] noise = Encoding.ASCII.GetBytes("META-NOISE-HELLO-5222");
        bridge.HandleOutbound(BuildTcpV4(clientV4, 51004, metaV4, 5222, 9000, 0, 0x02, []), 1, 0);
        if (!inbox.TryTake(out var sa2, 1500) || (sa2[33] & 0x12) != 0x12)
            throw new Exception("Missing SYN-ACK for 5222");
        uint srvSeq2 = System.Buffers.Binary.BinaryPrimitives.ReadUInt32BigEndian(sa2.AsSpan(24, 4)) + 1;
        bridge.HandleOutbound(BuildTcpV4(clientV4, 51004, metaV4, 5222, 9001, srvSeq2, 0x18, noise), 1, 0);
        var echoed2 = CollectEcho(inbox, bridge, clientV4, 51004, metaV4, 5222, 9001 + (uint)noise.Length, noise.Length, false);
        if (!echoed2.SequenceEqual(noise)) throw new Exception("Port 5222 echo mismatch");
        if (!connectTargets.Contains("57.144.244.1:5222"))
            throw new Exception("Expected CONNECT 57.144.244.1:5222");

        // 6. IPv6 TCP to Meta IPv6
        byte[] v6Data = Encoding.ASCII.GetBytes("META-IPV6-PING");
        bridge.HandleOutbound(BuildTcpV6(clientV6, 51005, metaV6, 5222, 7000, 0, 0x02, []), 1, 0);
        if (!inbox.TryTake(out var sa3, 1500) || (sa3[53] & 0x12) != 0x12)
            throw new Exception("Missing IPv6 SYN-ACK");
        uint srvSeq3 = System.Buffers.Binary.BinaryPrimitives.ReadUInt32BigEndian(sa3.AsSpan(44, 4)) + 1;
        bridge.HandleOutbound(BuildTcpV6(clientV6, 51005, metaV6, 5222, 7001, srvSeq3, 0x18, v6Data), 1, 0);
        var echoed3 = CollectEcho(inbox, bridge, clientV6, 51005, metaV6, 5222, 7001 + (uint)v6Data.Length, v6Data.Length, true);
        if (!echoed3.SequenceEqual(v6Data)) throw new Exception("IPv6 TCP echo mismatch");

        cts.Cancel();
        mockProxy.Stop();
        try { acceptTask.Wait(500); } catch { }
    }

    private static byte[] CollectEcho(System.Collections.Concurrent.BlockingCollection<byte[]> inbox, MetaPacketBridge bridge,
        byte[] srcIp, int srcPort, byte[] dstIp, int dstPort, uint cliNextSeq, int wantLen, bool v6)
    {
        var got = new MemoryStream();
        var deadline = Environment.TickCount64 + 4000;
        while (got.Length < wantLen && Environment.TickCount64 < deadline)
        {
            if (!inbox.TryTake(out var pkt, 200)) continue;
            int ipLen = v6 ? 40 : (pkt[0] & 0x0F) * 4;
            int tcpOff = ((pkt[ipLen + 12] >> 4) & 0x0F) * 4;
            int dataLen = pkt.Length - ipLen - tcpOff;
            if (dataLen > 0)
            {
                got.Write(pkt, ipLen + tcpOff, dataLen);
                uint seq = System.Buffers.Binary.BinaryPrimitives.ReadUInt32BigEndian(pkt.AsSpan(ipLen + 4, 4)) + (uint)dataLen;
                var ack = v6
                    ? BuildTcpV6(srcIp, srcPort, dstIp, dstPort, cliNextSeq, seq, 0x10, [])
                    : BuildTcpV4(srcIp, srcPort, dstIp, dstPort, cliNextSeq, seq, 0x10, []);
                bridge.HandleOutbound(ack, 1, 0);
            }
        }
        return got.ToArray();
    }

    private static byte[] BuildClientHello(string sni, int totalTarget)
    {
        byte[] host = Encoding.ASCII.GetBytes(sni);
        using var ext = new MemoryStream();
        int padLen = Math.Max(100, totalTarget - 120 - host.Length);
        // Padding extension (21) before SNI to simulate post-quantum keyshare pushing SNI past 1400 B
        ext.Write([0x00, 0x15, (byte)(padLen >> 8), (byte)(padLen & 0xFF)]);
        ext.Write(new byte[padLen]);
        // SNI extension (0)
        int sniListLen = 3 + host.Length;
        int sniExtLen = 2 + sniListLen;
        ext.Write([0x00, 0x00, (byte)(sniExtLen >> 8), (byte)(sniExtLen & 0xFF), (byte)(sniListLen >> 8), (byte)(sniListLen & 0xFF), 0x00, (byte)(host.Length >> 8), (byte)(host.Length & 0xFF)]);
        ext.Write(host);
        byte[] exts = ext.ToArray();
        using var hs = new MemoryStream();
        hs.Write([0x03, 0x03]); // TLS 1.2
        hs.Write(new byte[32]); // random
        hs.WriteByte(0); // sid
        hs.Write([0x00, 0x02, 0x13, 0x01]); // cipher suite
        hs.Write([0x01, 0x00]); // compression
        hs.Write([(byte)(exts.Length >> 8), (byte)(exts.Length & 0xFF)]);
        hs.Write(exts);
        byte[] body = hs.ToArray();
        var rec = new byte[5 + 4 + body.Length];
        int recLen = 4 + body.Length;
        rec[0] = 0x16; rec[1] = 0x03; rec[2] = 0x01;
        rec[3] = (byte)(recLen >> 8); rec[4] = (byte)(recLen & 0xFF);
        rec[5] = 0x01;
        rec[6] = (byte)(body.Length >> 16); rec[7] = (byte)(body.Length >> 8); rec[8] = (byte)(body.Length & 0xFF);
        Buffer.BlockCopy(body, 0, rec, 9, body.Length);
        return rec;
    }

    private static byte[] BuildUdpV4(byte[] src, int sp, byte[] dst, int dp, byte[] payload)
    {
        int len = 28 + payload.Length;
        var p = new byte[len];
        p[0] = 0x45;
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(2, 2), (ushort)len);
        p[8] = 64; p[9] = 17;
        src.CopyTo(p, 12); dst.CopyTo(p, 16);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(20, 2), (ushort)sp);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(22, 2), (ushort)dp);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(24, 2), (ushort)(8 + payload.Length));
        payload.CopyTo(p, 28);
        return p;
    }

    private static byte[] BuildUdpV6(byte[] src, int sp, byte[] dst, int dp, byte[] payload)
    {
        int plen = 8 + payload.Length;
        var p = new byte[40 + plen];
        p[0] = 0x60;
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(4, 2), (ushort)plen);
        p[6] = 17; p[7] = 64;
        src.CopyTo(p, 8); dst.CopyTo(p, 24);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(40, 2), (ushort)sp);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(42, 2), (ushort)dp);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(44, 2), (ushort)plen);
        payload.CopyTo(p, 48);
        return p;
    }

    private static byte[] BuildTcpV4(byte[] src, int sp, byte[] dst, int dp, uint seq, uint ack, byte flags, byte[] payload)
    {
        int len = 40 + payload.Length;
        var p = new byte[len];
        p[0] = 0x45;
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(2, 2), (ushort)len);
        p[8] = 64; p[9] = 6;
        src.CopyTo(p, 12); dst.CopyTo(p, 16);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(20, 2), (ushort)sp);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(22, 2), (ushort)dp);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(p.AsSpan(24, 4), seq);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(p.AsSpan(28, 4), ack);
        p[32] = 0x50; p[33] = flags;
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(34, 2), 65535);
        payload.CopyTo(p, 40);
        return p;
    }

    private static byte[] BuildTcpV6(byte[] src, int sp, byte[] dst, int dp, uint seq, uint ack, byte flags, byte[] payload)
    {
        int plen = 20 + payload.Length;
        var p = new byte[40 + plen];
        p[0] = 0x60;
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(4, 2), (ushort)plen);
        p[6] = 6; p[7] = 64;
        src.CopyTo(p, 8); dst.CopyTo(p, 24);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(40, 2), (ushort)sp);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(42, 2), (ushort)dp);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(p.AsSpan(44, 4), seq);
        System.Buffers.Binary.BinaryPrimitives.WriteUInt32BigEndian(p.AsSpan(48, 4), ack);
        p[52] = 0x50; p[53] = flags;
        System.Buffers.Binary.BinaryPrimitives.WriteUInt16BigEndian(p.AsSpan(54, 2), 65535);
        payload.CopyTo(p, 60);
        return p;
    }
}

static class Pac
{
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct Options { public int Flags, Detect; public string Url; public IntPtr Reserved; public int Extra, AutoLogon; }
    [StructLayout(LayoutKind.Sequential)]
    struct Info { public int Access; public IntPtr Proxy, Bypass; }
    [DllImport("winhttp.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern IntPtr WinHttpOpen(string agent, int access, string? server, string? bypass, int flags);
    [DllImport("winhttp.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool WinHttpGetProxyForUrl(IntPtr session, string target, ref Options options, out Info info);
    [DllImport("winhttp.dll")]
    static extern bool WinHttpCloseHandle(IntPtr session);
    [DllImport("kernel32.dll")]
    static extern IntPtr GlobalFree(IntPtr pointer);

    public static string Resolve(string pac, string host)
    {
        var handle = WinHttpOpen("Relay routing tests", 1, null, null, 0);
        try
        {
            var options = new Options { Flags = 2, Url = pac };
            string target = host.Contains(':') ? $"https://[{host}]/" : $"https://{host}/";
            if (!WinHttpGetProxyForUrl(handle, target, ref options, out var info))
                throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error(), "PAC evaluation failed for " + host);
            try { return Marshal.PtrToStringUni(info.Proxy) ?? "DIRECT"; }
            finally { GlobalFree(info.Proxy); GlobalFree(info.Bypass); }
        }
        finally { WinHttpCloseHandle(handle); }
    }
}
