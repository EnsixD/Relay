using System.Globalization;
using System.IO;
using System.Net;
using System.Text.Json;

namespace Relay;

internal static class WindowsRouting
{
    private static readonly string[] DirectDomains = JsonSerializer.Deserialize<string[]>(Resource("direct-domains.json"))!;
    private static readonly string Local = Resource("local-hosts.txt").Trim();

    private static string Resource(string name)
    {
        using var file = typeof(WindowsRouting).Assembly.GetManifestResourceStream(name)
            ?? throw new InvalidOperationException("Missing routing asset " + name);
        using var reader = new StreamReader(file);
        return reader.ReadToEnd();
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

        rules.Add(new { action = "direct", regex = new[] { Local } });
        Add("proxy", MetaRoutes.MetaDomains);
        Add("direct", DirectDomains.Where(h => !MetaRoutes.IsMetaHost(h)));
        Add("direct", ParseDomains(prefs.Direct).Where(h => !MetaRoutes.IsMetaHost(h)));

        var pac = $$"""
            var routes = {{JsonSerializer.Serialize(pacRules)}};
            function FindProxyForURL(url, host) {
                host = host.toLowerCase().replace(/[\u3002\uff0e\uff61]/g, ".").replace(/^\[|\]$|\.$/g, "");
                if (/{{Local}}/.test(host)) return "DIRECT";
                for (var i = 0; i < routes.length; i++) {
                    var name = host;
                    while (name) {
                        if (routes[i][1].indexOf("|" + name + "|") >= 0) return routes[i][0];
                        var pos = name.indexOf(".");
                        if (pos < 0) break;
                        name = name.substring(pos + 1);
                    }
                }
                /*relay-geo*/
                return "{{via}}";
            }
            """;
        return JsonSerializer.Serialize(new
        {
            port, proxy, rules, pac, gameBypass = true, geoProfile = true,
            final = "proxy", strategy = "AsIs"
        });
    }
}
