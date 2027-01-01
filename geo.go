package main

import (
	"bytes"
	_ "embed"
	"encoding/binary"
	"encoding/json"
	"net/netip"
	"sort"
	"strings"
	"sync"
)

// All clients consume this exact file, compiled offline by routing/compile_geo.py.
//
//go:embed routing/routing.bin
var geoIndex []byte

//go:embed routing/pac.js
var geoScript string

type geoProfile struct {
	v4, v6 []byte
	sites  rule
}

var sharedGeo = sync.OnceValue(func() *geoProfile {
	data := geoIndex
	take := func(n int) []byte {
		chunk := data[:n]
		data = data[n:]
		return chunk
	}
	count := func() int { return int(binary.BigEndian.Uint32(take(4))) }
	if string(take(4)) != "RLY1" {
		panic("unknown routing index")
	}
	g := &geoProfile{v4: take(count() * 8), v6: take(count() * 32)}
	for n := count(); n > 0; n-- {
		kind := take(1)[0]
		name := string(take(int(binary.BigEndian.Uint16(take(2)))))
		switch kind {
		case 1:
			g.sites.Regex = append(g.sites.Regex, name)
		case 2:
			g.sites.Suffix = append(g.sites.Suffix, name)
		case 3:
			g.sites.Full = append(g.sites.Full, name)
		default:
			panic("unknown GeoSite rule")
		}
	}
	if len(data) != 0 {
		panic("invalid routing index length")
	}
	g.sites.init()
	return g
})

func (g *geoProfile) direct(host string, ips []netip.Addr) bool {
	for _, ip := range ips {
		addr := ip.Unmap().AsSlice()
		ranges := g.v4
		if len(addr) == 16 {
			ranges = g.v6
		}
		step := 2 * len(addr)
		// Find the first range whose inclusive end is at least this address.
		i := sort.Search(len(ranges)/step, func(i int) bool {
			return bytes.Compare(ranges[i*step+len(addr):(i+1)*step], addr) >= 0
		}) * step
		if i < len(ranges) && bytes.Compare(ranges[i:i+len(addr)], addr) <= 0 {
			return true
		}
	}
	return g.sites.matches(host, nil)
}

// Build PAC from the same immutable tables. JSON encodes the packed ranges
// as base64. Only the local PAC response carries them, never the control pipe.
var geoPAC = sync.OnceValue(func() string {
	g := sharedGeo()
	patterns := make([]string, len(g.sites.patterns))
	for i, p := range g.sites.patterns {
		patterns[i] = p.String()
	}
	table, err := json.Marshal(map[string]any{
		"v4": g.v4, "v6": g.v6, "suffix": g.sites.domains, "exact": g.sites.exact, "patterns": patterns,
	})
	check(err)
	return "var relayIndex=" + string(table) + ";\n" + geoScript + "\n"
})

func (cfg *options) prepareRoutes() {
	for i := range cfg.Rules {
		cfg.Rules[i].init()
	}
	if cfg.GeoProfile && strings.Contains(cfg.PAC, "/*relay-geo*/") {
		cfg.PAC = geoPAC() + strings.Replace(cfg.PAC, "/*relay-geo*/",
			"if(relayDirect(host))return \"DIRECT\";", 1)
	}
}
