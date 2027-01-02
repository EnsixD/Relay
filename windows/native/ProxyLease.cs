using Microsoft.Win32;
using System.IO;
using System.Security.Cryptography;
using System.Text.Json;

namespace Relay;

// WinINet and the environment can belong to another proxy. Preserve the previous
// settings across restarts, including arbitrary user values. Only restore values
// that still match what Relay applied. The snapshot can contain proxy credentials.
internal sealed class ProxyLease
{
    private const string Internet = @"Software\Microsoft\Windows\CurrentVersion\Internet Settings";
    private const string Connections = Internet + @"\Connections";
    internal static readonly string[] EnvironmentNames = ["HTTP_PROXY", "HTTPS_PROXY", "WSS_PROXY", "WS_PROXY", "ALL_PROXY", "NO_PROXY"];
    private static readonly (string Key, string[] Names)[] Groups =
    [
        (Internet, ["ProxyEnable", "ProxyServer", "ProxyOverride", "AutoConfigURL"]),
        (Connections, ["DefaultConnectionSettings", "SavedLegacySettings"]),
        ("Environment", EnvironmentNames)
    ];

    public sealed record Entry(RegistryValueKind Kind, string Value)
    {
        internal static Entry? Read(RegistryKey? key, string name)
        {
            if (key?.GetValue(name, null, RegistryValueOptions.DoNotExpandEnvironmentNames) is not { } val)
                return null;
            var kind = key.GetValueKind(name);
            return val switch
            {
                string text => new(kind, text),
                int number => new(kind, number.ToString(System.Globalization.CultureInfo.InvariantCulture)),
                byte[] bytes => new(kind, Convert.ToBase64String(bytes)),
                _ => throw new InvalidDataException("Unexpected system proxy value type.")
            };
        }

        internal void Restore(RegistryKey key, string name)
        {
            object value = Kind switch
            {
                RegistryValueKind.Binary => Convert.FromBase64String(Value),
                RegistryValueKind.DWord => int.Parse(Value, System.Globalization.CultureInfo.InvariantCulture),
                _ => Value
            };
            key.SetValue(name, value, Kind);
        }
    }

    public Dictionary<string, Entry?> Previous { get; set; } = new();
    public Dictionary<string, Entry?> Applied { get; set; } = new();
    public int Port { get; set; }
    public string? PacUrl { get; set; }

    private static Dictionary<string, Entry?> Snapshot(RegistryKey root)
    {
        var result = new Dictionary<string, Entry?>();
        foreach (var (path, names) in Groups)
        {
            using var key = root.OpenSubKey(path);
            foreach (var name in names) result[name] = Entry.Read(key, name);
        }
        return result;
    }

    private static ProxyLease? Load(string path)
    {
        if (!File.Exists(path)) return null;
        byte[] raw = ProtectedData.Unprotect(File.ReadAllBytes(path), null, DataProtectionScope.CurrentUser);
        return JsonSerializer.Deserialize<ProxyLease>(raw) ?? throw new InvalidDataException("Invalid proxy snapshot.");
    }

    private void Save(string path)
    {
        var raw = JsonSerializer.SerializeToUtf8Bytes(this);
        var data = ProtectedData.Protect(raw, null, DataProtectionScope.CurrentUser);
        File.WriteAllBytes(path + ".tmp", data);
        File.Move(path + ".tmp", path, true);
    }

    // Another app can take over manual settings while leaving our PAC in place,
    // or vice versa. Connection blobs encode both settings as a single unit.
    internal bool Owns(string name, Dictionary<string, Entry?> current)
    {
        var manual = Port > 0 && current.GetValueOrDefault("ProxyServer")?.Value == $"127.0.0.1:{Port}";
        // Empty marks a manual-only lease. Null identifies pre-PAC versions.
        // An external PAC or proxy takeover must always win on disconnect.
        var currentPac = current.GetValueOrDefault("AutoConfigURL")?.Value;
        var pac = PacUrl == "" ? manual && string.IsNullOrEmpty(currentPac) : PacUrl != null && currentPac == PacUrl;
        return name switch
        {
            "AutoConfigURL" => pac,
            "ProxyServer" or "ProxyOverride" or "ProxyEnable" => manual,
            "DefaultConnectionSettings" or "SavedLegacySettings" => manual && (PacUrl == null || pac),
            _ => EnvironmentNames.Contains(name)
        };
    }

