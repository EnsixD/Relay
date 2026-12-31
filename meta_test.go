// meta_test.go
// Go / Relay shared core tests / Windows, Linux, Android
package main

import (
	"net/netip"
	"testing"
)

func TestMetaMatching(t *testing.T) {
	shouldMatch := []string{
		"facebook.com",
		"www.facebook.com",
		"edge-chat.facebook.com",
		"chat-e2ee-mini.facebook.com",
		"gateway.facebook.com",
		"www.messenger.com",
		"edge-mqtt.messenger.com",
		"static.xx.fbcdn.net",
		"lookaside.fbsbx.com",
		"fb.com",
		"m.me",
		"meta.com",
		"www.FACEBOOK。com.",
		"31.13.72.36",
		"57.144.244.1",
		"157.240.0.6",
		"163.70.138.35",
		"2a03:2880:f11c:8083:face:b00c:0:25de",
		"[2a03:2880:f11c:8083:face:b00c:0:25de]",
		"2620:0:1cff::1",
	}
	for _, h := range shouldMatch {
		if !isMetaHost(h) {
			t.Errorf("isMetaHost(%q) = false, want true", h)
		}
	}

	shouldNotMatch := []string{
		"",
		"notfacebook.com",
		"facebook.com.example.org",
		"vk.com",
		"ya.ru",
		"steampowered.com",
		"1.1.1.1",
		"8.8.8.8",
		"127.0.0.1",
		"31.13.32.1",
		"57.140.255.255",
		"57.150.0.1",
		"2606:4700:4700::1111",
		"::1",
	}
	for _, h := range shouldNotMatch {
		if isMetaHost(h) {
			t.Errorf("isMetaHost(%q) = true, want false", h)
		}
	}

	// Mapped IPv4-in-IPv6 must also match Meta IPv4 prefixes.
	mapped := netip.MustParseAddr("::ffff:57.144.244.1")
	if !isMetaAddr(mapped) {
		t.Fatal("mapped IPv4 Meta address did not match")
	}
}

func TestMetaAlwaysProxies(t *testing.T) {
	o := options{
		Final:      "proxy",
		GameBypass: true,
		Rules: []rule{
			{Action: "direct", Suffix: []string{"facebook.com", "messenger.com", "fbcdn.net", "vk.com"}},
		},
	}
	o.Rules[0].init()
	for _, h := range []string{"www.facebook.com", "edge-chat.facebook.com", "www.messenger.com", "scontent.fbcdn.net", "57.144.244.1", "2a03:2880::1"} {
		if got := o.route(h); got != "proxy" {
			t.Errorf("route(%q) = %q, want proxy", h, got)
		}
	}
	if got := o.route("vk.com"); got != "direct" {
		t.Errorf("route(vk.com) = %q, want direct", got)
	}
}
