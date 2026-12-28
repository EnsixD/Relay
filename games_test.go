package main

import "testing"

func TestGameImage(t *testing.T) {
	for path, want := range map[string]bool{
		"/home/me/.steam/steam/steamapps/common/Test/bin": true,
		"/usr/bin/steam": true, "SteamWebHelper.exe": true, "VKPlay.exe": true, "GameCenter.exe": true,
		"Korabli.exe": true, "lgc_api.exe": true, "TanksBlitz.exe": true, "LGC.exe": true,
		"/usr/bin/steam-notes": false, "/opt/SteamTools/other": false,
		"C:\\Lesta\\lgc.exe": true, "D:\\custom\\TANKI.EXE": true,
		"D:\\SteamLibrary\\steamapps\\common\\App\\custom.exe": true,
		"C:\\Program Files\\Epic Games\\Launcher\\helper.exe":  true,
		"D:\\GamesBackup\\chrome.exe":                          false, "C:\\Tools\\steamtools.exe": false,
		"C:\\Programs\\Discord\\Discord.exe": false,
		"D:\\Games\\chrome.exe":              false, "C:\\Games\\tools\\Discord.exe": false,
		"C:\\Custom\\WargamingGameCenter.exe": true, "C:\\Tools\\EAlauncher.exe": true,
		"/opt/war thunder/linux64/aces": true, "/opt/gamecenter/readme": false,
		"/usr/bin/java": false, "/usr/local/bin/launcher.exe": false,
	} {
		if gameImage(path) != want {
			t.Errorf("wrong detection: %s", path)
		}
	}
}

func TestManagedRoutingReload(t *testing.T) {
	old := cfg
	defer func() { cfg = old; updatedRoutes.Store(nil) }()
	cfg = options{Port: 4321, Final: "proxy", GameBypass: true}
	if !updateRoutes([]byte("{\"port\":4321,\"gameBypass\":true,\"final\":\"direct\",\"pac\":\"test\",\"rules\":[{\"action\":\"proxy\",\"suffix\":[\"test.com\"]}]}")) {
		t.Fatal("reload rejected")
	}
	if route("other.com") != "direct" || route("A.Test.com.") != "proxy" || route("api.ipify.org") != "direct" {
		t.Fatal("wrong policy")
	}
	if updateRoutes([]byte("{}")) || route("other.com") != "direct" {
		t.Fatal("invalid update replaced policy")
	}
}
