package main

import (
	"net"
	"os"
	"testing"
)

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
	remote := peer.RemoteAddr().(*net.TCPAddr)
	got := clientPID(remote, peer.LocalAddr().(*net.TCPAddr).Port)
	if int(got) != os.Getpid() {
		t.Fatalf("socket owner %d, want %d", got, os.Getpid())
	}
	if clientPID(&net.TCPAddr{IP: net.IPv4(127, 0, 0, 2), Port: remote.Port}, peer.LocalAddr().(*net.TCPAddr).Port) != 0 {
		t.Fatal("matched another loopback address")
	}
}
