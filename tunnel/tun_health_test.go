package tunnel

import (
	"net"
	"testing"
)

func TestIsPublicIPv6(t *testing.T) {
	cases := map[string]bool{
		"2a03:2880:f00c::2": true,
		"1.1.1.1":           false,
		"::1":               false,
		"fe80::1":           false,
		"fd7a:115c:a1e0::1": false, // tailnet ULA
	}
	for ip, want := range cases {
		if got := isPublicIPv6(net.ParseIP(ip)); got != want {
			t.Errorf("isPublicIPv6(%s)=%v want %v", ip, got, want)
		}
	}
}

func TestTunStatsJSON(t *testing.T) {
	if s := GetTunStats(); s == "" || s[0] != '{' {
		t.Fatalf("GetTunStats() = %q", s)
	}
}
