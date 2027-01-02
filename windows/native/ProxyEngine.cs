using System.Buffers.Binary;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Security.Principal;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;
using Microsoft.Win32;

namespace Relay;

public sealed record ProxyConfig(
    [property: JsonPropertyName("scheme")] string Scheme,
    [property: JsonPropertyName("server")] string Server,
    [property: JsonPropertyName("server_port")] int ServerPort,
    [property: JsonPropertyName("username")] string Username,
    [property: JsonPropertyName("password")] string Password,
    [property: JsonPropertyName("cert")] string? Cert = null,
    [property: JsonPropertyName("pin")] string? Pin = null
);

public sealed class RoutingPrefs
{
    [JsonPropertyName("routingVersion")] public int RoutingVersion { get; set; }
    [JsonPropertyName("system")] public bool SystemProxy { get; set; } = true;
    [JsonPropertyName("telegram")] public bool TelegramProxy { get; set; } = true;
    [JsonPropertyName("discordVoice")] public bool DiscordVoice { get; set; } = true;
    [JsonPropertyName("metaRouting")] public bool MetaRouting { get; set; } = true;
    [JsonPropertyName("bypass")] public bool Bypass { get; set; } = true;
    [JsonPropertyName("selective")] public bool Selective { get; set; } = false;
    [JsonPropertyName("force")] public string Force { get; set; } = "";
    [JsonPropertyName("direct")] public string Direct { get; set; } = "";
}

public sealed class UiPrefs
{
    public bool Ru { get; set; } = true;
    public bool Light { get; set; } = false;
    public int Accent { get; set; }
    public string[]? Favorites { get; set; }
}

public sealed record DesktopAppItem(
    string Title,
    string DownloadUrl,
    string[] WinPaths,
    string[] MsixPrefixes,
    string LogoResource,
    bool Mono = false,
    bool WhitePlate = false
);

public sealed record WebServiceItem(string Title, string Url, string LogoResource, bool Mono = false);

public sealed record DetectedApp(string? ExePath, string? MsixAumid)
{
    public bool IsInstalled => ExePath is not null || MsixAumid is not null;
}

public sealed class CheckResult
{
    public string Ip { get; init; } = "";
    public long Ms { get; init; }
}

public sealed class ProxyEngine
{
    private static readonly Lazy<ProxyEngine> Singleton = new(() => new ProxyEngine());
    public static ProxyEngine Instance => Singleton.Value;

    private const string RelayLinkPrefix = "relay://v1/";
    private static readonly string[] LabelDigests =
    [
        "JBEhA-ZvP8PFxwTymu8XfiGwd3TwTfprb0v2Ehk-VUQ",
        "5LYLZDgxxuTMRZlWlu7fcb8LEFjc7Q18qT2SNyWSPQw",
    ];
    private const string InternetSettingsKey = @"Software\Microsoft\Windows\CurrentVersion\Internet Settings";
    public static readonly DesktopAppItem[] DesktopApps = BuildDesktopApps();
    public static readonly WebServiceItem[] WebServices = BuildWebServices();

