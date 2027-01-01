package main

import (
	"encoding/json"
	"os/exec"
	"strings"
	"testing"
)

func TestSharedProfile(t *testing.T) {
	policy := options{GeoProfile: true, Final: "proxy", PAC: "/*relay-geo*/"}
	policy.prepareRoutes()
	cases := map[string]string{
		"2.16.20.0": "direct", "2.16.21.255": "direct", "77.88.8.8": "direct",
		"2001:470:5:5c::1": "direct", "2001:470:5:5c:ffff:ffff:ffff:ffff": "direct",
		"::ffff:77.88.8.8": "direct", "fd01::1": "direct", "192.168.10.2": "direct",
		"cdn.1440.space": "direct", "kp-config-smart-tv.akamaized.net": "direct",
		"epicgames-download1-12.file.myqcloud.com": "direct",
		"sub.kp-config-smart-tv.akamaized.net":     "proxy", "1440.space.example": "proxy",
		"1.1.1.1": "proxy", "2606:4700:4700::1111": "proxy", "chatgpt.com": "proxy",
		"www.facebook.com": "proxy", "57.144.244.1": "proxy",
	}
	for host, want := range cases {
		if result := policy.route(host); result != want {
			t.Errorf("%s: %s, expected %s", host, result, want)
		}
	}
	if strings.Contains(policy.PAC, "/*relay-geo*/") || !strings.Contains(policy.PAC, "if(relayDirect(host))") {
		t.Fatal("missing GeoIP PAC")
	}
	// Android's native transport receives only requests already classified as proxy.
	transport := options{Final: "proxy"}
	if transport.route("77.88.8.8") != "proxy" {
		t.Fatal("reclassified transport")
	}
	if node, err := exec.LookPath("node"); err == nil {
		data, _ := json.Marshal(cases)
		cmd := exec.Command(node, "-")
		cmd.Stdin = strings.NewReader(geoPAC() + "\nvar tests=" + string(data) +
			"; for (var host in tests) if(relayDirect(host)!=(tests[host]==='direct')) throw Error(host);")
		if out, err := cmd.CombinedOutput(); err != nil {
			if len(out) > 500 {
				out = out[len(out)-500:]
			}
			t.Fatalf("PAC: %v %s", err, out)
		}
	}
}
