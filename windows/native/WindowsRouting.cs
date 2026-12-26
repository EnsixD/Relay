using System.Globalization;
using System.Net;
using System.Text.Json;

namespace Relay;

internal static class WindowsRouting
{
    private static readonly string[] DirectDomains = LoadDomains();

    private static string[] LoadDomains()
    {
        using var file = typeof(WindowsRouting).Assembly.GetManifestResourceStream("direct-domains.json")
            ?? throw new InvalidOperationException("Missing direct domains.");
        return JsonSerializer.Deserialize<string[]>(file)!;
    }

    private static IEnumerable<string> ParseDomains(string value)
    {
        foreach (var part in (value ?? "").Split([',', ' ', '\t', '\n', '\r', ';'], StringSplitOptions.RemoveEmptyEntries))
        {
            var name = part.TrimStart('*').Trim('.');
            if (IPAddress.TryParse(name, out var address)) { yield return address.ToString(); continue; }
            if (!Uri.TryCreate(name.Contains("://") ? name : "http://" + name, UriKind.Absolute, out var uri)
                || uri.HostNameType == UriHostNameType.Unknown || string.IsNullOrEmpty(uri.Host))
                throw new FormatException("Invalid domain.");
            yield return uri.IdnHost.TrimEnd('.').ToLowerInvariant();
        }
    }

    // One ordered policy for WinINet PAC and the explicit HTTP/SOCKS listener.
    internal static string Build(RoutingPrefs prefs, int port, ProxyConfig? proxy = null)
    {
        string via = $"PROXY 127.0.0.1:{port}";
        var rules = new List<object>();
        var pacRules = new List<object>();
        void Add(string action, IEnumerable<string> hosts)
        {
            var idn = new IdnMapping();
            var suffix = hosts.SelectMany(h => h.Contains("xn--")
                ? new[] { h, idn.GetUnicode(h) } : new[] { h }).Distinct().ToArray();
            if (suffix.Length == 0) return;
            rules.Add(new { action, suffix });
            pacRules.Add(new object[] { action == "direct" ? "DIRECT" : via, "|" + string.Join("|", suffix) + "|" });
        }

        string[] local = [
            @"^[^.:]+$", @"^(0|10|127)\.\d+\.\d+\.\d+$",
            @"^(192\.168|169\.254|172\.(1[6-9]|2\d|3[01])|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7]))\.\d+\.\d+$",
            @"^(::1?$|f[cd][0-9a-f]{2}:|fe[89ab][0-9a-f]:)"
        ];
        rules.Add(new { action = "direct", regex = local });
        Add("direct", ["localhost", "local", "lan", "home.arpa"]);
        Add("direct", DirectDomains);
        Add("direct", ParseDomains(prefs.Direct));

        var pac = $$"""
            var routes = {{JsonSerializer.Serialize(pacRules)}};
            function FindProxyForURL(url, host) {
                host = host.toLowerCase().replace(/^\[|\]$|\.$/g, "");
                if (/{{string.Join("|", local)}}/.test(host)) return "DIRECT";
                for (var i = 0; i < routes.length; i++) {
                    var name = host;
                    while (name) {
                        if (routes[i][1].indexOf("|" + name + "|") >= 0) return routes[i][0];
                        var pos = name.indexOf(".");
                        if (pos < 0) break;
                        name = name.substring(pos + 1);
                    }
                }
                return "{{via}}";
            }
            """;
        return JsonSerializer.Serialize(new
        {
            port, proxy, rules, pac, gameBypass = true,
            final = "proxy", strategy = "AsIs"
        });
    }
}
