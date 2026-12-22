using System.Buffers.Binary;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Security;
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
    [JsonPropertyName("system")] public bool SystemProxy { get; set; } = true;
    [JsonPropertyName("telegram")] public bool TelegramProxy { get; set; } = true;
    [JsonPropertyName("discordVoice")] public bool DiscordVoice { get; set; } = true;
    [JsonPropertyName("bypass")] public bool Bypass { get; set; } = true;
    [JsonPropertyName("selective")] public bool Selective { get; set; } = false;
    [JsonPropertyName("force")] public string Force { get; set; } = "";
    [JsonPropertyName("direct")] public string Direct { get; set; } = "";
}

public sealed class UiPrefs
{
    public bool Ru { get; set; } = true;
    public bool Light { get; set; } = false;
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
    public static readonly ProxyEngine Instance = new();

    private const string RelayLinkPrefix = "relay://v1/";
    private static readonly string[] LabelDigests =
    [
        "JBEhA-ZvP8PFxwTymu8XfiGwd3TwTfprb0v2Ehk-VUQ",
        "5LYLZDgxxuTMRZlWlu7fcb8LEFjc7Q18qT2SNyWSPQw",
    ];
    private const string InternetSettingsKey = @"Software\Microsoft\Windows\CurrentVersion\Internet Settings";
    private const string BypassList = "localhost;127.*;10.*;172.16.*;192.168.*;<local>";

    private static readonly string[] DirectDomains =
    [
        "ru", "su", "xn--p1ai", "xn--p1acf", "xn--80adxhks", "moscow", "spb.ru",
        "yandex.com", "yandex.net", "yastatic.net", "yandexcloud.net", "vk.com",
        "vk.me", "vk-cdn.net", "userapi.com", "mycdn.me", "okcdn.ru", "2gis.com",
        "avito.st", "wildberries.com", "wbbasket.net", "ozonusercontent.com",
        "tbank.com", "sberbank.com", "mailru.com", "rutube.video", "ya.cc", "dzeninfra.ru"
    ];

