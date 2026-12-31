//go:build amd64 || arm64

package main

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"io"
	"net"
	"net/http"
	"net/netip"
	"time"
	"unsafe"

	"golang.org/x/sys/unix"
)

func init() { redirectedTCP = handleRedirect }

// REDIRECT preserves the original destination in conntrack. Never substitute
// an untrusted Host or SNI for that address, even for direct connections.
func originalDestination(c *net.TCPConn) netip.AddrPort {
	raw, err := c.SyscallConn()
	if err != nil {
		return netip.AddrPort{}
	}
	level := unix.SOL_IP
	if c.LocalAddr().(*net.TCPAddr).IP.To4() == nil {
		level = unix.SOL_IPV6
	}
	var dst netip.AddrPort
	raw.Control(func(fd uintptr) {
		var addr [unix.SizeofSockaddrInet6]byte
		n := uint32(len(addr))
		_, _, errno := unix.Syscall6(unix.SYS_GETSOCKOPT, fd, uintptr(level), unix.SO_ORIGINAL_DST,
			uintptr(unsafe.Pointer(&addr[0])), uintptr(unsafe.Pointer(&n)), 0)
		if errno != 0 {
			return
		}
		port := binary.BigEndian.Uint16(addr[2:4])
		switch binary.NativeEndian.Uint16(addr[:2]) {
		case unix.AF_INET:
			dst = netip.AddrPortFrom(netip.AddrFrom4([4]byte(addr[4:8])), port)
		case unix.AF_INET6:
			dst = netip.AddrPortFrom(netip.AddrFrom16([16]byte(addr[8:24])), port)
		}
	})
	return dst
}

// Inspect only enough of the first web request to apply domain exclusions.
// The original bytes, including any read-ahead, are replayed unchanged.
func webHost(c net.Conn) (string, io.Reader) {
	c.SetReadDeadline(time.Now().Add(2 * time.Second))
	defer c.SetReadDeadline(time.Time{})
	var prefix bytes.Buffer
	br := bufio.NewReader(io.TeeReader(io.LimitReader(c, 65536), &prefix))
	var host string
	if first, err := br.Peek(1); err == nil {
		if first[0] == 0x16 {
			if header, err := br.Peek(5); err == nil {
				if n := int(binary.BigEndian.Uint16(header[3:])); n <= 16384 {
					if record, err := readN(br, 5+n); err == nil {
						host = extractClientHelloSNI(record)
					}
				}
			}
		} else if first[0] >= 'A' && first[0] <= 'Z' {
			if req, err := http.ReadRequest(br); err == nil {
				host = req.Host
				if h, _, err := net.SplitHostPort(host); err == nil {
					host = h
				}
			}
		}
	}
	return host, io.MultiReader(&prefix, c)
}

func handleRedirect(c net.Conn) bool {
	dst := originalDestination(c.(*net.TCPConn))
	if !dst.IsValid() || dst.Addr().IsLoopback() {
		return false // ordinary HTTP proxy or SOCKS handshake
	}
	ip, port := dst.Addr().String(), int(dst.Port())
	action := route(ip)
	var reader io.Reader = c
	if isMetaAddr(dst.Addr()) {
		action = "proxy"
	} else if cfg.GameBypass && linuxGame(c.RemoteAddr().(*net.TCPAddr).AddrPort(), dst) {
		action = "direct"
	} else if port == 80 || port == 443 || port == 8080 || port == 8443 {
		name, replay := webHost(c)
		reader = replay
		if name != "" {
			if isMetaHost(name) {
				action = "proxy"
			} else if route(name) == "direct" {
				action = "direct"
			}
		}
	}
	peer, in := dialRoute(ip, port, action)
	if peer != nil {
		defer peer.Close()
		c.SetDeadline(time.Time{})
		peer.SetDeadline(time.Time{})
		bridge(c, reader, peer, in)
	}
	return true
}
