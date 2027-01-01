package ru.relay.app;

import java.nio.file.*;
import java.util.regex.Pattern;

public class RoutesCheck {
    public static void main(String[] args) throws Exception {
        var names = Pattern.compile("\"([a-z0-9.-]+)\"").matcher(Files.readString(Path.of("direct-domains.json")))
            .results().map(m -> m.group(1)).toList();
        GeoRules geo;
        try (var input = Files.newInputStream(Path.of("routing/routing.bin"))) {
            geo = new GeoRules(input);
        }
        var routes = new Routes(names, Files.readString(Path.of("local-hosts.txt")), "*.mine.test, пример.net.;api.ipify.org,facebook.com,57.144.244.1", geo);
        for (String domain : new String[]{"2.16.20.0", "2.16.21.255", "[2001:470:5:5c::1]", "77.88.8.8",
                "cdn.1440.space", "kp-config-smart-tv.akamaized.net", "epicgames-download1-12.file.myqcloud.com",
                "localhost", "10.1.2.3", "::1", "fd01::1", "фото.РФ.", "ya.ru", "vk.com",
                "store.steampowered.com", "epicgames-download1.akamaized.net", "cdn.vkplay.live", "lesta.games",
                "auth.lesta.ru", "login.p1.tanki.su", "korabli.su", "tanksblitz.ru", "sub.mine.test", "пример.net",
                "Yandex。Cloud.", "img.wildberries.com", "x.tatar", "cdn.ozon.global", "static.vk.company", "[::1]",
                "client.riotcdn.net", "blzddist1-a.akamaihd.net", "api.ipify.org", "api.minecraft-services.net"})
            if (!"direct".equals(routes.choose(domain))) throw new AssertionError(domain);
        for (String domain : new String[]{"sub.kp-config-smart-tv.akamaized.net", "1440.space.example", "www.facebook.com", "57.144.244.1",
                "notlesta.games", "vk.com.example", "vkplay.live.example", "tanki.su.example",
                "static.unknown.example", "chatgpt.com", "1.1.1.1", "2606:4700:4700::1111",
                "yandex.cloud.example", "example。org", "notriotcdn.net", "foreign.akamaihd.net", "googleapis.com"})
            if (!"proxy".equals(routes.choose(domain))) throw new AssertionError(domain);
        System.out.println("Android routing passed");
    }
}
