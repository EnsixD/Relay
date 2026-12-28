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

// No registry writes or external connections. Use WinHTTP's real PAC evaluator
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
    Direct = "https://example.net/path, *.force.localtest, пример.com",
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
            "xn--e1afmkfd.com", "пример.com"
        ];
        string[] russian = ["news.ya.ru", "vk.com", "ya.ru", "test.su", "xn--e1afmkfd.xn--p1ai", "yastatic.net"];
        string[] rest = ["tanki.su.example.com", "notsteamcommunity.com", "notlesta.games", "vkplay.com.example",
                         "random.akamaihd.net", "example.com", "1.1.1.1", "2606:4700:4700::1111"];
        var cases = new Dictionary<string, bool>();
        foreach (var host in direct) cases.Add(host, false);
        foreach (var host in russian) cases.Add(host, false);
        foreach (var host in rest) cases.Add(host, true);
        foreach (var host in new[] {"force.test", "abc.force.test", "www.youtube.com", "chatgpt.com", "auth.openai.com", "api.openai.com", "antigravity.google", "daily-cloudcode-pa.googleapis.com"}) cases.Add(host, true);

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
