package main

import (
	"path/filepath"
	"strings"
)

func gameImage(path string) bool {
	path = filepath.Clean(strings.ReplaceAll(strings.ToLower(path), "\\", "/"))
	switch filepath.Base(path) {
	case "steam", "steamwebhelper", "steam-runtime-launcher-service", "lutris", "heroic", "gamescope", "prismlauncher", "minigalaxy",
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
		"ubisoft game launcher", "ea games", "ea desktop", "origin games", "lesta", "lesta games",
		"lesta game center", "wargaming.net", "world_of_tanks", "world_of_tanks_ru", "mir_tankov",
		"games", "игры", "my.games", "gamesmailru", "vk play", "vkplay", "vk play game center", "korabli", "lesta gamecenter", "roblox", ".minecraft", "hoyoplay",
	} {
		if strings.Contains(path, string(filepath.Separator)+dir+string(filepath.Separator)) {
			return true
		}
	}
	return strings.HasSuffix(path, "-win64-shipping.exe") || strings.HasSuffix(path, "-win32-shipping.exe")
}
