// meta.go
// Go / Relay shared core / Windows, Linux, Android
package main

import (
	"net/netip"
	"strings"
)

// Verified RIR-allocated Meta Platforms IP blocks (AS32934, AS54115, AS63293).
var metaPrefixes = []netip.Prefix{
	// IPv4 (25 collapsed prefixes)
	netip.MustParsePrefix("31.13.24.0/21"),
	netip.MustParsePrefix("31.13.64.0/18"),
	netip.MustParsePrefix("45.64.40.0/22"),
	netip.MustParsePrefix("57.141.0.0/16"),
	netip.MustParsePrefix("57.142.0.0/15"),
	netip.MustParsePrefix("57.144.0.0/14"),
	netip.MustParsePrefix("57.148.0.0/15"),
	netip.MustParsePrefix("66.220.144.0/20"),
	netip.MustParsePrefix("69.63.176.0/20"),
	netip.MustParsePrefix("69.171.224.0/19"),
	netip.MustParsePrefix("74.119.76.0/22"),
	netip.MustParsePrefix("102.132.96.0/19"),
	netip.MustParsePrefix("102.221.188.0/22"),
	netip.MustParsePrefix("103.4.96.0/22"),
	netip.MustParsePrefix("129.134.0.0/16"),
	netip.MustParsePrefix("157.240.0.0/16"),
	netip.MustParsePrefix("163.70.128.0/17"),
	netip.MustParsePrefix("163.77.128.0/17"),
	netip.MustParsePrefix("163.114.128.0/20"),
	netip.MustParsePrefix("173.252.64.0/18"),
	netip.MustParsePrefix("179.60.192.0/22"),
	netip.MustParsePrefix("185.60.216.0/22"),
	netip.MustParsePrefix("185.89.216.0/22"),
	netip.MustParsePrefix("199.201.64.0/22"),
	netip.MustParsePrefix("204.15.20.0/22"),
	// IPv6 (4 collapsed prefixes)
	netip.MustParsePrefix("2620:0:1c00::/40"),
	netip.MustParsePrefix("2620:10d:c090::/44"),
	netip.MustParsePrefix("2a03:2880::/29"),
	netip.MustParsePrefix("2c0f:ef78::/32"),
}

var metaDomainSuffixes = map[string]bool{
	"facebook.com":   true,
	"messenger.com":  true,
	"fbcdn.net":      true,
	"fbsbx.com":      true,
	"fb.com":         true,
	"fb.me":          true,
	"facebook.net":   true,
	"meta.com":       true,
	"m.me":           true,
	"tfbnw.net":      true,
	"workplace.com":  true,
	"accountkit.com": true,
}

func isMetaAddr(addr netip.Addr) bool {
	if !addr.IsValid() {
		return false
	}
	ip := addr.Unmap()
	for _, p := range metaPrefixes {
		if p.Contains(ip) {
			return true
		}
	}
	return false
}

func isMetaHost(host string) bool {
	host = strings.TrimSuffix(domainDots.Replace(strings.ToLower(strings.TrimSpace(host))), ".")
	if len(host) > 2 && host[0] == '[' && host[len(host)-1] == ']' && strings.Contains(host, ":") {
		host = host[1 : len(host)-1]
	}
	if host == "" {
		return false
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return isMetaAddr(ip)
	}
	for name := host; name != ""; {
		if metaDomainSuffixes[name] {
			return true
		}
		dot := strings.IndexByte(name, '.')
		if dot < 0 {
			break
		}
		name = name[dot+1:]
	}
	return false
}