    private static readonly string[] ServiceDomains =
    [
        // AI & Dev
        "chatgpt.com", "openai.com", "oaistatic.com", "oaiusercontent.com", "openaiapi-site.azureedge.net",
        "anthropic.com", "claude.ai", "claude.com", "claudeusercontent.com",
        "openrouter.ai", "ollama.com", "huggingface.co", "hf.co", "antigravity.google",
        "perplexity.ai", "pplx.ai", "deepseek.com", "gemini.com", "grok.com", "x.ai",
        "github.com", "githubusercontent.com", "githubassets.com", "gitlab.com", "gitlab-static.net",
        "bitbucket.org", "codeberg.org", "npmjs.org", "npmjs.com", "pypi.org", "pythonhosted.org",
        "crates.io", "docker.io", "docker.com", "ghcr.io", "nuget.org",
        // Google & YouTube
        "googleapis.com", "google.com", "gstatic.com", "googleusercontent.com", "googlevideo.com",
        "gvt1.com", "gvt2.com", "ggpht.com", "youtube.com", "youtu.be", "yt.be", "ytimg.com",
        "youtube-nocookie.com", "youtubei.googleapis.com", "accounts.google.com",
        // Messengers & Social
        "telegram.org", "t.me", "telegram.me", "telegra.ph", "telegram-cdn.org",
        "discord.com", "discordapp.com", "discord.gg", "discord.media", "discordapp.net",
        "discordcdn.com", "discordstatus.com", "discord.co", "discord.gift", "discord.new", "discordassets.com",
        "instagram.com", "cdninstagram.com", "fbcdn.net", "facebook.com", "threads.net", "meta.com",
        "x.com", "twitter.com", "twimg.com", "t.co",
        "reddit.com", "redd.it", "redditmedia.com", "redditstatic.com", "reddituploads.com",
        // Auth & Captcha
        "auth0.com", "auth0usercontent.com", "challenges.cloudflare.com", "hcaptcha.com", "recaptcha.net",
        "msftconnecttest.com", "detectportal.firefox.com",
        // File Hosters, Cloud Storage & Downloaders
        "mega.nz", "mega.co.nz", "mega.io", "mega.com",
        "itch.io", "itch.zone",
        "mediafire.com", "pixeldrain.com", "pixeldrain.net", "gofile.io",
        "1fichier.com", "krakenfiles.com", "buzzheavier.com", "workupload.com",
        "filebin.net", "catbox.moe", "dropbox.com", "dropboxusercontent.com", "dropboxstatic.com",
        "box.com", "boxcdn.net", "onedrive.com", "1drv.ms", "sharepoint.com",
        "sendspace.com", "uploadhaven.com", "qiwi.gg", "datanodes.to", "fuckingfast.co", "vikingfile.com",
        "rapidgator.net", "nitroflare.com", "turbobit.net", "katfile.com", "ddownload.com", "hexupload.net",
        "userscloud.com", "file.io", "wetransfer.com", "swisstransfer.com", "terabox.com", "teraboxapp.com",
        "pcloud.com", "icedrive.net", "filen.io", "bunkr.cr", "bunkr.si", "bunkr.sk", "cyberfile.me",
        "filecrypt.cc", "filecrypt.co", "pastebin.com", "paste.ee", "rentry.co", "rentry.org",
        "proton.me", "protonmail.com", "archive.org", "sourceforge.net", "fsdn.com",
        // Games, Mods & Creator Downloads
        "nexusmods.com", "nexus-cdn.com", "modrinth.com", "curseforge.com", "forgecdn.net",
        "gamebanana.com", "moddb.com", "indiedb.com", "loverslab.com", "f95zone.to",
        "patreon.com", "patreonusercontent.com", "subscribestar.com", "subscribestar.adult",
        "ko-fi.com", "gumroad.com", "boosty.to", "fanbox.cc", "pixiv.net", "pximg.net",
        "deviantart.com", "wixmp.com", "artstation.com",
        "steampowered.com", "steamcommunity.com", "steamstatic.com", "steamcontent.com",
        "epicgames.com", "unrealengine.com", "gog.com", "gog-statics.com", "humblebundle.com",
        "roblox.com", "rbxcdn.com", "minecraft.net", "mojang.com",
        // Download Storage & CDN Backends
        "r2.cloudflarestorage.com", "r2.dev", "cloudflare.com", "cloudflare-ipfs.com",
        "amazonaws.com", "cloudfront.net", "wasabisys.com", "backblazeb2.com", "b2cdn.com",
        "digitaloceanspaces.com", "blob.core.windows.net", "azureedge.net",
        "fastly.net", "fastlylb.net", "b-cdn.net", "bunnycdn.com", "bunny.net",
        "akamaized.net", "akamaihd.net", "hwcdn.net", "stackpathcdn.com", "jsdelivr.net", "unpkg.com"
    ];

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
                ["OpenAI.ChatGPT", "OpenAI.Codex_"],
                "assets/logo_openai", Mono: true),
            new("Claude", "https://claude.com/download",
                [Path.Combine(local, "AnthropicClaude", "claude.exe"), Path.Combine(local, "Programs", "claude-desktop", "Claude.exe")],
                ["Claude_"],
                "assets/logo_anthropic.png"),
            new("Antigravity", "https://antigravity.google/download",
                [Path.Combine(local, "Programs", "Antigravity", "Antigravity.exe")],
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

    private Process? _core;
    private Process? _winws;
    private string? _winwsStopFile;
    private string? _winwsTarget;
    private int _port;
    private bool _paused;
    private volatile bool _shuttingDown;
    private bool _systemProxyOwned;
    private string? _envProxyOwnedValue;
    private ProxyConfig? _proxy;
    private RoutingPrefs _routes = new();
    private CancellationTokenSource? _activeCheckCts;

    public ProxyConfig? Proxy => _proxy;
    public RoutingPrefs Routes => _routes;
    public UiPrefs Ui { get; private set; } = new();
    public int Port => _port;
    public bool Paused => _paused;
    public bool IsRunning { get { lock (_gate) return _core is { HasExited: false }; } }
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

    private static string? WriteUpstreamIpset(string dir, string? proxyHost)
    {
        if (string.IsNullOrWhiteSpace(proxyHost)) return null;
        if (!IPAddress.TryParse(proxyHost.Trim(), out var ip)) return null;
        try
        {
            Directory.CreateDirectory(dir);
            var path = Path.Combine(dir, "winws-upstream.ipset");
            var cidr = ip.AddressFamily == AddressFamily.InterNetworkV6 ? $"{ip}/128\n" : $"{ip}/32\n";
            File.WriteAllText(path, cidr, new UTF8Encoding(false));
            return path;
        }
        catch { return null; }
    }

    private static string BuildWinwsArgs(int proxyPort, string? upstreamIpsetPath = null)
    {
        // On standard port 443, NEVER intercept global HTTPS traffic: only enable the
        // Relay Upstream desync rule when strictly scoped to the VPS IP via --ipset.
        bool addRelayUpstream = proxyPort is > 0 and <= 65535
            && (proxyPort != 443 || !string.IsNullOrEmpty(upstreamIpsetPath));
        var tcpPorts = new List<int> { 2053, 2083, 2087, 2096, 8443 };
        if (addRelayUpstream && !tcpPorts.Contains(proxyPort))
            tcpPorts.Insert(0, proxyPort);
        var sb = new StringBuilder();
        sb.Append($"--wf-tcp-out={string.Join(',', tcpPorts)} ");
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
        if (addRelayUpstream)
        {
            sb.Append(" --new ");
            sb.Append("--name=\"Relay Upstream\" ");
            sb.Append($"--filter-tcp={proxyPort} ");
            if (!string.IsNullOrEmpty(upstreamIpsetPath))
                sb.Append($"--ipset=\"{upstreamIpsetPath}\" ");
            sb.Append("--out-range=-n4 ");
            sb.Append("--payload=tls_client_hello ");
            sb.Append("--lua-desync=multisplit:pos=1:seqovl=568:seqovl_pattern=tls_4pda");
        }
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
    private const uint INTERNET_PER_CONN_FLAGS = 1;
    private const uint INTERNET_PER_CONN_PROXY_SERVER = 2;
    private const uint INTERNET_PER_CONN_PROXY_BYPASS = 3;
    private const uint PROXY_TYPE_DIRECT = 0x00000001;
    private const uint PROXY_TYPE_PROXY = 0x00000002;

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
        if (_paused && _port > 0)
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
        var bytes = JsonSerializer.SerializeToUtf8Bytes(new StoredState { Proxy = _proxy, Port = _port, Paused = _paused });
        var enc = ProtectedData.Protect(bytes, null, DataProtectionScope.CurrentUser);
        File.WriteAllBytes(_configPath, enc);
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

    public void SaveUi(bool ru, bool light)
    {
        Ui = new UiPrefs { Ru = ru, Light = light };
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
        if (string.IsNullOrEmpty(raw) || raw.Length > 2048)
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
            if (scheme != "https" || !Regex.IsMatch(pin, "^[A-Za-z0-9_-]{43}$"))
                throw new ArgumentException("Invalid TLS pin.");
            raw = raw[..pinIdx];
        }
        int certIdx = raw.LastIndexOf("#relay-cert=", StringComparison.Ordinal);
        if (certIdx >= 0)
        {
            var encoded = raw[(certIdx + 12)..];
            if (scheme != "https" || !Regex.IsMatch(encoded, "^[A-Za-z0-9_-]+$"))
                throw new ArgumentException("Invalid TLS certificate.");
            var der = Base64UrlDecode(encoded);
            cert = PemEncoding.WriteString("CERTIFICATE", der);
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

        var uri = new Uri($"http://{raw}");
        var host = uri.Host;
        if (host.StartsWith('[') && host.EndsWith(']')) host = host[1..^1];
        if (string.IsNullOrEmpty(host) || uri.Port is < 1 or > 65535)
            throw new ArgumentException("Invalid host or port.");

        // When a 32-byte leaf pin is present (e.g. relay://v1/...), pass it straight to relay-net
        // without blocking import on a pre-flight TLS ClientHello (which carrier DPI may drop).
        return new ProxyConfig(scheme, host, uri.Port, user, pass, cert, pin);
    }

    private enum TlsSplitMode { None, Rec5, RecMulti, Tcp2 }

    private sealed class SplitFirstWriteStream(Stream inner, TlsSplitMode mode, int delayMs, string? coverSni = null) : Stream
    {
        private bool _done;
        public override bool CanRead => inner.CanRead;
        public override bool CanSeek => false;
        public override bool CanWrite => inner.CanWrite;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
        public override void Flush() => inner.Flush();
        public override int Read(byte[] buffer, int offset, int count) => inner.Read(buffer, offset, count);
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count)
        {
            if (!_done && mode != TlsSplitMode.None && count > 10 && buffer[offset] == 0x16)
            {
                _done = true;
                if (mode is TlsSplitMode.Rec5 or TlsSplitMode.RecMulti)
                {
                    int recLen = (buffer[offset + 3] << 8) | buffer[offset + 4];
                    if (recLen > 9 && 5 + recLen <= count)
                    {
                        int[] cuts = [5];
                        if (mode == TlsSplitMode.RecMulti)
                        {
                            int sniMid = -1;
                            if (!string.IsNullOrEmpty(coverSni))
                            {
                                var needle = Encoding.ASCII.GetBytes(coverSni);
                                var payloadSpan = buffer.AsSpan(offset + 5, recLen);
                                int idx = payloadSpan.IndexOf(needle);
                                if (idx > 10 && idx + needle.Length < recLen)
                                    sniMid = idx + needle.Length / 2;
                            }
                            if (sniMid > 5) cuts = [5, sniMid];
                            else if (recLen > 50) cuts = [5, 45];
                        }
                        int pos = 0;
                        foreach (int cut in cuts)
                        {
                            int segLen = cut - pos;
                            var rec = new byte[5 + segLen];
                            rec[0] = buffer[offset]; rec[1] = buffer[offset + 1]; rec[2] = buffer[offset + 2];
                            rec[3] = (byte)(segLen >> 8); rec[4] = (byte)(segLen & 0xFF);
                            Buffer.BlockCopy(buffer, offset + 5 + pos, rec, 5, segLen);
                            inner.Write(rec, 0, rec.Length);
                            inner.Flush();
                            if (delayMs > 0) Thread.Sleep(delayMs);
                            pos = cut;
                        }
                        int rem = recLen - pos;
                        int tail = count - (5 + recLen);
                        var last = new byte[5 + rem + tail];
                        last[0] = buffer[offset]; last[1] = buffer[offset + 1]; last[2] = buffer[offset + 2];
                        last[3] = (byte)(rem >> 8); last[4] = (byte)(rem & 0xFF);
                        Buffer.BlockCopy(buffer, offset + 5 + pos, last, 5, rem);
                        if (tail > 0) Buffer.BlockCopy(buffer, offset + 5 + recLen, last, 5 + rem, tail);
                        inner.Write(last, 0, last.Length);
                        return;
                    }
                }
                int[] tcpCuts = [2];
                if (mode == TlsSplitMode.Tcp2 && !string.IsNullOrEmpty(coverSni))
                {
                    var needle = Encoding.ASCII.GetBytes(coverSni);
                    var span = buffer.AsSpan(offset, count);
                    int idx = span.IndexOf(needle);
                    if (idx > 10 && idx + needle.Length < count)
                        tcpCuts = [1, idx + needle.Length / 2];
                }
                int tcpPos = 0;
                foreach (int cut in tcpCuts)
                {
                    if (cut <= tcpPos || cut >= count) continue;
                    inner.Write(buffer, offset + tcpPos, cut - tcpPos);
                    inner.Flush();
                    if (delayMs > 0) Thread.Sleep(delayMs);
                    tcpPos = cut;
                }
                inner.Write(buffer, offset + tcpPos, count - tcpPos);
                return;
            }
            _done = true;
            inner.Write(buffer, offset, count);
        }
    }

    private static string FetchAndVerifyCert(string host, int port, string expectedPin)
    {
        var expected = Base64UrlDecode(expectedPin);
        bool isIp = IPAddress.TryParse(host, out _);
        const System.Security.Authentication.SslProtocols tls13 =
            System.Security.Authentication.SslProtocols.Tls12 | System.Security.Authentication.SslProtocols.Tls13;
        const System.Security.Authentication.SslProtocols tls12 =
            System.Security.Authentication.SslProtocols.Tls12;

        (System.Security.Authentication.SslProtocols Proto, TlsSplitMode Split, int DelayMs, string TargetHost, bool Cover, bool Alpn)[] modes = isIp
            ? [
                (tls13, TlsSplitMode.Rec5, 90, "sprinthost.ru", true, true),
                (tls13, TlsSplitMode.Rec5, 180, "sprinthost.ru", true, true),
                (tls13, TlsSplitMode.None, 0, "sprinthost.ru", true, false),
                (tls12, TlsSplitMode.Rec5, 120, "beget.com", true, true),
                (tls13, TlsSplitMode.RecMulti, 100, "sprinthost.ru", true, true),
                (tls12, TlsSplitMode.RecMulti, 120, "timeweb.ru", true, true),
                (tls12, TlsSplitMode.Tcp2, 100, "fota-cloud-dn.ospserver.net", true, true),
                (tls13, TlsSplitMode.Rec5, 120, host, false, false),
              ]
            : [
                (tls13, TlsSplitMode.Rec5, 90, host, false, false),
                (tls13, TlsSplitMode.None, 0, host, false, false),
                (tls12, TlsSplitMode.Tcp2, 100, host, false, false),
              ];

        using var raceCts = new CancellationTokenSource(TimeSpan.FromSeconds(14));
        string? winnerPem = null;
        Exception? fatalErr = null;
        Exception? lastErr = null;
        var winnerLock = new object();

        var tasks = modes.Select((m, idx) => Task.Run(() =>
        {
            if (idx > 0 && raceCts.Token.WaitHandle.WaitOne(idx * 350))
                return;
            if (raceCts.IsCancellationRequested) return;

            string? pem = null;
            bool matched = false;
            bool sawCert = false;
            TcpClient? tcp = null;
            try
            {
                tcp = new TcpClient { NoDelay = true };
                using var cancelReg = raceCts.Token.Register(() => { try { tcp.Dispose(); } catch { } });
                if (!tcp.ConnectAsync(host, port).Wait(4000, raceCts.Token))
                    throw new TimeoutException("Proxy server did not respond.");
                tcp.ReceiveTimeout = 4000;
                tcp.SendTimeout = 4000;
                Stream baseStream = m.Split == TlsSplitMode.None
                    ? tcp.GetStream()
                    : new SplitFirstWriteStream(tcp.GetStream(), m.Split, m.DelayMs, m.Cover ? m.TargetHost : null);
                using var ssl = new SslStream(baseStream, false, (_, certificate, _, _) =>
                {
                    if (certificate is null) return false;
                    sawCert = true;
                    var der = certificate.Export(X509ContentType.Cert);
                    var digest = SHA256.HashData(der);
                    matched = CryptographicOperations.FixedTimeEquals(expected, digest);
                    if (matched) pem = PemEncoding.WriteString("CERTIFICATE", der);
                    return matched;
                });
                var opts = new SslClientAuthenticationOptions
                {
                    TargetHost = m.TargetHost,
                    EnabledSslProtocols = m.Proto,
                };
                if (m.Alpn)
                    opts.ApplicationProtocols = [SslApplicationProtocol.Http11];
                ssl.AuthenticateAsClient(opts);
                if (!matched || pem is null)
                    throw new InvalidOperationException("TLS fingerprint mismatch.");
                lock (winnerLock)
                {
                    if (winnerPem is null)
                    {
                        winnerPem = pem;
                        raceCts.Cancel();
                    }
                }
            }
            catch (InvalidOperationException ex)
            {
                lock (winnerLock)
                {
                    fatalErr ??= ex;
                    raceCts.Cancel();
                }
            }
            catch (Exception ex)
            {
                if (sawCert && !matched)
                {
                    lock (winnerLock)
                    {
                        fatalErr ??= new InvalidOperationException("TLS fingerprint mismatch.");
                        raceCts.Cancel();
                    }
                }
                else if (!raceCts.IsCancellationRequested)
                {
                    lock (winnerLock) lastErr = ex;
                }
            }
            finally
            {
                try { tcp?.Dispose(); } catch { }
            }
        })).ToArray();

        try { Task.WaitAll(tasks); } catch { }
        if (winnerPem is not null) return winnerPem;
        if (fatalErr is not null) throw fatalErr;
        throw lastErr ?? new TimeoutException("Proxy server did not respond.");
    }

    private static int GetFreePort()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        return ((IPEndPoint)listener.LocalEndpoint).Port;
    }

    private string BuildCoreConfigJson(ProxyConfig proxy, int port)
    {
        var rules = new List<object>();
        var force = SplitDomains(_routes.Force);
        var direct = SplitDomains(_routes.Direct);
        if (force.Length > 0) rules.Add(new { action = "proxy", suffix = force });
        if (direct.Length > 0) rules.Add(new { action = "direct", suffix = direct });
        if (_routes.Bypass) rules.Add(new { action = "direct", suffix = DirectDomains });
        if (_routes.Selective)
        {
            rules.Add(new { action = "proxy", suffix = ServiceDomains });
            rules.Add(new { action = "proxy", ip = new[] { "0.0.0.0/0", "::/0" } });
        }
        return JsonSerializer.Serialize(new
        {
            port,
            remote = false,
            proxy,
            rules,
            final = _routes.Selective ? "direct" : "proxy",
            strategy = "AsIs",
            pac = ""
        });
    }

    private static string[] SplitDomains(string raw) =>
        (raw ?? "").Split([',', ' ', '\n', '\r', ';'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
            .Select(d => d.ToLowerInvariant().TrimStart('*').Trim('.'))
            .Where(d => d.Length > 0 && d.Length <= 253)
            .Distinct()
            .ToArray();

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
            sb.AppendLine($"LocalPort: {port} Selective={_routes.Selective} Bypass={_routes.Bypass} SysProxy={_routes.SystemProxy} Winws={_routes.DiscordVoice} WinwsActive={IsWinwsRunning}");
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

    private Process StartCoreProcess(ProxyConfig proxy, int port)
    {
        if (!File.Exists(_relayNetPath))
            throw new FileNotFoundException("relay-net.exe not found next to Relay.exe.");
        ClearCoreLog();
        var psi = new ProcessStartInfo(_relayNetPath)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        var proc = Process.Start(psi) ?? throw new InvalidOperationException("Failed to start relay-net.exe.");
        proc.OutputDataReceived += (_, _) => { };
        proc.ErrorDataReceived += (_, e) => AppendCoreLog(e.Data);
        proc.BeginOutputReadLine();
        proc.BeginErrorReadLine();
        proc.StandardInput.Write(BuildCoreConfigJson(proxy, port));
        proc.StandardInput.Close();
        proc.EnableRaisingEvents = true;
        proc.Exited += (_, _) => OnCoreExited(proc);
        for (int i = 0; i < 80; i++)
        {
            Thread.Sleep(25);
            if (proc.HasExited) break;
            try
            {
                using var test = new TcpClient();
                if (test.ConnectAsync(IPAddress.Loopback, port).Wait(100)) return proc;
            }
            catch { }
        }
        try { if (!proc.HasExited) proc.Kill(true); } catch { }
        throw new InvalidOperationException("Local proxy failed to start.");
    }

    private async Task<CheckResult> ProbeLocalPortAsync(int port, CancellationToken ct)
    {
        string[] hosts = ["api.ipify.org", "checkip.amazonaws.com"];
        Exception? lastErr = null;
        foreach (var host in hosts)
        {
            try
            {
                using var tcp = new TcpClient();
                using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                timeoutCts.CancelAfter(TimeSpan.FromSeconds(18));
                await tcp.ConnectAsync(IPAddress.Loopback, port, timeoutCts.Token).ConfigureAwait(false);
                tcp.NoDelay = true;
                var stream = tcp.GetStream();
                var req = $"GET http://{host}/ HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n";
                var sw = Stopwatch.StartNew();
                await stream.WriteAsync(Encoding.ASCII.GetBytes(req), timeoutCts.Token).ConfigureAwait(false);
                using var reader = new StreamReader(stream, Encoding.ASCII, false, 4096, leaveOpen: true);
                var status = await reader.ReadLineAsync(timeoutCts.Token).ConfigureAwait(false);
                long ms = Math.Max(1, sw.ElapsedMilliseconds);
                if (status is null || !status.Contains(" 200 "))
                    throw new IOException("Proxy returned error: " + (status ?? "empty"));
                while (true)
                {
                    var line = await reader.ReadLineAsync(timeoutCts.Token).ConfigureAwait(false);
                    if (string.IsNullOrEmpty(line)) break;
                }
                var ip = (await reader.ReadLineAsync(timeoutCts.Token).ConfigureAwait(false))?.Trim() ?? "";
                if (!IPAddress.TryParse(ip, out var parsed))
                    throw new IOException("Invalid IP response.");
                // First request after start includes cold TLS + WebSocket bootstrap.
                // Take one fast follow-up sample on the now-warm WSS-MUX pool so the UI shows real latency.
                if (ms > 550)
                {
                    try
                    {
                        using var tcp2 = new TcpClient();
                        using var warmCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                        warmCts.CancelAfter(TimeSpan.FromSeconds(4));
                        await tcp2.ConnectAsync(IPAddress.Loopback, port, warmCts.Token).ConfigureAwait(false);
                        tcp2.NoDelay = true;
                        var s2 = tcp2.GetStream();
                        var sw2 = Stopwatch.StartNew();
                        await s2.WriteAsync(Encoding.ASCII.GetBytes(req), warmCts.Token).ConfigureAwait(false);
                        using var r2 = new StreamReader(s2, Encoding.ASCII, false, 4096, leaveOpen: true);
                        var st2 = await r2.ReadLineAsync(warmCts.Token).ConfigureAwait(false);
                        long ms2 = Math.Max(1, sw2.ElapsedMilliseconds);
                        if (st2 is not null && st2.Contains(" 200 "))
                            ms = Math.Min(ms, ms2);
                    }
                    catch { }
                }
                return new CheckResult { Ip = parsed.ToString(), Ms = ms };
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
        throw lastErr ?? new TimeoutException("Proxy did not respond.");
    }

    public void CancelCheck()
    {
        try { _activeCheckCts?.Cancel(); } catch { }
    }

    public async Task<CheckResult> SaveAndConnectAsync(ProxyConfig proposed)
    {
        if (_routes.DiscordVoice && proposed.Scheme == "https")
        {
            await Task.Run(() => EnsureWinwsStarted(proposed.ServerPort, proposed.Server, requireCore: false, waitReady: true)).ConfigureAwait(false);
        }
        var cts = new CancellationTokenSource(TimeSpan.FromSeconds(25));
        _activeCheckCts = cts;
        int trialPort = GetFreePort();
        var trial = await Task.Run(() => StartCoreProcess(proposed, trialPort), cts.Token).ConfigureAwait(false);
        try
        {
            var res = await ProbeLocalPortAsync(trialPort, cts.Token).ConfigureAwait(false);
            lock (_gate)
            {
                StopCoreUnsafe();
                _proxy = proposed;
                _port = trialPort;
                _paused = false;
                _core = trial;
                LastIp = res.Ip;
                LastMs = res.Ms;
                Persist();
                SetSystemProxy(_routes.SystemProxy ? trialPort : null);
            }
            WriteDiagnosticLog("SaveAndConnect", proposed, trialPort, null, res);
            if (_routes.DiscordVoice) _ = Task.Run(() => EnsureWinwsStarted(proposed.ServerPort, proposed.Server, requireCore: true, waitReady: false));
            return res;
        }
        catch (Exception ex)
        {
            WriteDiagnosticLog("SaveAndConnect", proposed, trialPort, ex);
            try { if (!trial.HasExited) trial.Kill(true); } catch { }
            throw;
        }
        finally
        {
            _activeCheckCts = null;
            cts.Dispose();
        }
    }

    public async Task<CheckResult> ConnectOrCheckAsync(bool persistPauseOnFailure = true, CancellationToken externalCt = default, bool preStartWinws = true)
    {
        if (_proxy is null) throw new InvalidOperationException("No proxy configured.");
        var proxySnap = _proxy;
        lock (_gate) { _paused = false; }
        if (preStartWinws && _routes.DiscordVoice && proxySnap.Scheme == "https")
        {
            await Task.Run(() => EnsureWinwsStarted(proxySnap.ServerPort, proxySnap.Server, requireCore: false, waitReady: true), externalCt).ConfigureAwait(false);
        }
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(externalCt);
        cts.CancelAfter(TimeSpan.FromSeconds(25));
        _activeCheckCts = cts;
        int port = 0;
        try
        {
            lock (_gate)
            {
                _paused = false;
                if (_core is null || _core.HasExited)
                {
                    if (_port > 0)
                    {
                        try
                        {
                            _core = StartCoreProcess(_proxy, _port);
                        }
                        catch (InvalidOperationException)
                        {
                            _port = GetFreePort();
                            _core = StartCoreProcess(_proxy, _port);
                        }
                    }
                    else
                    {
                        _port = GetFreePort();
                        _core = StartCoreProcess(_proxy, _port);
                    }
                }
                port = _port;
            }
            var res = await ProbeLocalPortAsync(port, cts.Token).ConfigureAwait(false);
            lock (_gate)
            {
                if (_paused) throw new OperationCanceledException();
                LastIp = res.Ip;
                LastMs = res.Ms;
                Persist();
                SetSystemProxy(_routes.SystemProxy ? port : null);
            }
            WriteDiagnosticLog("ConnectOrCheck", _proxy, port, null, res);
            if (_routes.DiscordVoice) _ = Task.Run(() => EnsureWinwsStarted(proxySnap.ServerPort, proxySnap.Server, requireCore: true, waitReady: false));
            return res;
        }
        catch (Exception ex)
        {
            WriteDiagnosticLog("ConnectOrCheck", _proxy, port, ex);
            if (persistPauseOnFailure)
            {
                Disconnect();
            }
            else
            {
                lock (_gate)
                {
                    StopCoreUnsafe();
                    StopWinwsUnsafe();
                    LastIp = "";
                    LastMs = 0;
                    SetSystemProxy(null);
                }
            }
            throw;
        }
        finally
        {
            if (ReferenceEquals(_activeCheckCts, cts))
                _activeCheckCts = null;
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
                return await ConnectOrCheckAsync(persistPauseOnFailure: false, externalCt: ct, preStartWinws: IsElevated()).ConfigureAwait(false);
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
            _paused = true;
            StopCoreUnsafe();
            StopWinwsUnsafe();
            SetSystemProxy(null);
        }
        throw lastErr ?? new TimeoutException("Proxy server did not respond on boot.");
    }

    public void Disconnect()
    {
        lock (_gate)
        {
            _paused = true;
            StopCoreUnsafe();
            StopWinwsUnsafe();
            LastIp = "";
            LastMs = 0;
            SetSystemProxy(null);
            Persist();
        }
    }

    public void Forget()
    {
        lock (_gate)
        {
            StopCoreUnsafe();
            StopWinwsUnsafe();
            SetSystemProxy(null);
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
        _routes = routes;
        File.WriteAllText(_routesPath, JsonSerializer.Serialize(_routes));
        bool wantWinws = false;
        int proxyPort = 0;
        string? proxyHost = null;
        lock (_gate)
        {
            if (_proxy is not null && !_paused)
            {
                StopCoreUnsafe();
                _core = StartCoreProcess(_proxy, _port);
                SetSystemProxy(_routes.SystemProxy ? _port : null);
                wantWinws = _routes.DiscordVoice;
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

    private void OnCoreExited(Process exited)
    {
        if (_shuttingDown) return;
        bool dropped = false;
        lock (_gate)
        {
            if (ReferenceEquals(_core, exited) && !_paused)
            {
                _core = null;
                _paused = true;
                LastIp = "";
                LastMs = 0;
                StopWinwsUnsafe();
                SetSystemProxy(null);
                dropped = true;
            }
        }
        if (dropped)
        {
            try { ConnectionDropped?.Invoke(); } catch { }
        }
    }

    private void StopCoreUnsafe()
    {
        if (_core is not null)
        {
            var proc = _core;
            _core = null;
            try { if (!proc.HasExited) proc.Kill(true); } catch { }
            try { proc.Dispose(); } catch { }
        }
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
        if (!File.Exists(winwsExe)) return;

        var safeHost = (!string.IsNullOrWhiteSpace(proxyHost) && IPAddress.TryParse(proxyHost.Trim(), out var parsedIp))
            ? parsedIp.ToString()
            : "";
        var targetKey = $"{safeHost}:{proxyPort}";

        bool elevated = IsElevated();
        string? stopFile = null;
        bool restarted = false;
        lock (_gate)
        {
            if (!_routes.DiscordVoice) return;
            if (requireCore && (_paused || _core is null || _core.HasExited)) return;
            if (_winws is { HasExited: false })
            {
                if (string.Equals(_winwsTarget, targetKey, StringComparison.Ordinal)) return;
                StopWinwsUnsafe();
                restarted = true;
            }
            else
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

        lock (_gate)
        {
            if (!_routes.DiscordVoice) return;
            if (requireCore && (_paused || _core is null || _core.HasExited)) return;
            if (_winws is { HasExited: false }) return;
            try { if (Process.GetProcessesByName("winws2").Length > 0) return; } catch { }

            if (elevated)
            {
                try
                {
                    var ipset = WriteUpstreamIpset(_root, safeHost);
                    var psi = new ProcessStartInfo(winwsExe, BuildWinwsArgs(proxyPort, ipset))
                    {
                        WorkingDirectory = _winwsDir,
                        UseShellExecute = false,
                        CreateNoWindow = true,
                    };
                    _winws = Process.Start(psi);
                    _winwsStopFile = null;
                    _winwsTarget = targetKey;
                }
                catch { }
                if (waitReady) Thread.Sleep(500);
                return;
            }

            stopFile = Path.Combine(_root, $"winws-stop-{Guid.NewGuid():N}.flag");
            try { if (File.Exists(stopFile)) File.Delete(stopFile); } catch { }
            _winwsStopFile = stopFile;
            _winwsTarget = targetKey;
        }

        // Launch an invisible elevated Relay helper outside _gate so UAC never blocks the UI thread.
        try
        {
            var selfExe = Environment.ProcessPath ?? Path.Combine(AppContext.BaseDirectory, "Relay.exe");
            var hostArg = string.IsNullOrEmpty(safeHost) ? "" : $" \"{safeHost}\"";
            var psi = new ProcessStartInfo(selfExe)
            {
                Arguments = $"--winws-host {Environment.ProcessId} \"{stopFile}\" {proxyPort}{hostArg}",
                WorkingDirectory = AppContext.BaseDirectory,
                UseShellExecute = true,
                Verb = "runas",
                WindowStyle = ProcessWindowStyle.Hidden,
            };
            var host = Process.Start(psi);
            lock (_gate)
            {
                if (!_routes.DiscordVoice || (requireCore && _paused))
                {
                    try { if (stopFile is not null) File.WriteAllText(stopFile, "stop"); } catch { }
                    host?.Dispose();
                    return;
                }
                _winws = host;
            }
            if (waitReady)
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
            // User declined UAC prompt — Relay HTTP/HTTPS proxy continues working normally.
            lock (_gate) { _winwsStopFile = null; _winwsTarget = null; }
        }
        catch
        {
            lock (_gate) { _winwsStopFile = null; _winwsTarget = null; }
        }
    }

    private static void UnloadWinDivertDriver()
    {
        try
        {
            if (Process.GetProcessesByName("winws2").Length > 0 || Process.GetProcessesByName("winws").Length > 0)
                return;
        }
        catch { }

        foreach (var svc in new[] { "WinDivert", "WinDivert14" })
        {
            try
            {
                using var stop = Process.Start(new ProcessStartInfo("sc.exe", $"stop {svc}")
                {
                    UseShellExecute = false,
                    CreateNoWindow = true,
                });
                stop?.WaitForExit(2000);
            }
            catch { }
            try
            {
                using var del = Process.Start(new ProcessStartInfo("sc.exe", $"delete {svc}")
                {
                    UseShellExecute = false,
                    CreateNoWindow = true,
                });
                del?.WaitForExit(2000);
            }
            catch { }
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
        bool hadDirectElevated = false;
        if (_winws is not null)
        {
            try
            {
                if (!_winws.HasExited && IsElevated())
                {
                    _winws.Kill(true);
                    _winws.WaitForExit(2000);
                    hadDirectElevated = true;
                }
            }
            catch { }
            try { _winws.Dispose(); } catch { }
            _winws = null;
        }
        if (hadDirectElevated)
        {
            UnloadWinDivertDriver();
        }
    }

    // Elevated background helper: runs winws2.exe invisibly and terminates it automatically
    // (including unloading WinDivert64.sys) when Relay stops or exits — zero UAC on disconnect/uninstall.
    public static void RunWinwsHost(int parentPid, string stopFilePath, int proxyPort = 0, string? proxyHost = null)
    {
        var winwsDir = Path.Combine(AppContext.BaseDirectory, "winws");
        var winwsExe = Path.Combine(winwsDir, "winws2.exe");
        if (!File.Exists(winwsExe)) return;

        Process? parent = null;
        try { parent = Process.GetProcessById(parentPid); } catch { return; }

        Process? proc = null;
        try
        {
            var dataDir = Path.GetDirectoryName(stopFilePath) ?? winwsDir;
            var ipset = WriteUpstreamIpset(dataDir, proxyHost);
            var args = BuildWinwsArgs(proxyPort, ipset);
            var psi = new ProcessStartInfo(winwsExe, args)
            {
                WorkingDirectory = winwsDir,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardError = true,
            };
            proc = Process.Start(psi);
            if (proc is null) return;
            var errLines = new List<string>();
            proc.ErrorDataReceived += (_, e) =>
            {
                if (!string.IsNullOrWhiteSpace(e.Data) && errLines.Count < 20)
                    lock (errLines) errLines.Add(e.Data);
            };
            proc.BeginErrorReadLine();

            while (!proc.HasExited)
            {
                if (File.Exists(stopFilePath)) break;
                try { if (parent.HasExited) break; } catch { break; }
                Thread.Sleep(200);
            }
            if (proc.HasExited && errLines.Count > 0)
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
            UnloadWinDivertDriver();
            try { if (File.Exists(stopFilePath)) File.Delete(stopFilePath); } catch { }
        }
    }

    private static void EnsureFirefoxSystemProxy()
    {
        try
        {
            var profilesDir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                "Mozilla", "Firefox", "Profiles");
            if (!Directory.Exists(profilesDir)) return;

            bool firefoxRunning = Process.GetProcessesByName("firefox").Length > 0;
            foreach (var dir in Directory.GetDirectories(profilesDir))
            {
                var prefsPath = Path.Combine(dir, "prefs.js");
                if (!File.Exists(prefsPath)) continue;

                var prefsText = File.ReadAllText(prefsPath);
                // Only fix profiles stuck on WPAD auto-detect (4) or No proxy (0),
                // leaving explicit Manual (1) or PAC (2) setups untouched.
                var m = Regex.Match(prefsText, @"user_pref\(""network\.proxy\.type"",\s*([04])\);");
                if (!m.Success) continue;

                var userJsPath = Path.Combine(dir, "user.js");
                var existing = File.Exists(userJsPath) ? File.ReadAllText(userJsPath) : "";
                const string marker = "// Managed by Relay";
                if (!existing.Contains(marker, StringComparison.Ordinal))
                {
                    var sep = existing.Length > 0 && !existing.EndsWith('\n') ? Environment.NewLine : "";
                    File.WriteAllText(userJsPath,
                        existing + sep + marker + Environment.NewLine + "user_pref(\"network.proxy.type\", 5);" + Environment.NewLine);
                }
                if (!firefoxRunning)
                {
                    var updated = Regex.Replace(prefsText,
                        @"user_pref\(""network\.proxy\.type"",\s*[04]\);",
                        "user_pref(\"network.proxy.type\", 5);");
                    File.WriteAllText(prefsPath, updated);
                }
            }
        }
        catch { }
    }

    private static readonly string[] ManagedEnvVars = ["HTTP_PROXY", "HTTPS_PROXY", "WSS_PROXY"];

    private void SetUserProxyEnv(int? port)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey("Environment", writable: true);
            if (key is null) return;

            bool changed = false;
            if (port is > 0)
            {
                var url = $"http://127.0.0.1:{port}";
                foreach (var name in ManagedEnvVars)
                    key.SetValue(name, url, RegistryValueKind.String);
                key.SetValue("NO_PROXY", "localhost,127.0.0.1,::1,.local", RegistryValueKind.String);
                _envProxyOwnedValue = url;
                changed = true;
            }
            else
            {
                var owned = _envProxyOwnedValue ?? (_port > 0 ? $"http://127.0.0.1:{_port}" : null);
                if (owned is not null)
                {
                    foreach (var name in ManagedEnvVars)
                    {
                        if (string.Equals(key.GetValue(name) as string, owned, StringComparison.OrdinalIgnoreCase))
                        {
                            key.DeleteValue(name, throwOnMissingValue: false);
                            changed = true;
                        }
                    }
                    if (changed && string.Equals(key.GetValue("NO_PROXY") as string, "localhost,127.0.0.1,::1,.local", StringComparison.OrdinalIgnoreCase))
                        key.DeleteValue("NO_PROXY", throwOnMissingValue: false);
                }
                _envProxyOwnedValue = null;
            }

            if (changed)
            {
                _ = Task.Run(() =>
                {
                    try { SendMessageTimeoutW(new IntPtr(0xFFFF), 0x001A, UIntPtr.Zero, "Environment", 0x0002, 1000, out _); }
                    catch { }
                });
            }
        }
        catch { }
    }

    private static bool ApplyWinInetPerConnectionProxy(int? port)
    {
        IntPtr serverPtr = IntPtr.Zero;
        IntPtr bypassPtr = IntPtr.Zero;
        IntPtr optsPtr = IntPtr.Zero;
        IntPtr listPtr = IntPtr.Zero;
        try
        {
            bool enable = port is > 0;
            serverPtr = Marshal.StringToHGlobalUni(enable ? $"127.0.0.1:{port}" : "");
            bypassPtr = Marshal.StringToHGlobalUni(enable ? BypassList : "");

            var options = new InternetPerConnOption[3];
            options[0].dwOption = INTERNET_PER_CONN_FLAGS;
            options[0].Value.dwValue = enable ? (PROXY_TYPE_DIRECT | PROXY_TYPE_PROXY) : PROXY_TYPE_DIRECT;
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

            bool ok = InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_PER_CONNECTION_OPTION, listPtr, list.dwSize);
            InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_SETTINGS_CHANGED, IntPtr.Zero, 0);
            InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_REFRESH, IntPtr.Zero, 0);
            return ok;
        }
        catch { return false; }
        finally
        {
            if (listPtr != IntPtr.Zero) Marshal.FreeHGlobal(listPtr);
            if (optsPtr != IntPtr.Zero) Marshal.FreeHGlobal(optsPtr);
            if (bypassPtr != IntPtr.Zero) Marshal.FreeHGlobal(bypassPtr);
            if (serverPtr != IntPtr.Zero) Marshal.FreeHGlobal(serverPtr);
        }
    }

    private bool IsOurSystemProxyInRegistry(RegistryKey key)
    {
        if (_port <= 0) return false;
        var cur = key.GetValue("ProxyServer") as string ?? "";
        var ours = $"127.0.0.1:{_port}";
        return cur.Contains(ours, StringComparison.OrdinalIgnoreCase);
    }

    private void SetSystemProxy(int? port)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(InternetSettingsKey, writable: true);
            if (port is > 0)
            {
                ApplyWinInetPerConnectionProxy(port);
                if (key is not null)
                {
                    key.SetValue("ProxyEnable", 1, RegistryValueKind.DWord);
                    key.SetValue("ProxyServer", $"127.0.0.1:{port}", RegistryValueKind.String);
                    key.SetValue("ProxyOverride", BypassList, RegistryValueKind.String);
                }
                _systemProxyOwned = true;
                EnsureFirefoxSystemProxy();
                InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_SETTINGS_CHANGED, IntPtr.Zero, 0);
                InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_REFRESH, IntPtr.Zero, 0);
            }
            else if (_systemProxyOwned || (key is not null && IsOurSystemProxyInRegistry(key)))
            {
                // Atomically resets both Internet Settings and Connections\DefaultConnectionSettings
                // to PROXY_TYPE_DIRECT so Firefox immediately resumes normal direct browsing.
                ApplyWinInetPerConnectionProxy(null);
                if (key is not null)
                {
                    key.SetValue("ProxyEnable", 0, RegistryValueKind.DWord);
                    if (IsOurSystemProxyInRegistry(key))
                        key.SetValue("ProxyServer", "", RegistryValueKind.String);
                }
                _systemProxyOwned = false;
                InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_SETTINGS_CHANGED, IntPtr.Zero, 0);
                InternetSetOptionW(IntPtr.Zero, INTERNET_OPTION_REFRESH, IntPtr.Zero, 0);
            }
        }
        catch { }
        SetUserProxyEnv(port);
    }

    public void ReleaseOnExit()
    {
        _shuttingDown = true;
        lock (_gate)
        {
            StopCoreUnsafe();
            StopWinwsUnsafe();
            SetSystemProxy(null);
        }
    }

    private static string? FindMsixAumid(string[] prefixes)
    {
        if (prefixes.Length == 0) return null;
        try
        {
            const string regPath = @"Software\Classes\Local Settings\Software\Microsoft\Windows\CurrentVersion\AppModel\Repository\Packages";
            using var root = Registry.CurrentUser.OpenSubKey(regPath);
            if (root is null) return null;
            foreach (var subName in root.GetSubKeyNames())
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

    public static DetectedApp DetectDesktopApp(DesktopAppItem item)
    {
        if (item.Title == "Discord")
        {
            var latest = FindLatestDiscordExe();
            if (latest is not null) return new DetectedApp(latest, null);
        }
        var exe = item.WinPaths.FirstOrDefault(File.Exists);
        if (exe is not null) return new DetectedApp(exe, null);
        var aumid = FindMsixAumid(item.MsixPrefixes);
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

    public void OpenUrl(string raw)
    {
        var url = (raw ?? "").Trim();
        if (string.IsNullOrEmpty(url)) return;
        if (!url.Contains("://")) url = "https://" + url;
        Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
    }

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
        else if (usePerAppFlags && item.Title is "Antigravity" or "Cursor" or "Claude" or "ChatGPT")
        {
            psi.ArgumentList.Add($"--proxy-server=http://127.0.0.1:{_port}");
            psi.ArgumentList.Add("--disable-quic");
        }
        Process.Start(psi);
    }
}