    internal static void Apply(string path, int port, string pacUrl, Action set, RegistryKey? root = null)
    {
        root ??= Registry.CurrentUser;
        var lease = Load(path) ?? new();
        // An older version may have crashed while a manual proxy and global
        // environment variables were leased. Restore only values it still owns.
        if (lease.Port > 0 && lease.PacUrl is null)
        {
            Release(path, root);
            lease = new();
        }
        var current = Snapshot(root);
        foreach (var (name, value) in current)
        {
            if (!lease.Applied.TryGetValue(name, out var saved) || saved != value || !lease.Owns(name, current))
                lease.Previous[name] = value;
        }
        lease.Port = port;
        lease.PacUrl = pacUrl;
        lease.Applied.Clear();
        lease.Save(path);
        try { set(); }
        finally
        {
            lease.Applied = Snapshot(root);
            lease.Save(path);
        }
    }

    internal static bool Release(string path, RegistryKey? root = null) => Release(path, out _, root);

    internal static bool Release(string path, out int directPort, RegistryKey? root = null)
    {
        directPort = 0;
        root ??= Registry.CurrentUser;
        var lease = Load(path);
        if (lease is null) return false;
        var current = Snapshot(root);
        // Restore the two ownership markers last. If a write fails earlier,
        // another attempt can still recognize the connection and its settings.
        foreach (var (group, names) in Groups.Reverse())
        {
            using var key = root.OpenSubKey(group, writable: true);
            if (key is null) continue;
            foreach (var name in names.OrderBy(n => n is "ProxyServer" or "AutoConfigURL"))
            {
                if (!lease.Owns(name, current) || !lease.Previous.TryGetValue(name, out var previous)) continue;
                var value = Entry.Read(key, name);
                if (lease.Applied.TryGetValue(name, out var expected))
                {
                    if (value != expected || previous == value) continue;
                }
                else if (group == "Environment" && value?.Value !=
                    (name == "NO_PROXY" ? "localhost,127.0.0.1,::1,.local" : $"http://127.0.0.1:{lease.Port}")) continue;
                if (previous is null) key.DeleteValue(name, false);
                else previous.Restore(key, name);
            }
        }
        var after = Snapshot(root);
        foreach (var name in new[] { "ProxyServer", "AutoConfigURL" }.Concat(EnvironmentNames))
        {
            if (!lease.Previous.TryGetValue(name, out var previous) || previous == after[name]) continue;
            string? owned = name switch
            {
                "ProxyServer" => $"127.0.0.1:{lease.Port}",
                "AutoConfigURL" => lease.PacUrl,
                "NO_PROXY" => null,
                _ => $"http://127.0.0.1:{lease.Port}"
            };
            if (owned != null && after[name]?.Value == owned)
                throw new IOException("Windows has not released the Relay proxy.");
        }
        File.Delete(path);
        // Only offer the old port when we actually owned the enabled system
        // proxy and restored a direct configuration. Respect external takeovers.
        if (lease.PacUrl == "" && lease.Owns("AutoConfigURL", current) &&
            current["ProxyEnable"]?.Value == "1" &&
            after["ProxyEnable"]?.Value is null or "0" &&
            string.IsNullOrEmpty(after["AutoConfigURL"]?.Value) &&
            EnvironmentNames.All(name => name == "NO_PROXY" || string.IsNullOrEmpty(after[name]?.Value)))
            directPort = lease.Port;
        return true;
    }
}
