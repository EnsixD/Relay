using System.Globalization;
using System.Net;
using System.Text.Json;

namespace Relay;

internal static class WindowsRouting
{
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
        "instagram.com", "cdninstagram.com", "cdninstagram.net", "instagram.net", "instagr.am", "ig.me", "igcdn.com", "igsonar.com",
        "fbcdn.net", "facebook.com", "facebook.net", "fbsbx.com", "fb.com", "fb.me", "threads.net", "threads.com", "meta.com", "meta.ai", "whatsapp.com", "whatsapp.net",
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
        // Download Storage & CDN Backends
        "r2.cloudflarestorage.com", "r2.dev", "cloudflare.com", "cloudflare-ipfs.com",
        "amazonaws.com", "cloudfront.net", "wasabisys.com", "backblazeb2.com", "b2cdn.com",
        "digitaloceanspaces.com", "blob.core.windows.net", "azureedge.net",
        "fastly.net", "fastlylb.net", "b-cdn.net", "bunnycdn.com", "bunny.net",
        "akamaized.net", "akamaihd.net", "hwcdn.net", "stackpathcdn.com", "jsdelivr.net", "unpkg.com"
    ];

    // Do not exclude entire shared CDNs: a game process can use an arbitrary
    // CDN while ordinary browser traffic to the same host still needs Relay.
    private static readonly string[] GameDomains =
    [
        "tanki.su", "lesta.ru", "lesta.games", "lestagames.com", "korabli.su", "tanksblitz.ru",
        "worldoftanks.com", "worldoftanks.eu", "worldoftanks.asia", "worldoftanks.ru",
        "worldofwarships.com", "worldofwarships.eu", "wargaming.net", "wargaming.com", "wgcdn.co",
        "wotblitz.com", "wotblitz.eu", "wowsblitz.com", "wargamingasia.com",
        "steam.com", "steampowered.com", "steamcommunity.com", "steamstatic.com", "steamcontent.com",
        "steamserver.net", "steamusercontent.com", "steamgames.com", "steambroadcast.akamaized.net",
        "steamcdn-a.akamaihd.net", "steamstore-a.akamaihd.net", "steam-chat.com", "steam.tv",
        "valvesoftware.com", "valve.net", "dota2.com", "counter-strike.net", "faceit.com",
        "epicgames.com", "epicgames.dev", "epicgamescdn.com", "epicgames-download1.akamaized.net",
        "unrealengine.com", "fortnite.com", "fallguys.com", "rocketleague.com", "psyonix.com",
        "gog.com", "gog-statics.com", "gogcdn.net", "gogalaxy.com", "gog.net", "humblebundle.com",
        "ea.com", "eaassets-a.akamaihd.net", "origin.com", "origin-a.akamaihd.net", "easports.com",
        "battlefield.com", "ubisoft.com", "ubisoftconnect.com", "ubi.com", "uplay.com",
        "rockstargames.com", "rockstarcdn.com", "rsg.sc", "fivem.net", "cfx.re", "rage.mp",
        "battle.net", "battlenet.com", "blizzard.com", "blzstatic.com", "blizzard.net",
        "activision.com", "callofduty.com", "demonware.net", "overwatch.com",
        "riotgames.com", "riotcdn.net", "leagueoflegends.com", "lolstatic.com", "pvp.net",
        "playvalorant.com", "valorant.com", "riotgames.net", "riotgamescdn.com",
        "roblox.com", "rbxcdn.com", "robloxcdn.com", "minecraft.net", "minecraftservices.com",
        "mojang.com", "minecraftassets.com", "minecrafteducation.net", "tlauncher.org",
        "xbox.com", "xboxlive.com", "xboxservices.com", "xboxab.com", "playfabapi.com",
        "playfab.com", "gamingservices.microsoft.com", "playstation.com", "playstation.net",
        "nintendo.net", "nintendo.com", "nintendowifi.net", "bethesda.net", "zenimax.com",
        "warface.com", "warface.ru", "my.games", "mygames.com", "vkplay.ru", "vkplay.cloud",
        "4game.com", "inn.ru", "innova.com", "gaijin.net", "gaijin.com", "warthunder.com",
        "escapefromtarkov.com", "battlestategames.com", "tarkov.com", "tarkov.dev",
        "hoyoverse.com", "mihoyo.com", "hoyolab.com", "hoyoverse.net", "yuanshen.com",
        "kurogames.com", "kurogame.com", "pubg.com", "pubgmobile.com", "krafton.com",
        "gameforge.com", "ncsoft.com", "nexon.com", "blackdesertonline.com", "pearlabyss.com",
        "square-enix.com", "finalfantasyxiv.com", "guildwars2.com", "arenanet.com",
        "pathofexile.com", "warframe.com", "digitalextremes.com", "bungie.net", "2k.com",
        "easyanticheat.net", "easy.ac", "battleye.com", "anticheatexpert.com", "eac-cdn.com"
    ];

    private static readonly string[] RussianServices =
    [
        "xn--80asehdb", "xn--80aswg", "xn--80adxhks", "xn--d1acj3b", "xn--c1avg", "xn--p1acf",
        "yandex.org", "yandex.by", "yandex.kz", "yandex.st", "yandex-team.com", "yandexadexchange.net",
        "yandexwebcache.net", "yandexcloud.com", "yandexcdn.net", "yandex-images.com",
        "vk-cdn.com", "vkuseraudio.net", "vkuserlive.net", "vkuser.net", "vkuserphoto.net",
        "vkvideo.com", "vkontakte.com", "vkuservideo.net", "vk-portal.net", "vk.company",
        "mycdn.me", "ok.me", "imgsmail.ru", "mail.ru", "dzen.com", "rambler.com",
        "avito.com", "avito.st", "wbstatic.net", "wibes.live", "ozon.com", "ozonusercontent.com",
        "tinkoff.com", "sber.com", "sberdevices.com", "mts.ru", "beeline.ru", "megafon.ru",
        "kinopoisk.com", "ivi.tv", "okko.tv", "start.ru", "smotrim.ru", "boosty.to",
        "habr.com", "habrastorage.org", "pikabu.com", "vc.ru", "dtf.ru", "2gis.ru", "2gis.com"
    ];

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
        Add("direct", GameDomains);
        if (prefs.Bypass) Add("direct", DirectDomains.Concat(RussianServices));
        Add("direct", ParseDomains(prefs.Direct));
        Add("proxy", ParseDomains(prefs.Force));
        if (prefs.Selective) Add("proxy", ServiceDomains);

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
                return "{{(prefs.Selective ? "DIRECT" : via)}}";
            }
            """;
        return JsonSerializer.Serialize(new
        {
            port, proxy, rules, pac, gameBypass = true,
            final = prefs.Selective ? "direct" : "proxy", strategy = "AsIs"
        });
    }
}
