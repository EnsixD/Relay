package main

import (
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

func TestGameImage(t *testing.T) {
	for path, want := range map[string]bool{
		"C:\\Lesta\\lgc.exe": true, "D:\\custom\\TANKI.EXE": true,
		"D:\\SteamLibrary\\steamapps\\common\\App\\custom.exe": true,
		"C:\\Program Files\\Epic Games\\Launcher\\helper.exe":  true,
		"D:\\GamesBackup\\chrome.exe":                          false, "C:\\Tools\\steamtools.exe": false,
		"C:\\Programs\\Discord\\Discord.exe": false,
	} {
		if gameImage(path) != want {
			t.Errorf("wrong detection: %s", path)
		}
	}
}

func TestClientPID(t *testing.T) {
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	c, err := net.Dial("tcp4", l.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	peer, err := l.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	got := clientPID(peer.RemoteAddr().(*net.TCPAddr).Port, peer.LocalAddr().(*net.TCPAddr).Port)
	if int(got) != os.Getpid() {
		t.Fatalf("socket owner %d, want %d", got, os.Getpid())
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

// Test the actual socket-to-image lookup using a renamed copy of this test
// program, not a game installation or a real game server.
func TestGameClientSocket(t *testing.T) {
	if addr := os.Getenv("RELAY_TEST_LOCAL_SOCKET"); addr != "" {
		c, err := net.DialTimeout("tcp4", addr, 3*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(5 * time.Second))
		if _, err := c.Read(make([]byte, 1)); err != nil {
			t.Fatal(err)
		}
		return
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	b, err := os.ReadFile(exe)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(t.TempDir(), "Tanki.exe")
	if err := os.WriteFile(path, b, 0700); err != nil {
		t.Fatal(err)
	}
	l, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	l.SetDeadline(time.Now().Add(5 * time.Second))
	cmd := exec.Command(path, "-test.run=^TestGameClientSocket$")
	cmd.Env = append(os.Environ(), "RELAY_TEST_LOCAL_SOCKET="+l.Addr().String())
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer cmd.Process.Kill()
	peer, err := l.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	if !gameClient(peer) {
		t.Error("game socket not recognized")
	}
	peer.Write([]byte{1})
	if err := cmd.Wait(); err != nil {
		t.Fatal(err)
	}
}
