package main

import (
	"encoding/binary"
	"net"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

func init() { gameClient = windowsGameClient }

func gameImage(path string) bool {
	path = strings.ToLower(filepath.Clean(path))
	switch filepath.Base(path) {
	case "tanki.exe", "worldoftanks.exe", "worldofwarships.exe", "tanksblitz.exe",
		"lgc.exe", "lesta_game_center.exe", "lestagamecenter.exe", "wgc.exe", "wgc_api.exe",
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
		"warframe.x64.exe", "mygames.exe", "gamecenter.exe", "vkplay.exe", "gamelauncher.exe":
		return true
	}
	for _, dir := range []string{
		"steamapps", "steam games", "epic games", "epicgames", "gog games", "gog galaxy",
		"xboxgames", "riot games", "battle.net", "blizzard entertainment", "rockstar games",
		"ubisoft game launcher", "ea games", "ea desktop", "origin games", "lesta", "lesta games",
		"lesta game center", "wargaming.net", "world_of_tanks", "world_of_tanks_ru", "mir_tankov",
		"games", "игры", "my.games", "gamesmailru", "vk play", "roblox", ".minecraft", "hoyoplay",
	} {
		if strings.Contains(path, "\\"+dir+"\\") {
			return true
		}
	}
	return strings.HasSuffix(path, "-win64-shipping.exe") || strings.HasSuffix(path, "-win32-shipping.exe")
}

var tcpTable = windows.NewLazySystemDLL("iphlpapi.dll").NewProc("GetExtendedTcpTable")

// One IPv4 listener on 127.0.0.1. Match the reverse tuple, never just a port.
// Reuse results only for connections in the same short burst.
var owners struct {
	sync.Mutex
	buf      []byte
	bySocket map[uint32]uint32
	stamp    time.Time
}

func clientPID(source, listener int) uint32 {
	owners.Lock()
	defer owners.Unlock()
	key := uint32(source)<<16 | uint32(listener)
	if time.Since(owners.stamp) < 40*time.Millisecond && owners.bySocket[key] != 0 {
		return owners.bySocket[key]
	}
	if owners.buf == nil {
		owners.buf = make([]byte, 65536)
	}
	size := uint32(len(owners.buf))
	for {
		// TCP_TABLE_OWNER_PID_CONNECTIONS = 4, MIB_TCPROW_OWNER_PID = six DWORDs.
		rc, _, _ := tcpTable.Call(uintptr(unsafe.Pointer(&owners.buf[0])), uintptr(unsafe.Pointer(&size)), 0, windows.AF_INET, 4, 0)
		if rc == 0 {
			break
		}
		if rc != uintptr(windows.ERROR_INSUFFICIENT_BUFFER) || size > 16<<20 || size <= uint32(len(owners.buf)) {
			return 0
		}
		owners.buf = make([]byte, size+4096)
		size = uint32(len(owners.buf))
	}
	if owners.bySocket == nil {
		owners.bySocket = make(map[uint32]uint32)
	}
	clear(owners.bySocket)
	rows := owners.buf[4:]
	for n := binary.LittleEndian.Uint32(owners.buf); n > 0 && len(rows) >= 24; n-- {
		if binary.LittleEndian.Uint32(rows) == 5 && rows[4] == 127 && binary.BigEndian.Uint32(rows[12:]) == 0x7f000001 {
			pair := uint32(binary.BigEndian.Uint16(rows[8:]))<<16 | uint32(binary.BigEndian.Uint16(rows[16:]))
			owners.bySocket[pair] = binary.LittleEndian.Uint32(rows[20:])
		}
		rows = rows[24:]
	}
	owners.stamp = time.Now()
	return owners.bySocket[key]
}

func windowsGameClient(c net.Conn) bool {
	local, ok := c.LocalAddr().(*net.TCPAddr)
	remote, ok2 := c.RemoteAddr().(*net.TCPAddr)
	if !ok || !ok2 || !remote.IP.IsLoopback() {
		return false
	}
	pid := clientPID(remote.Port, local.Port)
	if pid == 0 {
		return false
	}
	h, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
	if err != nil {
		return false
	}
	defer windows.CloseHandle(h)
	buf := make([]uint16, 1024)
	size := uint32(len(buf))
	return windows.QueryFullProcessImageName(h, 0, &buf[0], &size) == nil && gameImage(windows.UTF16ToString(buf[:size]))
}
