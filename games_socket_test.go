//go:build windows || (linux && (amd64 || arm64))

package main

import (
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

// Test the actual socket-to-image lookup using a renamed copy of this test program.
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
	for _, tt := range []struct {
		name      string
		sdk, game bool
	}{
		{"browser.exe", true, false}, {"Tanki.exe", false, true},
		{"WargamingGameCenter.exe", false, true}, {"LocalTitle.exe", true, true},
		{"launcher.exe", false, false},
	} {
		t.Run(tt.name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), tt.name)
			if tt.sdk {
				if err := os.WriteFile(filepath.Join(filepath.Dir(path), "steam_api64.dll"), []byte("fixture"), 0600); err != nil {
					t.Fatal(err)
				}
			}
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
			if got := gameClient(peer); got != tt.game {
				t.Errorf("game socket = %v, want %v", got, tt.game)
			}
			peer.Write([]byte{1})
			if err := cmd.Wait(); err != nil {
				t.Fatal(err)
			}
		})
	}
}