    private static DesktopAppItem[] BuildDesktopApps()
    {
        var appData = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);
        var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var pf = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles);
        var pf86 = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86);
        return
        [
            new("ChatGPT", "https://chatgpt.com/download/",
                [Path.Combine(local, "Programs", "ChatGPT", "ChatGPT.exe")],
                ["OpenAI.ChatGPT"],
                "assets/logo_openai", Mono: true),
            new("Codex", "https://openai.com/codex/",
                [Path.Combine(local, "Programs", "Codex", "Codex.exe")],
                ["OpenAI.Codex_"], "assets/logo_codex", Mono: true),
            new("Claude", "https://claude.com/download",
                [Path.Combine(local, "AnthropicClaude", "claude.exe"), Path.Combine(local, "Programs", "claude-desktop", "Claude.exe")],
                ["Claude_"],
                "assets/logo_anthropic.png"),
            new("Antigravity", "https://antigravity.google/download",
                [Path.Combine(local, "Programs", "Antigravity", "Antigravity.exe"),
                 Path.Combine(pf, "Antigravity", "Antigravity.exe")],
                [],
                "assets/logo_antigravity.png"),
            new("Antigravity IDE", "https://antigravity.google/download",
                [Path.Combine(local, "Programs", "Antigravity IDE", "Antigravity IDE.exe"),
                 Path.Combine(pf, "Antigravity IDE", "Antigravity IDE.exe")],
                [],
                "assets/logo_antigravity.png"),
            new("Telegram", "https://desktop.telegram.org/",
                [Path.Combine(appData, "Telegram Desktop", "Telegram.exe")],
                ["TelegramMessengerLLP.TelegramDesktop_"],
                "assets/logo_telegram.png"),
            new("Discord", "https://discord.com/download",
                [Path.Combine(local, "Discord", "Update.exe")],
                [],
                "assets/logo_discord.png"),
            new("Facebook", "https://www.facebook.com/",
                [],
                ["FACEBOOK.FACEBOOK_"],
                "assets/logo_facebook.png"),
            new("Messenger", "https://www.messenger.com/",
                [Path.Combine(local, "Programs", "Messenger", "Messenger.exe")],
                ["FACEBOOK.317180B0BB486_", "Facebook.Messenger_"],
                "assets/logo_messenger.png"),
            new("Firefox", "https://www.mozilla.org/firefox/new/",
                [Path.Combine(pf, "Mozilla Firefox", "firefox.exe"), Path.Combine(pf86, "Mozilla Firefox", "firefox.exe")],
                ["Mozilla.Firefox_"],
                "assets/logo_firefox.png"),
            new("Cursor", "https://cursor.com/download",
                [Path.Combine(local, "Programs", "cursor", "Cursor.exe")],
                [],
                "assets/logo_cursor", Mono: true),
        ];
    }

    private static WebServiceItem[] BuildWebServices() =>
    [
        new("ChatGPT", "chatgpt.com", "assets/logo_openai", Mono: true),
        new("Claude", "claude.ai", "assets/logo_anthropic.png"),
        new("Gemini", "gemini.google.com", "assets/logo_gemini.png"),
        new("Telegram", "web.telegram.org", "assets/logo_telegram.png"),
        new("Discord", "discord.com/app", "assets/logo_discord.png"),
        new("YouTube", "www.youtube.com", "assets/logo_youtube.png"),
        new("Facebook", "www.facebook.com", "assets/logo_facebook.png"),
        new("Messenger", "www.messenger.com", "assets/logo_messenger.png"),
        new("Instagram", "www.instagram.com", "assets/logo_instagram.png"),
        new("Perplexity", "www.perplexity.ai", "assets/logo_perplexity.png"),
        new("Grok", "grok.com", "assets/logo_grok", Mono: true),
        new("DeepSeek", "chat.deepseek.com", "assets/logo_deepseek.png"),
        new("X", "x.com", "assets/logo_x", Mono: true),
        new("Reddit", "www.reddit.com", "assets/logo_reddit.png"),
    ];

    private readonly string _root;
    private readonly string _configPath;
    private readonly string _routesPath;
    private readonly string _uiPath;
    private readonly string _diagLogPath;
    private readonly string _relayNetPath;
    private readonly string _winwsDir;
    private readonly object _gate = new();
    private readonly object _logGate = new();
    private readonly Queue<string> _coreLogs = new();

    private volatile Process? _core;
    private Process? _cachedHttp;
    private Process? _winws;
    private MetaDivert? _metaDivert;
    private string? _winwsStopFile;
    private string? _winwsTarget;
    private int _port;
    private volatile bool _paused;
    private volatile bool _shuttingDown;
    private int _coreGeneration;
    private int _networkGeneration;
    private readonly Queue<long> _restartTimes = new();
    private ProxyConfig? _proxy;
    private RoutingPrefs _routes = new();
    private volatile CancellationTokenSource? _activeCheckCts;

    public ProxyConfig? Proxy => _proxy;
    public RoutingPrefs Routes => _routes;
    public UiPrefs Ui { get; private set; } = new();
    public int Port => _port;
    public bool Paused => _paused;
    // Do not take the worker lock on the WPF dispatcher. Exited clears this reference.
    public bool IsRunning => _core is not null;
    public bool IsWinwsRunning
    {
        get
        {
            lock (_gate)
            {
                if (_winws is { HasExited: false }) return true;
            }
            try { return Process.GetProcessesByName("winws2").Length > 0; } catch { return false; }
        }
    }
    public string LastIp { get; private set; } = "";
    public long LastMs { get; private set; }
    public string ProxyName => _proxy is null ? "" : GetLabel(_proxy.Scheme, _proxy.Server, _proxy.ServerPort);
    public event Action? ConnectionDropped;

    private static string BuildWinwsArgs()
    {
        // Only Discord Voice/Media. The Go transport owns its TLS handshake.
        var sb = new StringBuilder();
        sb.Append("--wf-tcp-out=2053,2083,2087,2096,8443 ");
        sb.Append("--wf-udp-out=19294-19344,50000-65535 ");
        sb.Append("--blob=zero4:0x00000000 ");
        sb.Append("--lua-init=@discord_blobs.lua ");
        sb.Append("--lua-init=@zapret-lib.lua ");
        sb.Append("--lua-init=@zapret-antidpi.lua ");
        sb.Append("--name=\"Discord Voice\" ");
        sb.Append("--filter-udp=19294-19344,50000-65535 ");
        sb.Append("--filter-l7=discord,stun ");
        sb.Append("--payload=discord_ip_discovery,stun ");
        sb.Append("--lua-desync=fake:blob=ACTIVE_DISCORD:repeats=6 ");
        sb.Append("--lua-desync=fake:blob=quic_google2:repeats=3 ");
        sb.Append("--new ");
        sb.Append("--name=\"Discord Media\" ");
        sb.Append("--filter-tcp=2053,2083,2087,2096,8443 ");
        sb.Append("--hostlist-domains=discord.media ");
        sb.Append("--payload=tls_client_hello ");
        sb.Append("--lua-desync=multisplit:pos=1:seqovl=681:seqovl_pattern=tls_google");
        return sb.ToString();
    }

    [DllImport("wininet.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool InternetSetOptionW(IntPtr hInternet, int dwOption, IntPtr lpBuffer, int dwBufferLength);

    [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern IntPtr SendMessageTimeoutW(
        IntPtr hWnd, uint Msg, UIntPtr wParam, string lParam, uint fuFlags, uint uTimeout, out UIntPtr lpdwResult);

    [StructLayout(LayoutKind.Explicit)]
    private struct InternetPerConnOptionValue
    {
        [FieldOffset(0)] public uint dwValue;
        [FieldOffset(0)] public IntPtr pszValue;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct InternetPerConnOption
    {
        public uint dwOption;
        public InternetPerConnOptionValue Value;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct InternetPerConnOptionList
    {
        public int dwSize;
        public IntPtr pszConnection;
        public int dwOptionCount;
        public int dwOptionError;
        public IntPtr pOptions;
    }

    private const int INTERNET_OPTION_REFRESH = 37;
    private const int INTERNET_OPTION_SETTINGS_CHANGED = 39;
    private const int INTERNET_OPTION_PER_CONNECTION_OPTION = 75;
    private const int INTERNET_OPTION_PROXY_SETTINGS_CHANGED = 95;
    private const uint INTERNET_PER_CONN_FLAGS = 1;
    private const uint INTERNET_PER_CONN_PROXY_SERVER = 2;
    private const uint INTERNET_PER_CONN_PROXY_BYPASS = 3;
    private const uint PROXY_TYPE_DIRECT = 0x00000001;
    private const uint PROXY_TYPE_PROXY = 0x00000002;
    private const string LocalBypass = "<local>;localhost;127.*;[::1];*.local;*.ru;*.su;*.xn--p1ai";
    private const uint INTERNET_PER_CONN_AUTOCONFIG_URL = 4;

    private ProxyEngine()
    {
        _root = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "relay-ai");
        Directory.CreateDirectory(_root);
        _configPath = Path.Combine(_root, "native-proxy.dat");
        _routesPath = Path.Combine(_root, "native-routes.json");
        _uiPath = Path.Combine(_root, "native-ui.json");
        _diagLogPath = Path.Combine(_root, "last-connect.log");
        _relayNetPath = Path.Combine(AppContext.BaseDirectory, "relay-net.exe");
        _winwsDir = Path.Combine(AppContext.BaseDirectory, "winws");
        Load();
        System.Net.NetworkInformation.NetworkChange.NetworkAddressChanged += OnNetworkChanged;
        if ((_paused && _port > 0) || File.Exists(Path.Combine(_root, "native-system-lease.dat")))
            SetSystemProxy(null);
    }

    private void Load()
    {
        try
        {
            if (File.Exists(_uiPath))
                Ui = JsonSerializer.Deserialize<UiPrefs>(File.ReadAllText(_uiPath)) ?? new();
        }
        catch { Ui = new(); }

        try
        {
            if (File.Exists(_routesPath))
                _routes = JsonSerializer.Deserialize<RoutingPrefs>(File.ReadAllText(_routesPath)) ?? new();
        }
        catch { _routes = new(); }
        _routes.RoutingVersion = 2;
        _routes.Selective = false;
        _routes.Bypass = true;
        _routes.Force = "";

        try
        {
            if (File.Exists(_configPath))
            {
                var enc = File.ReadAllBytes(_configPath);
                var raw = ProtectedData.Unprotect(enc, null, DataProtectionScope.CurrentUser);
                var doc = JsonSerializer.Deserialize<StoredState>(raw);
                if (doc?.Proxy is not null)
                {
                    _proxy = doc.Proxy;
                    _port = doc.Port;
                    _paused = doc.Paused;
                }
            }
        }
        catch { _proxy = null; }
    }

    private sealed class StoredState
    {
        public ProxyConfig? Proxy { get; set; }
        public int Port { get; set; }
        public bool Paused { get; set; }
    }

    private void Persist()
    {
        if (_proxy is null)
        {
            if (File.Exists(_configPath)) File.Delete(_configPath);
            return;
        }
        PersistConnection(_proxy, _port, _paused);
    }

    private void PersistConnection(ProxyConfig proxy, int port, bool paused)
    {
        var bytes = JsonSerializer.SerializeToUtf8Bytes(new StoredState { Proxy = proxy, Port = port, Paused = paused });
        var enc = ProtectedData.Protect(bytes, null, DataProtectionScope.CurrentUser);
        var temp = _configPath + ".tmp";
        File.WriteAllBytes(temp, enc);
        File.Move(temp, _configPath, overwrite: true);
    }

    private const string RunKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string RunValueName = "Relay";

    public static bool IsAutoStartEnabled()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: false);
            return key?.GetValue(RunValueName) is string s && !string.IsNullOrWhiteSpace(s);
        }
        catch { return false; }
    }

    public static void SetAutoStart(bool enabled)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: true);
            if (key is null) return;
            if (enabled)
            {
                var exe = Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "Relay.exe");
                key.SetValue(RunValueName, $"\"{exe}\" --tray", RegistryValueKind.String);
            }
            else
            {
                key.DeleteValue(RunValueName, throwOnMissingValue: false);
            }
        }
        catch { }
    }

    public void SaveUi(bool ru, bool light, int? accent = null, string[]? favorites = null)
    {
        Ui = new UiPrefs { Ru = ru, Light = light, Accent = accent ?? Ui.Accent, Favorites = favorites ?? Ui.Favorites };
        try { File.WriteAllText(_uiPath, JsonSerializer.Serialize(Ui)); } catch { }
    }

    public static string GetLabel(string scheme, string host, int port)
    {
        var endpoint = $"{scheme.ToLowerInvariant()}://{host.ToLowerInvariant()}:{port}";
        var digest = Base64UrlEncode(SHA256.HashData(Encoding.UTF8.GetBytes(endpoint)));
        return Array.IndexOf(LabelDigests, digest) >= 0 ? "RelayProxy" : "";
    }

    private static string Base64UrlEncode(byte[] bytes) =>
        Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    private static byte[] Base64UrlDecode(string text)
    {
        var s = text.Replace('-', '+').Replace('_', '/');
        while (s.Length % 4 != 0) s += '=';
        return Convert.FromBase64String(s);
    }

    public static string ExpandRelayLink(string input)
    {
        if (!input.StartsWith(RelayLinkPrefix, StringComparison.Ordinal))
            return input;
        var raw = input[RelayLinkPrefix.Length..];
        if (raw.Length != 94) throw new ArgumentException("Invalid relay://v1/ link.");
        var bytes = Base64UrlDecode(raw);
        if (bytes.Length != 70 || Base64UrlEncode(bytes) != raw)
            throw new ArgumentException("Invalid relay://v1/ link.");
        var ip = new IPAddress(bytes.AsSpan(0, 4)).ToString();
        var port = BinaryPrimitives.ReadUInt16BigEndian(bytes.AsSpan(4, 2));
        if (port == 0) throw new ArgumentException("Invalid relay://v1/ port.");
        var key = Base64UrlEncode(bytes.AsSpan(6, 32).ToArray());
        var pin = Base64UrlEncode(bytes.AsSpan(38, 32).ToArray());
        return $"https://relay:{key}@{ip}:{port}#pin={pin}";
    }

    public static ProxyConfig ParseLink(string input, string defaultScheme = "http")
    {
        var raw = ExpandRelayLink((input ?? "").Trim());
        if (string.IsNullOrEmpty(raw) || raw.Length > 2048 || raw.Any(char.IsControl))
            throw new ArgumentException("Empty or oversized proxy link.");

        string scheme = defaultScheme.ToLowerInvariant();
        int sep = raw.IndexOf("://", StringComparison.Ordinal);
        if (sep >= 0)
        {
            scheme = raw[..sep].ToLowerInvariant();
            raw = raw[(sep + 3)..];
        }
        if (scheme == "socks5h") scheme = "socks5";
        if (scheme is not ("http" or "https" or "socks5"))
            throw new ArgumentException("Unsupported protocol.");

        string? pin = null;
        string? cert = null;
        int pinIdx = raw.LastIndexOf("#pin=", StringComparison.Ordinal);
        if (pinIdx >= 0)
        {
            pin = raw[(pinIdx + 5)..];
            if (scheme != "https" || !Regex.IsMatch(pin, "^[A-Za-z0-9_-]{43}$") || Base64UrlEncode(Base64UrlDecode(pin)) != pin)
                throw new ArgumentException("Invalid TLS pin.");
            raw = raw[..pinIdx];
        }
        int certIdx = raw.LastIndexOf("#relay-cert=", StringComparison.Ordinal);
        if (certIdx >= 0)
        {
            var encoded = raw[(certIdx + 12)..];
            if (pin is not null || scheme != "https" || !Regex.IsMatch(encoded, "^[A-Za-z0-9_-]+$"))
                throw new ArgumentException("Invalid TLS certificate.");
            var der = Base64UrlDecode(encoded);
            using var parsedCert = X509CertificateLoader.LoadCertificate(der);
            cert = PemEncoding.WriteString("CERTIFICATE", parsedCert.RawData);
            raw = raw[..certIdx];
        }

        string user = "", pass = "";
        var parts = raw.Split(':', 4);
        if (parts.Length == 4 && Regex.IsMatch(parts[1], "^[0-9]+$") && !raw.StartsWith('[') && !parts[2].Contains('@'))
        {
            raw = $"{parts[0]}:{parts[1]}";
            user = parts[2];
            pass = parts[3];
        }
        else if (raw.Contains('@'))
        {
            int at = raw.LastIndexOf('@');
            var auth = raw[..at].Split(':', 2);
            user = Uri.UnescapeDataString(auth[0]);
            if (auth.Length == 2) pass = Uri.UnescapeDataString(auth[1]);
            raw = raw[(at + 1)..];
        }

        if (user.Any(char.IsControl) || pass.Any(char.IsControl) || (user.Length == 0 && pass.Length > 0) ||
            (scheme == "socks5" && (Encoding.UTF8.GetByteCount(user) > 255 || Encoding.UTF8.GetByteCount(pass) > 255)) ||
            !Regex.IsMatch(raw, @"^(?:\[[^\]]+\]|[^@:/?#\\\s]+):[0-9]{1,5}/?$"))
            throw new ArgumentException("Invalid proxy authority.");
        var uri = new Uri($"http://{raw}");
        var host = uri.IdnHost;
        if (host.StartsWith('[') && host.EndsWith(']')) host = host[1..^1];
        if (string.IsNullOrEmpty(host) || uri.Port is < 1 or > 65535)
            throw new ArgumentException("Invalid host or port.");

        // When a 32-byte leaf pin is present (e.g. relay://v1/...), pass it straight to relay-net
        // without blocking import on a pre-flight TLS ClientHello (which carrier DPI may drop).
        return new ProxyConfig(scheme, host, uri.Port, user, pass, cert, pin);
    }

    private static int GetFreePort()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        return ((IPEndPoint)listener.LocalEndpoint).Port;
    }

    private void AppendCoreLog(string? line)
    {
        if (string.IsNullOrWhiteSpace(line)) return;
        lock (_logGate)
        {
            _coreLogs.Enqueue(line.Trim());
            while (_coreLogs.Count > 40) _coreLogs.Dequeue();
        }
    }

    private void ClearCoreLog()
    {
        lock (_logGate) _coreLogs.Clear();
    }

    private void WriteDiagnosticLog(string stage, ProxyConfig? proxy, int port, Exception? ex, CheckResult? ok = null)
    {
        try
        {
            string[] lines;
            lock (_logGate) lines = [.. _coreLogs];
            var sb = new StringBuilder();
            sb.AppendLine($"TimeLocal: {DateTime.Now:yyyy-MM-dd HH:mm:ss.fff}");
            sb.AppendLine($"Stage: {stage}");
            sb.AppendLine($"Status: {(ex is null ? "OK" : "FAILED")}");
            if (proxy is not null)
                sb.AppendLine($"Upstream: scheme={proxy.Scheme} port={proxy.ServerPort} hasCert={!string.IsNullOrEmpty(proxy.Cert)} hasPin={!string.IsNullOrEmpty(proxy.Pin)}");
            sb.AppendLine($"LocalPort: {port} Selective={_routes.Selective} Bypass={_routes.Bypass} SysProxy={_routes.SystemProxy} Winws={_routes.DiscordVoice} Meta={_routes.MetaRouting} WinwsActive={IsWinwsRunning}");
            if (ok is not null)
                sb.AppendLine($"Result: ms={ok.Ms}");
            if (ex is not null)
                sb.AppendLine($"Error: {ex.GetType().Name}: {ex.Message}");
            if (lines.Length > 0)
            {
                sb.AppendLine("--- relay-net stderr ---");
                foreach (var l in lines) sb.AppendLine(l);
            }
            File.WriteAllText(_diagLogPath, sb.ToString());
        }
        catch { }
    }

    private Process StartCoreProcess(ProxyConfig proxy, int port, Action? releasePort = null)
    {
        ClearCoreLog();
        return StartLocalProcess(_relayNetPath, port, WindowsRouting.Build(_routes, port, proxy),
            releasePort, AppendCoreLog, OnCoreExited);
    }

    internal static Process StartLocalProcess(string path, int port, string? config, Action? releasePort,
        Action<string?> log, Action<Process>? exited = null)
    {
        if (!File.Exists(path))
            throw new FileNotFoundException("relay-net.exe not found next to Relay.exe.");
        var psi = new ProcessStartInfo(path)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            StandardInputEncoding = new UTF8Encoding(false),
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        psi.ArgumentList.Add(config is null ? "cached-http" : "managed");
        if (releasePort != null) psi.ArgumentList.Add("handoff");
        var proc = Process.Start(psi) ?? throw new InvalidOperationException("Failed to start relay-net.exe.");
        try
        {
            // A TCP probe can succeed against a different application that won the port race.
            // Accept readiness only from this child after bind, and keep stdin open as a lease.
            void Expect(string status)
            {
                var line = proc.StandardOutput.ReadLineAsync();
                if (!line.Wait(TimeSpan.FromSeconds(4)) || line.Result != $"{status} {port}" || proc.HasExited)
                    throw new InvalidOperationException("Local proxy failed to bind.");
            }
            proc.ErrorDataReceived += (_, e) => log(e.Data);
            proc.BeginErrorReadLine();
            proc.StandardInput.WriteLine(config ?? JsonSerializer.Serialize(new { port }));
            proc.StandardInput.Flush();
            if (releasePort != null)
            {
                Expect("BIND");
                releasePort();
                proc.StandardInput.WriteLine(port);
                proc.StandardInput.Flush();
            }
            Expect("READY");
            if (exited != null)
            {
                proc.Exited += (_, _) => exited(proc);
                proc.EnableRaisingEvents = true;
            }
            return proc;
        }
        catch
        {
            StopLocalProcess(proc);
            throw;
        }
    }

    internal static async Task<CheckResult> ProbeLocalPortAsync(int port, CancellationToken ct)
    {
        // Use the first valid result. A down IP service must not hold up the
        // working proxy, and a successful cold request needs no second sample.
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(ct);
        lifetime.CancelAfter(TimeSpan.FromSeconds(18));
        var token = lifetime.Token;
        using var http = new HttpClient(new SocketsHttpHandler
        {
            Proxy = new WebProxy(IPAddress.Loopback.ToString(), port),
            AllowAutoRedirect = false,
            UseCookies = false,
            MaxResponseHeadersLength = 16
        }) { MaxResponseContentBufferSize = 128 };
        async Task<CheckResult?> Query(string host)
        {
            try
            {
                using var request = new HttpRequestMessage(HttpMethod.Get, $"http://{host}/");
                request.Headers.Add("X-Relay-Probe", "1");
                request.Headers.ConnectionClose = true;
                var sw = Stopwatch.StartNew();
                using var response = await http.SendAsync(request, token).ConfigureAwait(false);
                if (response.StatusCode != HttpStatusCode.OK) return null;
                var ip = (await response.Content.ReadAsStringAsync(token).ConfigureAwait(false)).Trim();
                if ((!ip.Contains('.') && !ip.Contains(':')) || !IPAddress.TryParse(ip, out var address)) return null;
                return new CheckResult { Ip = address.ToString(), Ms = Math.Max(1, sw.ElapsedMilliseconds) };
            }
            catch (Exception ex) when (ex is HttpRequestException or IOException or OperationCanceledException)
            {
                return null;
            }
        }

        try
        {
            var primary = Query("api.ipify.org");
            if (await Task.WhenAny(primary, Task.Delay(1200, token)).ConfigureAwait(false) == primary &&
                await primary.ConfigureAwait(false) is { } result) return result;
            token.ThrowIfCancellationRequested();
            var backup = Query("checkip.amazonaws.com");
            var first = await Task.WhenAny(primary, backup).ConfigureAwait(false);
            var second = first == primary ? backup : primary;
            var valid = await first.ConfigureAwait(false) ?? await second.ConfigureAwait(false);
            token.ThrowIfCancellationRequested();
            return valid ?? throw new IOException("No valid response from the IP check services.");
        }
        finally { lifetime.Cancel(); }
    }

    public void CancelCheck()
    {
        try { _activeCheckCts?.Cancel(); } catch { }
    }

    public async Task<CheckResult> SaveAndConnectAsync(ProxyConfig proposed)
    {
        var cts = new CancellationTokenSource(TimeSpan.FromSeconds(25));
        _activeCheckCts = cts;
        int trialPort = 0;
        Process? trial = null;
        try
        {
            trialPort = GetFreePort();
            trial = await Task.Run(() => StartCoreProcess(proposed, trialPort), cts.Token).ConfigureAwait(false);
            var res = await ProbeLocalPortAsync(trialPort, cts.Token).ConfigureAwait(false);
            cts.Token.ThrowIfCancellationRequested();
            lock (_gate)
            {
                cts.Token.ThrowIfCancellationRequested();
                if (_shuttingDown || !ReferenceEquals(_activeCheckCts, cts) || trial.HasExited)
                    throw new OperationCanceledException();
                // Keep the working session until the system settings and storage both succeed.
                try
                {
                    SetSystemProxy(_routes.SystemProxy ? trialPort : null);
                    PersistConnection(proposed, trialPort, false);
                }
                catch
                {
                    SetSystemProxy(_routes.SystemProxy && IsRunning && !_paused ? _port : null);
                    throw;
                }
                StopCoreUnsafe();
                StopCachedHttpUnsafe();
                _proxy = proposed;
                _port = trialPort;
                _paused = false;
                _core = trial;
                LastIp = res.Ip;
                LastMs = res.Ms;
            }
            WriteDiagnosticLog("SaveAndConnect", proposed, trialPort, null, res);
            if (_routes.DiscordVoice || _routes.MetaRouting) _ = Task.Run(() => EnsureWinwsStarted(proposed.ServerPort, proposed.Server, requireCore: true, waitReady: false));
            return res;
        }
        catch (Exception ex)
        {
            WriteDiagnosticLog("SaveAndConnect", proposed, trialPort, ex);
            try { if (trial is { HasExited: false }) trial.Kill(true); } catch { }
            trial?.Dispose();
            throw;
        }
        finally
        {
            Interlocked.CompareExchange(ref _activeCheckCts, null, cts);
            cts.Dispose();
        }
    }

    public async Task<CheckResult> ConnectOrCheckAsync(bool persistPauseOnFailure = true, CancellationToken externalCt = default)
    {
        var proxySnap = _proxy ?? throw new InvalidOperationException("No proxy configured.");
        bool existingSession = false;
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(externalCt);
        cts.CancelAfter(TimeSpan.FromSeconds(25));
        _activeCheckCts = cts;
        int port = 0;
        try
        {
            lock (_gate)
            {
                cts.Token.ThrowIfCancellationRequested();
                if (_shuttingDown || !ReferenceEquals(_proxy, proxySnap)) throw new OperationCanceledException();
                existingSession = !_paused && _core is { HasExited: false };
                _paused = false;
                if (_core is null || _core.HasExited)
                {
                    if (_port > 0)
                    {
                        try
                        {
                            _core = StartCoreProcess(proxySnap, _port, _cachedHttp is null ? null : StopCachedHttpUnsafe);
                        }
                        catch (InvalidOperationException) when (_cachedHttp is null)
                        {
                            _port = GetFreePort();
                            _core = StartCoreProcess(proxySnap, _port);
                        }
                    }
                    else
                    {
                        _port = GetFreePort();
                        _core = StartCoreProcess(proxySnap, _port);
                    }
                }
                port = _port;
            }
            var res = await ProbeLocalPortAsync(port, cts.Token).ConfigureAwait(false);
            lock (_gate)
            {
                cts.Token.ThrowIfCancellationRequested();
                if (_paused || _shuttingDown || !ReferenceEquals(_proxy, proxySnap) || _port != port ||
                    !ReferenceEquals(_activeCheckCts, cts) || _core is not { HasExited: false })
                    throw new OperationCanceledException();
                LastIp = res.Ip;
                LastMs = res.Ms;
                Persist();
                if (!existingSession) SetSystemProxy(_routes.SystemProxy ? port : null);
            }
            WriteDiagnosticLog("ConnectOrCheck", _proxy, port, null, res);
            if (_routes.DiscordVoice || _routes.MetaRouting) _ = Task.Run(() => EnsureWinwsStarted(proxySnap.ServerPort, proxySnap.Server, requireCore: true, waitReady: false));
            return res;
        }
        catch (Exception ex)
        {
            WriteDiagnosticLog("ConnectOrCheck", _proxy, port, ex);
            // An IP-check endpoint can be unavailable while application streams are healthy.
            lock (_gate)
            {
                if (existingSession || _shuttingDown || !ReferenceEquals(_proxy, proxySnap) ||
                    !ReferenceEquals(_activeCheckCts, cts)) throw;
                if (persistPauseOnFailure) Disconnect(manual: false);
                else
                {
                    SetSystemProxy(null);
                    StopCoreUnsafe();
                    StopWinwsUnsafe();
                    LastIp = "";
                    LastMs = 0;
                }
            }
            throw;
        }
        finally
        {
            Interlocked.CompareExchange(ref _activeCheckCts, null, cts);
        }
    }

    public async Task<CheckResult> ConnectOnBootAsync(CancellationToken ct)
    {
        int[] delaysSec = [0, 3, 6, 10, 15, 20];
        Exception? lastErr = null;
        foreach (int waitSec in delaysSec)
        {
            ct.ThrowIfCancellationRequested();
            if (waitSec > 0)
                await Task.Delay(TimeSpan.FromSeconds(waitSec), ct).ConfigureAwait(false);
            ct.ThrowIfCancellationRequested();
            try
            {
                return await ConnectOrCheckAsync(persistPauseOnFailure: false, externalCt: ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                lastErr = ex;
            }
        }
        lock (_gate)
        {
            SetSystemProxy(null);
            _paused = true;
            StopCoreUnsafe();
            StopWinwsUnsafe();
        }
        throw lastErr ?? new TimeoutException("Proxy server did not respond on boot.");
    }

    public void Disconnect() => Disconnect(manual: true);

    private void Disconnect(bool manual)
    {
        lock (_gate)
        {
            CancelCheck();
            int restoredPort = SetSystemProxy(null, requireRelease: true);
            bool keepHttp = manual && !_shuttingDown && !_paused && _routes.SystemProxy &&
                            restoredPort > 0 && restoredPort == _port && _core is { HasExited: false };
            _paused = true;
            StopWinwsUnsafe();
            // Firefox can retain the environment it inherited at startup. Drop
            // every old connection, including upstream sessions, before serving
            // a new request on the remembered address. Never do this on a drop.
            try
            {
                if (keepHttp && WindowsUsesDirectConnection(restoredPort))
                    _cachedHttp = StartLocalProcess(_relayNetPath, _port, null, StopCoreUnsafe, AppendCoreLog);
            }
            catch (Exception ex) { AppendCoreLog("Cannot serve cached HTTP clients: " + ex.GetType().Name); }
            finally { if (_core != null) StopCoreUnsafe(); }
            LastIp = "";
            LastMs = 0;
            Persist();
        }
    }

    public void Forget()
    {
        lock (_gate)
        {
            CancelCheck();
            SetSystemProxy(null, requireRelease: true);
            StopCoreUnsafe();
            StopCachedHttpUnsafe();
            StopWinwsUnsafe();
            _proxy = null;
            _port = 0;
            _paused = false;
            LastIp = "";
            LastMs = 0;
            Persist();
        }
    }

    public void ApplyRoutes(RoutingPrefs routes)
    {
        routes.RoutingVersion = 2;
        bool wantWinws = false;
        int proxyPort = 0;
        string? proxyHost = null;
        lock (_gate)
        {
            if (_shuttingDown) return;
            var payload = WindowsRouting.Build(routes, _port);
            if (Encoding.UTF8.GetByteCount(payload) > 4000000) throw new FormatException("Rules too large.");
            var temp = _routesPath + ".tmp";
            File.WriteAllText(temp, JsonSerializer.Serialize(routes));
            var previous = _routes;
            bool live = _core is { HasExited: false } && !_paused && _proxy is not null;
            bool policyChanged = previous.Bypass != routes.Bypass || previous.Selective != routes.Selective ||
                                 previous.Force != routes.Force || previous.Direct != routes.Direct;
            try
            {
                if (live && policyChanged) SendRoutes(_core!, payload);
                if (live && previous.SystemProxy != routes.SystemProxy)
                    SetSystemProxy(routes.SystemProxy ? _port : null, requireRelease: true);
                File.Move(temp, _routesPath, overwrite: true);
                _routes = routes;
            }
            catch
            {
                if (live && policyChanged)
                {
                    // A broken command pipe must not leave the UI and core on different rules.
                    StopCoreUnsafe();
                    try { _core = StartCoreProcess(_proxy!, _port); }
                    catch { _paused = true; LastIp = ""; StopWinwsUnsafe(); }
                }
                if (live) SetSystemProxy(!_paused && previous.SystemProxy ? _port : null);
                throw;
            }
            if (live && _proxy is not null)
            {
                wantWinws = _routes.DiscordVoice || _routes.MetaRouting;
                proxyPort = _proxy.ServerPort;
                proxyHost = _proxy.Server;
                if (!wantWinws) StopWinwsUnsafe();
            }
            else
            {
                StopWinwsUnsafe();
            }
        }
        if (wantWinws) _ = Task.Run(() => EnsureWinwsStarted(proxyPort, proxyHost, requireCore: true, waitReady: false));
    }

    private static void SendRoutes(Process core, string payload)
    {
        // The worker serializes stdin with network-change notifications. Keep the
        // listener and existing tunnels alive until new connections use the new rules.
        core.StandardInput.WriteLineAsync("routes " + payload).WaitAsync(TimeSpan.FromSeconds(3)).GetAwaiter().GetResult();
        var reply = core.StandardOutput.ReadLineAsync().WaitAsync(TimeSpan.FromSeconds(3)).GetAwaiter().GetResult();
        if (reply != "ROUTES OK") throw new IOException("Routing update failed.");
    }

    private async void OnNetworkChanged(object? sender, EventArgs args)
    {
        int revision = Interlocked.Increment(ref _networkGeneration);
        await Task.Delay(600).ConfigureAwait(false);
        lock (_gate)
        {
            if (_shuttingDown || _paused || revision != _networkGeneration || _core is null) return;
            try
            {
                _core.StandardInput.WriteLine("network");
                _core.StandardInput.Flush();
            }
            catch (Exception ex) when (ex is IOException or InvalidOperationException) { }
        }
    }

    private void OnCoreExited(Process exited)
    {
        int generation;
        lock (_gate)
        {
            if (_shuttingDown || !ReferenceEquals(_core, exited) || _paused) return;
            _core = null;
            exited.Dispose();
            generation = ++_coreGeneration;
        }
        _ = RecoverCoreAsync(generation);
    }

    private async Task RecoverCoreAsync(int generation)
    {
        // Preserve the port used by running apps. Never restart after a deliberate stop,
        // configuration replacement, or shutdown. Limit crashes across restarts.
        foreach (int delay in new[] { 200, 750, 2000 })
        {
            await Task.Delay(delay).ConfigureAwait(false);
            lock (_gate)
            {
                if (_shuttingDown || _paused || _proxy is null || generation != _coreGeneration || _core is not null) return;
                long now = Environment.TickCount64;
                while (_restartTimes.Count > 0 && now - _restartTimes.Peek() > 60000) _restartTimes.Dequeue();
                if (_restartTimes.Count >= 3) break;
                _restartTimes.Enqueue(now);
                try
                {
                    _core = StartCoreProcess(_proxy, _port);
                    AppendCoreLog("Network process restarted on the existing loopback port.");
                    return;
                }
                catch (Exception ex) { AppendCoreLog("Network restart failed: " + ex.GetType().Name); }
            }
        }
        lock (_gate)
        {
            if (_shuttingDown || _paused || generation != _coreGeneration || _core is not null) return;
            _paused = true;
            LastIp = "";
            LastMs = 0;
            StopWinwsUnsafe();
            SetSystemProxy(null);
        }
        try { ConnectionDropped?.Invoke(); } catch { }
    }

    private void StopCoreUnsafe()
    {
        ++_coreGeneration;
        var proc = _core;
        _core = null;
        StopLocalProcess(proc);
    }

    private void StopCachedHttpUnsafe()
    {
        var proc = _cachedHttp;
        _cachedHttp = null;
        StopLocalProcess(proc);
    }

    internal static void StopLocalProcess(Process? proc)
    {
        if (proc is null) return;
        try { if (!proc.HasExited) proc.Kill(); }
        catch { try { proc.StandardInput.Close(); } catch { } }
        try { proc.WaitForExit(1500); } catch { }
        proc.Dispose();
    }

    private static bool IsElevated()
    {
        try
        {
            using var id = WindowsIdentity.GetCurrent();
            return new WindowsPrincipal(id).IsInRole(WindowsBuiltInRole.Administrator);
        }
        catch { return false; }
    }

    private void EnsureWinwsStarted(int proxyPort, string? proxyHost = null, bool requireCore = true, bool waitReady = false)
    {
        var winwsExe = Path.Combine(_winwsDir, "winws2.exe");
        var divertDll = Path.Combine(_winwsDir, "WinDivert.dll");
        bool wantDiscord = _routes.DiscordVoice && File.Exists(winwsExe);
        bool wantMeta = _routes.MetaRouting && File.Exists(divertDll);
        if (!wantDiscord && !wantMeta) return;

        var safeHost = (!string.IsNullOrWhiteSpace(proxyHost) && IPAddress.TryParse(proxyHost.Trim(), out var parsedIp))
            ? parsedIp.ToString()
            : "";

        bool elevated = IsElevated();
        string? stopFile = null;
        bool restarted = false;
        int localPort;
        string mode;
        string targetKey;
        lock (_gate)
        {
            wantDiscord = _routes.DiscordVoice && File.Exists(winwsExe);
            wantMeta = _routes.MetaRouting && File.Exists(divertDll);
            if (_shuttingDown || (!wantDiscord && !wantMeta)) return;
            if (requireCore && (_paused || _core is null || _core.HasExited ||
                _proxy is null || _proxy.Server != proxyHost || _proxy.ServerPort != proxyPort)) return;
            localPort = _port;
            if (wantMeta && localPort is < 1 or > 65535) wantMeta = false;
            if (!wantDiscord && !wantMeta) return;
            mode = (wantDiscord, wantMeta) switch { (true, true) => "both", (true, false) => "discord", _ => "meta" };
            targetKey = $"{safeHost}:{proxyPort}:{localPort}:{mode}";

            if (_winws is null && _metaDivert is null && _winwsStopFile is not null && _winwsTarget == targetKey) return;
            bool hasLive = _winws is { HasExited: false } || _metaDivert is not null;
            if (hasLive)
            {
                if (string.Equals(_winwsTarget, targetKey, StringComparison.Ordinal)) return;
                StopWinwsUnsafe();
                restarted = true;
            }
            else if (wantDiscord && !wantMeta)
            {
                try { if (Process.GetProcessesByName("winws2").Length > 0) return; } catch { }
            }
        }
        if (restarted)
        {
            for (int i = 0; i < 15; i++)
            {
                try { if (Process.GetProcessesByName("winws2").Length == 0) break; } catch { break; }
                Thread.Sleep(100);
            }
        }

        string[] metaFamilies = wantMeta ? MetaRoutes.FindMetaMsixFamilies() : [];

        lock (_gate)
        {
            wantDiscord = _routes.DiscordVoice && File.Exists(winwsExe);
            wantMeta = _routes.MetaRouting && File.Exists(divertDll) && _port is >= 1 and <= 65535;
            if (_shuttingDown || (!wantDiscord && !wantMeta)) return;
            if (requireCore && (_paused || _core is null || _core.HasExited ||
                _proxy is null || _proxy.Server != proxyHost || _proxy.ServerPort != proxyPort)) return;
            if (_winws is { HasExited: false } || _metaDivert is not null) return;
            localPort = _port;
            mode = (wantDiscord, wantMeta) switch { (true, true) => "both", (true, false) => "discord", _ => "meta" };
            targetKey = $"{safeHost}:{proxyPort}:{localPort}:{mode}";

            if (elevated)
            {
                if (wantMeta)
                {
                    MetaRoutes.EnsureStoreLoopbackExempt(metaFamilies);
                    _metaDivert = MetaDivert.TryStart(_winwsDir, localPort, safeHost, out var metaErr);
                    if (metaErr is not null) AppendCoreLog("MetaDivert: " + metaErr);
                }
                if (wantDiscord)
                {
                    try
                    {
                        var psi = new ProcessStartInfo(winwsExe, BuildWinwsArgs())
                        {
                            WorkingDirectory = _winwsDir,
                            UseShellExecute = false,
                            CreateNoWindow = true,
                        };
                        _winws = Process.Start(psi);
                    }
                    catch { }
                }
                _winwsStopFile = null;
                _winwsTarget = targetKey;
                if (waitReady) Thread.Sleep(500);
                return;
            }

            stopFile = Path.Combine(_root, $"winws-stop-{Guid.NewGuid():N}.flag");
            try { if (File.Exists(stopFile)) File.Delete(stopFile); } catch { }
            _winwsStopFile = stopFile;
            _winwsTarget = targetKey;
        }

        // Launch a single invisible elevated Relay helper outside _gate so UAC never blocks the UI thread.
        try
        {
            var selfExe = Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "Relay.exe");
            var hostArg = string.IsNullOrEmpty(safeHost) ? "-" : safeHost;
            var famArg = metaFamilies.Length == 0 ? "-" : string.Join(',', metaFamilies);
            var psi = new ProcessStartInfo(selfExe)
            {
                Arguments = $"--winws-host {Environment.ProcessId} \"{stopFile}\" {proxyPort} \"{hostArg}\" {localPort} {mode} \"{famArg}\"",
                WorkingDirectory = AppContext.BaseDirectory,
                UseShellExecute = true,
                Verb = "runas",
                WindowStyle = ProcessWindowStyle.Hidden,
            };
            var host = Process.Start(psi);
            lock (_gate)
            {
                if (_shuttingDown || (!_routes.DiscordVoice && !_routes.MetaRouting) || _winwsStopFile != stopFile || (requireCore && (_paused || _core is null)))
                {
                    try { if (stopFile is not null) File.WriteAllText(stopFile, "stop"); } catch { }
                    host?.Dispose();
                    return;
                }
                _winws = host;
            }
            if (waitReady && wantDiscord)
            {
                for (int i = 0; i < 20; i++)
                {
                    try { if (Process.GetProcessesByName("winws2").Length > 0) break; } catch { }
                    Thread.Sleep(100);
                }
                Thread.Sleep(400);
            }
        }
        catch (Win32Exception)
        {
            // User declined UAC prompt — Relay HTTP/HTTPS/PAC proxy continues working normally.
            lock (_gate) { if (_winwsStopFile == stopFile) { _winwsStopFile = null; _winwsTarget = null; } }
        }
        catch
        {
            lock (_gate) { if (_winwsStopFile == stopFile) { _winwsStopFile = null; _winwsTarget = null; } }
        }
    }

    private void StopWinwsUnsafe()
    {
        if (!string.IsNullOrEmpty(_winwsStopFile))
        {
            try { File.WriteAllText(_winwsStopFile, "stop"); } catch { }
            _winwsStopFile = null;
        }
        _winwsTarget = null;
        if (_metaDivert is not null)
        {
            try { _metaDivert.Dispose(); } catch { }
            _metaDivert = null;
        }
        if (_winws is not null)
        {
            try
            {
                if (!_winws.HasExited && IsElevated())
                {
                    _winws.Kill(true);
                    _winws.WaitForExit(2000);
                }
            }
            catch { }
            try { _winws.Dispose(); } catch { }
            _winws = null;
        }
    }

    // Elevated background helper: hosts winws2.exe (Discord Voice) and/or MetaDivert (scoped
    // Meta-only TCP/QUIC bridge) invisibly and tears both down automatically when Relay exits.
    public static void RunWinwsHost(int parentPid, string stopFilePath, int proxyPort = 0, string? proxyHost = null,
        int localPort = 0, string mode = "discord", string? msixFamiliesCsv = null)
    {
        var winwsDir = Path.Combine(AppContext.BaseDirectory, "winws");
        var winwsExe = Path.Combine(winwsDir, "winws2.exe");

        string dataRoot = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "relay-ai");
        if (!string.Equals(Path.GetDirectoryName(Path.GetFullPath(stopFilePath)), dataRoot, StringComparison.OrdinalIgnoreCase) ||
            !Regex.IsMatch(Path.GetFileName(stopFilePath), @"^winws-stop-[0-9a-f]{32}\.flag$")) return;
        Process? parent = null;
        try
        {
            parent = Process.GetProcessById(parentPid);
            if (!string.Equals(parent.MainModule?.FileName, Environment.ProcessPath, StringComparison.OrdinalIgnoreCase))
            {
                parent.Dispose();
                return;
            }
        }
        catch { parent?.Dispose(); return; }

        if (proxyHost == "-") proxyHost = null;
        bool wantDiscord = mode is "discord" or "both" or "";
        bool wantMeta = mode is "meta" or "both";

        Process? proc = null;
        MetaDivert? metaDivert = null;
        try
        {
            var errLines = new List<string>();
            if (wantMeta && localPort is >= 1 and <= 65535)
            {
                var families = new HashSet<string>(MetaRoutes.FindMetaMsixFamilies(), StringComparer.OrdinalIgnoreCase);
                if (!string.IsNullOrWhiteSpace(msixFamiliesCsv) && msixFamiliesCsv != "-")
                {
                    foreach (var f in msixFamiliesCsv.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
                        families.Add(f);
                }
                MetaRoutes.EnsureStoreLoopbackExempt(families);
                metaDivert = MetaDivert.TryStart(winwsDir, localPort, proxyHost, out var metaErr);
                if (metaErr is not null)
                    lock (errLines) errLines.Add("MetaDivert: " + metaErr);
            }

            if (wantDiscord && File.Exists(winwsExe))
            {
                var args = BuildWinwsArgs();
                var psi = new ProcessStartInfo(winwsExe, args)
                {
                    WorkingDirectory = winwsDir,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardError = true,
                };
                proc = Process.Start(psi);
                if (proc is not null)
                {
                    proc.ErrorDataReceived += (_, e) =>
                    {
                        if (!string.IsNullOrWhiteSpace(e.Data) && errLines.Count < 20)
                            lock (errLines) errLines.Add(e.Data);
                    };
                    proc.BeginErrorReadLine();
                }
            }

            if (proc is null && metaDivert is null)
            {
                if (errLines.Count > 0)
                {
                    try
                    {
                        var logDir = Path.GetDirectoryName(stopFilePath);
                        if (!string.IsNullOrEmpty(logDir))
                            File.WriteAllLines(Path.Combine(logDir, "winws-last.log"), errLines);
                    }
                    catch { }
                }
                return;
            }

            while (true)
            {
                if (File.Exists(stopFilePath)) break;
                try { if (parent.HasExited) break; } catch { break; }
                bool discordDead = proc is null || proc.HasExited;
                if (discordDead && metaDivert is null) break;
                Thread.Sleep(200);
            }
            if (errLines.Count > 0)
            {
                try
                {
                    var logDir = Path.GetDirectoryName(stopFilePath);
                    if (!string.IsNullOrEmpty(logDir))
                        File.WriteAllLines(Path.Combine(logDir, "winws-last.log"), errLines);
                }
                catch { }
            }
        }
        catch { }
        finally
        {
            try { metaDivert?.Dispose(); } catch { }
            try
            {
                if (proc is { HasExited: false })
                {
                    proc.Kill(true);
                    proc.WaitForExit(2500);
                }
            }
            catch { }
            try { proc?.Dispose(); } catch { }
            try { parent?.Dispose(); } catch { }
            try { if (File.Exists(stopFilePath)) File.Delete(stopFilePath); } catch { }
        }
    }

    internal static string StripLegacyFirefoxOverride(string text) =>
        Regex.Replace(text, @"(?m)^// Managed by Relay\r?\nuser_pref\(""network\.proxy\.type"", 5\);(?:\r?\n|\z)", "");

    private void RemoveLegacyFirefoxOverride()
    {
        // Old releases appended a permanent user.js preference. Only remove that
        // exact block. Firefox follows system settings by default.
        var root = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "Mozilla", "Firefox", "Profiles");
        try
        {
            if (!Directory.Exists(root)) return;
            foreach (var dir in Directory.GetDirectories(root))
            {
                var path = Path.Combine(dir, "user.js");
                if (!File.Exists(path) || File.GetAttributes(path).HasFlag(FileAttributes.ReparsePoint) ||
                    File.GetAttributes(dir).HasFlag(FileAttributes.ReparsePoint)) continue;
                var text = File.ReadAllText(path, new UTF8Encoding(false, true));
                var clean = StripLegacyFirefoxOverride(text);
                if (clean == text) continue;
                var tmp = path + "." + Guid.NewGuid().ToString("N") + ".tmp";
                try
                {
                    File.WriteAllText(tmp, clean);
                    if (File.ReadAllText(path) == text) File.Move(tmp, path, true);
                }
                finally { File.Delete(tmp); }
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or DecoderFallbackException)
        {
            AppendCoreLog("Cannot clean up old Firefox settings: " + ex.GetType().Name);
        }
    }

    private static int _notificationRevision;
    private static void RefreshWinInet()
    {
        InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_PROXY_SETTINGS_CHANGED, IntPtr.Zero, 0);
        InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_SETTINGS_CHANGED, IntPtr.Zero, 0);
        InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_REFRESH, IntPtr.Zero, 0);
    }

    private static void NotifySystemProxy()
    {
        int revision = Interlocked.Increment(ref _notificationRevision);
        RefreshWinInet();
        // Settings and environment consumers watch different topics. Broadcast
        // off the UI/engine locks, after the complete lease has been written.
        _ = Task.Run(() =>
        {
            foreach (string topic in new[] { InternetSettingsKey, "Environment" })
            {
                if (revision != Volatile.Read(ref _notificationRevision)) return;
                SendMessageTimeoutW(new IntPtr(0xFFFF), 0x001A, UIntPtr.Zero, topic, 0x0002, 200, out _);
            }
        });
    }

    private static bool ApplyWinInetPerConnectionProxy(string? server)
    {
        IntPtr serverPtr = IntPtr.Zero;
        IntPtr bypassPtr = IntPtr.Zero;
        IntPtr pacPtr = IntPtr.Zero;
        IntPtr optsPtr = IntPtr.Zero;
        IntPtr listPtr = IntPtr.Zero;
        try
        {
            serverPtr = Marshal.StringToHGlobalUni(server ?? "");
            bypassPtr = Marshal.StringToHGlobalUni(server is null ? "" : LocalBypass);
            pacPtr = Marshal.StringToHGlobalUni("");
            var options = new InternetPerConnOption[4];
            options[0].dwOption = INTERNET_PER_CONN_FLAGS;
            options[0].Value.dwValue = server is null ? PROXY_TYPE_DIRECT : PROXY_TYPE_DIRECT | PROXY_TYPE_PROXY;
            options[3].dwOption = INTERNET_PER_CONN_AUTOCONFIG_URL;
            options[3].Value.pszValue = pacPtr;
            options[1].dwOption = INTERNET_PER_CONN_PROXY_SERVER;
            options[1].Value.pszValue = serverPtr;
            options[2].dwOption = INTERNET_PER_CONN_PROXY_BYPASS;
            options[2].Value.pszValue = bypassPtr;

            int optSize = Marshal.SizeOf<InternetPerConnOption>();
            optsPtr = Marshal.AllocHGlobal(optSize * options.Length);
            for (int i = 0; i < options.Length; i++)
                Marshal.StructureToPtr(options[i], IntPtr.Add(optsPtr, i * optSize), false);

            var list = new InternetPerConnOptionList
            {
                dwSize = Marshal.SizeOf<InternetPerConnOptionList>(),
                pszConnection = IntPtr.Zero,
                dwOptionCount = options.Length,
                dwOptionError = 0,
                pOptions = optsPtr,
            };
            listPtr = Marshal.AllocHGlobal(list.dwSize);
            Marshal.StructureToPtr(list, listPtr, false);

            return InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_PER_CONNECTION_OPTION, listPtr, list.dwSize);
        }
        catch { return false; }
        finally
        {
            if (listPtr != IntPtr.Zero) Marshal.FreeHGlobal(listPtr);
            if (optsPtr != IntPtr.Zero) Marshal.FreeHGlobal(optsPtr);
            if (pacPtr != IntPtr.Zero) Marshal.FreeHGlobal(pacPtr);
            if (bypassPtr != IntPtr.Zero) Marshal.FreeHGlobal(bypassPtr);
            if (serverPtr != IntPtr.Zero) Marshal.FreeHGlobal(serverPtr);
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct InternetProxyConfig
    {
        public int AutoDetect;
        public IntPtr AutoConfigUrl, Proxy, Bypass;
    }

    [DllImport("winhttp.dll")]
    private static extern bool WinHttpGetIEProxyConfigForCurrentUser(out InternetProxyConfig info);

    [DllImport("kernel32.dll")]
    private static extern IntPtr GlobalFree(IntPtr pointer);

    private static bool WindowsUsesDirectConnection(int releasedPort)
    {
        if (!WinHttpGetIEProxyConfigForCurrentUser(out var info)) return false;
        try
        {
            // Release has already verified the registry and environment. WinHTTP
            // can still report the endpoint we just removed until its cache refreshes.
            string? server = Marshal.PtrToStringUni(info.Proxy);
            return info.AutoDetect == 0 && (string.IsNullOrEmpty(server) || server == $"127.0.0.1:{releasedPort}") &&
                string.IsNullOrEmpty(Marshal.PtrToStringUni(info.AutoConfigUrl));
        }
        finally
        {
            GlobalFree(info.AutoConfigUrl);
            GlobalFree(info.Proxy);
            GlobalFree(info.Bypass);
        }
    }

    private int SetSystemProxy(int? port, bool requireRelease = false)
    {
        int directPort = 0;
        string lease = Path.Combine(_root, "native-system-lease.dat");
        try
        {
            if (port is > 0)
            {
                // Use a single live system endpoint. The core applies the same
                // route policy without a second, browser-cached PAC decision.
                ProxyLease.Apply(lease, port.Value, "", () =>
                {
                    string endpoint = $"127.0.0.1:{port}";
                    if (!ApplyWinInetPerConnectionProxy(endpoint)) throw new IOException("Cannot configure Windows proxy.");
                    using var key = Registry.CurrentUser.CreateSubKey(InternetSettingsKey);
                    key.DeleteValue("AutoConfigURL", false);
                    key.SetValue("ProxyServer", endpoint, RegistryValueKind.String);
                    key.SetValue("ProxyOverride", LocalBypass, RegistryValueKind.String);
                    key.SetValue("ProxyEnable", 1, RegistryValueKind.DWord);
                    // CLI backends do not evaluate PAC. Explorer refreshes its environment
                    // on WM_SETTINGCHANGE, so clients can also start outside Relay.
                    using var env = Registry.CurrentUser.CreateSubKey("Environment");
                    foreach (string name in ProxyLease.EnvironmentNames)
                        env.SetValue(name, name == "NO_PROXY" ? "localhost,127.0.0.1,::1,.local" : $"http://{endpoint}");
                });
                RemoveLegacyFirefoxOverride();
                NotifySystemProxy();
            }
            else if (File.Exists(lease))
            {
                try
                {
                    for (int attempt = 0; ; attempt++)
                    {
                        try { ProxyLease.Release(lease, out directPort); break; }
                        catch (Exception e) when (attempt < 2 && e is IOException or UnauthorizedAccessException)
                        {
                            Thread.Sleep(60 * (attempt + 1));
                        }
                    }
                }
                finally { NotifySystemProxy(); }
            }
            else if (_port > 0)
            {
                // Older builds did not write a lease. A reused port by itself
                // must never clear a proxy restored by the previous disconnect.
                using var key = Registry.CurrentUser.OpenSubKey(InternetSettingsKey, writable: true);
                if (key?.GetValue("ProxyServer") as string != $"127.0.0.1:{_port}" ||
                    key.GetValue("ProxyEnable") is not 1 ||
                    key.GetValue("ProxyOverride") as string != LocalBypass ||
                    !string.IsNullOrEmpty(key.GetValue("AutoConfigURL") as string)) return 0;
                if (!ApplyWinInetPerConnectionProxy(null)) throw new IOException("Cannot clear the legacy Windows proxy.");
                using var env = Registry.CurrentUser.OpenSubKey("Environment", writable: true);
                foreach (var name in ProxyLease.EnvironmentNames)
                    if (env?.GetValue(name) as string == $"http://127.0.0.1:{_port}")
                        env.DeleteValue(name, false);
                NotifySystemProxy();
            }
        }
        catch (Exception ex)
        {
            AppendCoreLog("System proxy update failed: " + ex.GetType().Name);
            if (port is > 0) throw new IOException("Windows proxy configuration failed.", ex);
            if (requireRelease) throw new ProxyReleaseException(ex);
        }
        return directPort;
    }

    internal sealed class ProxyReleaseException(Exception inner) : IOException("Could not restore the Windows proxy.", inner);

    public void ReleaseOnExit()
    {
        if (_shuttingDown) return;
        _shuttingDown = true;
        System.Net.NetworkInformation.NetworkChange.NetworkAddressChanged -= OnNetworkChanged;
        CancelCheck();
        lock (_gate)
        {
            SetSystemProxy(null);
            StopCoreUnsafe();
            StopCachedHttpUnsafe();
            StopWinwsUnsafe();
        }
    }

    private const string PackagesKey = @"Software\Classes\Local Settings\Software\Microsoft\Windows\CurrentVersion\AppModel\Repository\Packages";

    internal static DetectedApp[] DetectDesktopApps()
    {
        // Snapshot the registry once per refresh, even for absent applications.
        string[] packages;
        try
        {
            using var root = Registry.CurrentUser.OpenSubKey(PackagesKey);
            packages = root?.GetSubKeyNames() ?? [];
        }
        catch { packages = []; }
        return DesktopApps.Select(item => DetectDesktopApp(item, packages)).ToArray();
    }

    private static string? FindMsixAumid(string[] prefixes, string[]? packages)
    {
        if (prefixes.Length == 0) return null;
        try
        {
            using var root = Registry.CurrentUser.OpenSubKey(PackagesKey);
            if (root is null) return null;
            foreach (var subName in packages ?? root.GetSubKeyNames())
            {
                if (!prefixes.Any(p => subName.StartsWith(p, StringComparison.OrdinalIgnoreCase)))
                    continue;
                using var pkgKey = root.OpenSubKey(subName);
                var installDir = pkgKey?.GetValue("PackageRootFolder") as string;
                var parts = subName.Split('_');
                if (parts.Length < 5) continue;
                var family = $"{parts[0]}_{parts[^1]}";
                string appId = "App";
                if (!string.IsNullOrEmpty(installDir))
                {
                    var manifestPath = Path.Combine(installDir, "AppxManifest.xml");
                    if (File.Exists(manifestPath))
                    {
                        var text = File.ReadAllText(manifestPath);
                        var m = Regex.Match(text, @"<Application\s+[^>]*Id=""([^""]+)""");
                        if (m.Success) appId = m.Groups[1].Value;
                    }
                }
                return $"{family}!{appId}";
            }
        }
        catch { }
        return null;
    }

    private static string? FindLatestDiscordExe()
    {
        var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Discord");
        if (!Directory.Exists(dir)) return null;
        return Directory.GetDirectories(dir, "app-*")
            .OrderByDescending(d => d, StringComparer.OrdinalIgnoreCase)
            .Select(d => Path.Combine(d, "Discord.exe"))
            .FirstOrDefault(File.Exists);
    }

    public static DetectedApp DetectDesktopApp(DesktopAppItem item, string[]? packages = null)
    {
        if (item.Title == "Discord")
        {
            var latest = FindLatestDiscordExe();
            if (latest is not null) return new DetectedApp(latest, null);
        }
        var exe = item.WinPaths.FirstOrDefault(File.Exists);
        if (exe is not null) return new DetectedApp(exe, null);
        var aumid = FindMsixAumid(item.MsixPrefixes, packages);
        return new DetectedApp(null, aumid);
    }

    public string ExportLink(bool compact)
    {
        if (_proxy is null) throw new InvalidOperationException("No proxy configured.");
        var p = _proxy;
        var pin = p.Pin ?? "";
        if (string.IsNullOrEmpty(pin) && !string.IsNullOrEmpty(p.Cert))
        {
            var der = X509Certificate2.CreateFromPem(p.Cert).RawData;
            pin = Base64UrlEncode(SHA256.HashData(der));
        }
        if (compact && p.Scheme == "https" && p.Username == "relay" && Regex.IsMatch(p.Password, "^[A-Za-z0-9_-]{43}$") && Regex.IsMatch(pin, "^[A-Za-z0-9_-]{43}$"))
        {
            if (IPAddress.TryParse(p.Server, out var ip) && ip.AddressFamily == AddressFamily.InterNetwork)
            {
                var packed = new byte[70];
                ip.GetAddressBytes().CopyTo(packed, 0);
                BinaryPrimitives.WriteUInt16BigEndian(packed.AsSpan(4, 2), (ushort)p.ServerPort);
                Base64UrlDecode(p.Password).CopyTo(packed, 6);
                Base64UrlDecode(pin).CopyTo(packed, 38);
                return RelayLinkPrefix + Base64UrlEncode(packed);
            }
        }
        var auth = string.IsNullOrEmpty(p.Username) ? "" : $"{Uri.EscapeDataString(p.Username)}:{Uri.EscapeDataString(p.Password)}@";
        var host = p.Server.Contains(':') ? $"[{p.Server}]" : p.Server;
        return $"{p.Scheme}://{auth}{host}:{p.ServerPort}{(string.IsNullOrEmpty(pin) ? "" : $"#pin={pin}")}";
    }

    internal static Uri WebUrl(string raw)
    {
        var url = (raw ?? "").Trim();
        if (url.Length is 0 or > 2048 || url.Any(char.IsControl) || url.Contains('\\'))
            throw new FormatException("Invalid web address.");
        if (!url.Contains("://")) url = "https://" + url;
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || uri.Scheme is not ("http" or "https")
            || uri.UserInfo.Length != 0 || uri.Host.Length == 0 || uri.Port == 0)
            throw new FormatException("Invalid web address.");
        return uri;
    }

    public void OpenUrl(string raw) =>
        Process.Start(new ProcessStartInfo(WebUrl(raw).AbsoluteUri) { UseShellExecute = true });

    public void OpenDesktopApp(DesktopAppItem item, DetectedApp detected)
    {
        if (!detected.IsInstalled)
        {
            Process.Start(new ProcessStartInfo(item.DownloadUrl) { UseShellExecute = true });
            return;
        }
        if (detected.MsixAumid is not null)
        {
            Process.Start(new ProcessStartInfo("explorer.exe", $"shell:AppsFolder\\{detected.MsixAumid}") { UseShellExecute = true });
            return;
        }
        var exe = detected.ExePath!;
        var psi = new ProcessStartInfo(exe) { UseShellExecute = false };
        bool proxyLive = _port > 0 && IsRunning && !_paused;
        bool usePerAppFlags = proxyLive && !_routes.SystemProxy;
        if (usePerAppFlags)
        {
            var url = $"http://127.0.0.1:{_port}";
            psi.Environment["HTTP_PROXY"] = url;
            psi.Environment["HTTPS_PROXY"] = url;
            psi.Environment["WSS_PROXY"] = url;
            psi.Environment["WS_PROXY"] = url;
            psi.Environment["ALL_PROXY"] = url;
            psi.Environment["NO_PROXY"] = "localhost,127.0.0.1,::1,.local";
        }
        else if (_port > 0)
        {
            // An instance launched while a previous lease was active may still
            // have that endpoint in its own process environment.
            foreach (var name in ProxyLease.EnvironmentNames)
                if (psi.Environment.TryGetValue(name, out var value) && value == $"http://127.0.0.1:{_port}")
                    psi.Environment.Remove(name);
        }
        if (item.Title == "Telegram" && _routes.TelegramProxy && proxyLive)
        {
            psi.ArgumentList.Add($"tg://socks?server=127.0.0.1&port={_port}");
        }
        else if (item.Title == "Discord")
        {
            if (exe.EndsWith("Update.exe", StringComparison.OrdinalIgnoreCase))
            {
                psi.ArgumentList.Add("--processStart");
                psi.ArgumentList.Add("Discord.exe");
            }
            else if (usePerAppFlags)
            {
                // When Windows System Proxy is enabled, Discord follows WinINET dynamically
                // so disconnecting Relay restores direct mode immediately without restarting Discord.
                psi.ArgumentList.Add($"--proxy-server=http://127.0.0.1:{_port}");
            }
        }
        else if (usePerAppFlags && item.Title is "Antigravity" or "Antigravity IDE" or "Cursor" or "Claude" or "ChatGPT" or "Codex" or "Facebook" or "Messenger")
        {
            psi.ArgumentList.Add($"--proxy-server=http://127.0.0.1:{_port}");
            psi.ArgumentList.Add("--disable-quic");
        }
        Process.Start(psi);
    }
}
