package tailscale

import (
	"encoding/json"
	"net"
	"net/netip"
	"strings"
	"tailscale.com/ipn/ipnstate"
	"testing"
)

func TestOfficialRouting(t *testing.T) {
	m := NewManager(&State{}, nil)
	m.routes = []netip.Prefix{netip.MustParsePrefix("192.168.7.0/24"), netip.MustParsePrefix("0.0.0.0/0"), netip.MustParsePrefix("::/0")}
	for _, tc := range []struct {
		ip   string
		want bool
	}{
		{"100.64.0.1", true}, {"100.127.255.255", true}, {"100.128.0.1", false},
		{"100.64.100.1", true}, {"100.64.100.2", true}, {"198.18.0.1", false}, {"198.18.0.2", false},
		{"fd7a:115c:a1e0::1", true}, {"192.168.7.3", true}, {"8.8.8.8", false}, {"2001:4860::8888", false},
	} {
		if got := m.MatchIP(net.ParseIP(tc.ip)); got != tc.want {
			t.Errorf("%s got %v", tc.ip, got)
		}
	}
}

func TestOfficialDNSClassification(t *testing.T) {
	m := NewManager(&State{}, nil)
	for _, tc := range []struct {
		name string
		want bool
	}{
		{"NAS.", true}, {"nas.tail123.ts.net.", true}, {"UNKNOWN.TS.NET", true}, {"example.org.", false}, {"evilts.net.", false}, {"ts.net.evil.org", false},
	} {
		if got := m.HandlesDNS(tc.name); got != tc.want {
			t.Errorf("%s got %v", tc.name, got)
		}
	}
}

func TestDNSNameExpansion(t *testing.T) {
	for _, tc := range []struct{ name, suffix, want string }{
		{"NAS.", "tail123.ts.net", "nas.tail123.ts.net."},
		{"nas.tail123.ts.net.", "tail123.ts.net", "nas.tail123.ts.net."},
		{"unknown.ts.net.", "tail123.ts.net", ""},
		{"nas.", "", ""},
	} {
		if got := tailnetDNSName(tc.name, tc.suffix); got != tc.want {
			t.Errorf("%s => %s, want %s", tc.name, got, tc.want)
		}
	}
}
func TestStateOmitsAuthAndLegacyKeys(t *testing.T) {
	m := NewManager(&State{AuthKey: "one-time", NodeKeyHex: "legacy"}, nil)
	if got := m.GetStateJSON(); strings.Contains(got, "one-time") || strings.Contains(got, "legacy") {
		t.Fatal("credentials in state", got)
	}
	if err := m.StartSession("test"); err == nil {
		t.Fatal("started without socket protection")
	}
}

func TestSubnetStateSurvivesDisconnectAndRestart(t *testing.T) {
	m := NewManager(&State{}, nil)
	m.routes = []netip.Prefix{netip.MustParsePrefix("192.168.7.0/24")}
	m.updateStatus(&ipnstate.Status{BackendState: "Stopped"})
	if !m.MatchIP(net.ParseIP("192.168.7.8")) {
		t.Fatal("disconnected subnet fell back to direct")
	}
	st := &State{}
	if err := json.Unmarshal([]byte(m.GetStateJSON()), st); err != nil {
		t.Fatal(err)
	}
	restored := NewManager(st, nil)
	if !restored.MatchIP(net.ParseIP("192.168.7.8")) {
		t.Fatal("restarted subnet fell back to direct")
	}
}

func TestCustomMagicDNSSuffix(t *testing.T) {
	m := NewManager(&State{}, nil)
	m.dnsSuffix = "tailnet.example.com"
	if !m.HandlesDNS("NAS.TAILNET.EXAMPLE.COM.") {
		t.Fatal("custom MagicDNS name would leak to public DNS")
	}
	if m.HandlesDNS("example.com") {
		t.Fatal("public DNS captured")
	}
}

func TestCustomSuffixSurvivesDisconnectAndRestart(t *testing.T) {
	m := NewManager(&State{}, nil)
	m.dnsSuffix = "tailnet.example.com"
	m.updateStatus(&ipnstate.Status{BackendState: "Stopped"})
	if !m.HandlesDNS("nas.tailnet.example.com") {
		t.Fatal("disconnected custom suffix fell through")
	}
	st := &State{}
	if err := json.Unmarshal([]byte(m.GetStateJSON()), st); err != nil {
		t.Fatal(err)
	}
	if !NewManager(st, nil).HandlesDNS("nas.tailnet.example.com") {
		t.Fatal("restarted custom suffix fell through")
	}
}
