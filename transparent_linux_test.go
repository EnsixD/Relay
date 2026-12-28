//go:build amd64 || arm64

package main

import (
	"bytes"
	"crypto/tls"
	"io"
	"net"
	"testing"
)

func TestWebHostReplaysOriginalBytes(t *testing.T) {
	for _, protocol := range []string{"http", "tls"} {
		client, server := net.Pipe()
		var sent bytes.Buffer
		go func() {
			defer client.Close()
			if protocol == "http" {
				io.WriteString(&recordingConn{client, &sent}, "POST / HTTP/1.1\r\nHost: auth.lesta.games:8080\r\nContent-Length: 4\r\n\r\ntest")
			} else {
				tls.Client(&recordingConn{client, &sent}, &tls.Config{ServerName: "auth.lesta.games"}).Handshake()
			}
		}()
		name, replay := webHost(server)
		if name != "auth.lesta.games" {
			t.Fatalf("%s host %q", protocol, name)
		}
		got := make([]byte, sent.Len())
		if _, err := io.ReadFull(replay, got); err != nil || !bytes.Equal(got, sent.Bytes()) {
			t.Fatalf("%s: request bytes changed", protocol)
		}
		server.Close()
	}
}

type recordingConn struct {
	net.Conn
	out *bytes.Buffer
}

func (c *recordingConn) Write(b []byte) (int, error) {
	c.out.Write(b)
	return c.Conn.Write(b)
}
