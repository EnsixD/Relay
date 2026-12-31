package main

import (
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

func nonGame(name string) bool {
	switch name {
	case "chrome", "chrome.exe", "chrome_proxy.exe", "chromium", "chromium.exe", "firefox", "firefox.exe",
		"msedge.exe", "msedgewebview2.exe", "opera.exe", "brave.exe", "browser.exe", "vivaldi.exe", "discord", "discord.exe",
		"telegram", "telegram.exe", "telegram-desktop", "facebook", "facebook.exe", "messenger", "messenger.exe",
		"caprine", "caprine.exe", "ferdium", "ferdium.exe", "code", "code.exe", "curl", "curl.exe":
		return true
	}
	return false
}

func gameImage(path string) bool {
	path = filepath.Clean(strings.ReplaceAll(strings.ToLower(path), "\\", "/"))
	if nonGame(filepath.Base(path)) {
		return false
	}
	switch filepath.Base(path) {
	case "steam", "steamwebhelper", "steam-runtime-launcher-service", "lutris", "heroic", "gamescope", "prismlauncher", "minigalaxy",
		"steam-native", "steam-runtime", "steamservice", "legendary", "minecraft-launcher", "multimc",
		"polymc", "atlauncher", "gdlauncher", "modrinth-app", "feral-interactive", "itch", "cs2", "dota2", "aces",
		"minecraft.exe", "multimc.exe", "tlauncher.exe", "polymc.exe", "atlauncher.exe", "gdlauncher.exe",
		"modrinth app.exe", "lunar client.exe", "badlion client.exe", "curseforge.exe", "overwolflauncher.exe",
		"robloxplayerinstaller.exe", "robloxstudio.exe", "robloxstudiobeta.exe", "bloxstrap.exe", "playnite.exe",
		"wargaminggamecenter.exe", "wargaming.net game center.exe", "wgc_renderer.exe", "wgc_agent.exe",
		"lesta game center.exe", "lgc_agent.exe", "mygamesgamecenter.exe", "vkplaycloud.exe",
		"gaijin.net agent.exe", "gjagent.exe", "aces.exe", "enlisted.exe", "crossout.exe", "4game.exe",
		"4game-service.exe", "gamecentermailru.exe", "gameloop.exe", "ealauncher.exe", "ealocalhostsvc.exe",
		"eaconnect_microsoft.exe", "originclientservice.exe", "uplay.exe", "ubisoftconnectwebcore.exe",
		"ubisoftgamelauncher64.exe", "bethesdanetlauncher.exe", "galaxyclient helper (renderer).exe",
		"battle.net launcher.exe", "battlenet.exe", "wowclassic.exe", "diablo iv.exe", "hearthstone.exe",
		"riotclientcrashhandler.exe", "leagueclientuxrender.exe", "league of legends.exe", "r5apex.exe",
		"destiny2.exe", "rustclient.exe", "pathofexile.exe", "pathofexile_x64.exe", "warframe.exe",
		"rockstargameslauncherpatcher.exe", "playgtav.exe", "easyanticheat.exe", "beservice.exe",
		"tanki.exe", "korabli.exe", "worldoftanks.exe", "worldofwarships.exe", "tanksblitz.exe", "wotblitz.exe",
		"lgc.exe", "lgc_api.exe", "lgc_renderer.exe", "lesta_game_center.exe", "lestagamecenter.exe", "wgc.exe", "wgc_api.exe",
		"vkplay.exe", "vkplaygamecenter.exe", "gamecenter.exe", "gamecenter64.exe", "gc_browser.exe",
		"heroic.exe", "playnite.desktopapp.exe", "playnite.fullscreenapp.exe", "prismlauncher.exe",
		"rockstargameslauncher.exe", "easyanticheat_eos.exe",
		"eaanticheat.gameservice.exe", "epicgameslauncherservice.exe", "galaxyclientservice.exe",
		"steam.exe", "steamservice.exe", "steamwebhelper.exe", "steamclient.exe", "cs2.exe", "dota2.exe",
		"epicgameslauncher.exe", "epicwebhelper.exe", "epiconlineservices.exe", "fortniteclient-win64-shipping.exe",
		"galaxyclient.exe", "galaxyclient helper.exe", "galaxycommunication.exe",
		"battle.net.exe", "battle.net helper.exe", "blizzardbrowser.exe", "wow.exe", "overwatch.exe",
		"riotclientservices.exe", "riotclientux.exe", "riotclientuxrender.exe", "leagueclient.exe", "leagueclientux.exe",
		"valorant.exe", "valorant-win64-shipping.exe", "minecraftlauncher.exe", "minecraft.windows.exe",
		"robloxplayerbeta.exe", "robloxplayerlauncher.exe", "rockstarservice.exe", "socialclubhelper.exe",
		"gta5.exe", "gta5_enhanced.exe", "rdr2.exe", "fivem.exe", "ragemp_v.exe", "ragemp.exe",
		"eadesktop.exe", "eabackgroundservice.exe", "eacefsubprocess.exe", "origin.exe", "originwebhelperservice.exe",
		"ubisoftconnect.exe", "upc.exe", "uplaywebcore.exe", "ubisoftgamelauncher.exe",
		"gamingservices.exe", "gamingservicesnet.exe", "xboxpcapp.exe", "xboxapp.exe",
		"hoyoplay.exe", "genshinimpact.exe", "starrail.exe", "zenlesszonezero.exe",
		"bsglauncher.exe", "escapefromtarkov.exe", "tslgame.exe", "faceit.exe", "faceitclient.exe",
		"warframe.x64.exe", "mygames.exe", "gamelauncher.exe":
		return true
	}
	for _, dir := range []string{
		"steamapps", "steam games", "epic games", "epicgames", "gog games", "gog galaxy",
		"xboxgames", "riot games", "battle.net", "blizzard entertainment", "rockstar games",
		"wargaming.net gamecenter", "wargaming.net game center", "worldoftanks", "worldoftanks_ru",
		"lesta gamecenter", "war thunder", "warthunder", "gaijin", "gaijin.net", "4game", "battlestate games",
		"ubisoft connect", "gog galaxy games", "hoyoverse",
		"minecraft launcher", ".tlauncher", ".lunarclient", "multimc", "prismlauncher", "playnite",
		"ubisoft game launcher", "ea games", "ea desktop", "origin games", "lesta", "lesta games",
		"lesta game center", "wargaming.net", "world_of_tanks", "world_of_tanks_ru", "mir_tankov",
		"games", "игры", "my.games", "gamesmailru", "vk play", "vkplay", "vk play game center", "korabli", "roblox", ".minecraft", "hoyoplay",
	} {
		if strings.Contains(path, string(filepath.Separator)+dir+string(filepath.Separator)) {
			return true
		}
	}
	return strings.HasSuffix(path, "-win64-shipping.exe") || strings.HasSuffix(path, "-win32-shipping.exe")
}

// Independently installed games often have a custom executable name. Restrict
// detection to the executable's own directory, never a parent or a network share.
var gameCache struct {
	sync.Mutex
	paths map[string]bool
	until time.Time
}

func gameExecutable(path string) bool {
	if gameImage(path) {
		return true
	}
	if !filepath.IsAbs(path) || strings.HasPrefix(path, "\\\\") || strings.HasPrefix(path, "//") {
		return false
	}
	dir := filepath.Dir(path)
	// Linux system directories can contain SDKs for many unrelated applications.
	if dir == "/bin" || dir == "/usr/bin" || dir == "/usr/local/bin" || nonGame(strings.ToLower(filepath.Base(path))) {
		return false
	}
	gameCache.Lock()
	if time.Now().After(gameCache.until) || len(gameCache.paths) > 4096 {
		gameCache.paths = make(map[string]bool)
		gameCache.until = time.Now().Add(30 * time.Second)
	}
	found, ok := gameCache.paths[path]
	gameCache.Unlock()
	if ok {
		return found
	}
	for _, file := range []string{"steam_api64.dll", "steam_api.dll", "libsteam_api.so", "EOSSDK-Win64-Shipping.dll", "steam_appid.txt"} {
		if info, err := os.Stat(filepath.Join(dir, file)); err == nil && info.Mode().IsRegular() {
			found = true
			break
		}
	}
	gameCache.Lock()
	gameCache.paths[path] = found
	gameCache.Unlock()
	return found
}
