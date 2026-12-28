//go:build amd64 || arm64

package main

import (
	"net/netip"
	"strings"
	"testing"
)

func TestProcInode(t *testing.T) {
	src := netip.MustParseAddrPort("127.0.0.1:49152")
	dst := netip.MustParseAddrPort("127.0.0.1:8080")
	table := "0: 0200007F:C000 0100007F:1F90 01 0 0 0 1000 0 1\n" +
		"1: 0100007F:C000 0100007F:1F90 01 0 0 0 1010 0 2\n" +
		"2: 0100007F:C000 0100007F:1F90 06 0 0 0 1000 0 3\n" +
		"3: 0100007F:C000 0100007F:1F90 01 0 0 0 1000 0 4\n"
	if got := procInode(strings.NewReader(table), src, dst, 1000); got != 4 {
		t.Fatalf("wrong socket %d", got)
	}
	if got := procAddress(netip.MustParseAddrPort("[::1]:8080")); got != "00000000000000000000000001000000:1F90" {
		t.Fatalf("unexpected IPv6 entry %q", got)
	}
}
