package tunnel

import (
	"testing"

	"github.com/miekg/dns"
)

func TestFilteringToggleDNS(t *testing.T) {
	for _, path := range []string{"tun", "socket"} {
		for _, policy := range []string{"custom", "trie", "firewall", "ruleset", "resolvedIP", "upstream"} {
			t.Run(path+"/"+policy, func(t *testing.T) {
				response := "A 192.0.2.9"
				if policy == "upstream" {
					response = "A 0.0.0.0"
				}
				up := startUpstream(t, answerWith(response))
				h := newTunHarness(t, up.addr)
				e := h.e
				e.SetBlockResponseType("NXDOMAIN")
				e.SetAppResolver(&fakeAppResolver{name: "com.test"})
				switch policy {
				case "custom":
					e.SetDomainChecker(&fakeChecker{custom: map[string]int{"ads.example": 1}})
				case "trie":
					trie, bloom := compileTrie(t, "ads", "ads.example")
					e.SetTries(trie, "", bloom, "")
				case "firewall":
					e.SetFirewallChecker(&fakeFirewall{block: map[string]bool{"com.test": true}})
				case "ruleset":
					_, _ = e.SetRulesetConfig("[filter_local]\nHOST,ads.example,REJECT\n")
				case "resolvedIP":
					_, _ = e.SetRulesetConfig("[filter_local]\nIP-CIDR,192.0.2.0/24,REJECT\n")
				}
				query := func() *dns.Msg {
					if path == "tun" {
						e.handleDNSQuery(queryInfo(t, "ads.example", dns.TypeA))
						return h.mustRead(t)
					}
					w := &fakeWriter{remote: udpClient(40000)}
					e.ServeDNS(w, msgFor("ads.example", dns.TypeA))
					return w.msg
				}
				if !e.IsFilteringEnabled() {
					t.Fatal("filtering must default on")
				}
				query()
				before := e.blockedQueries.Load()
				if before != 1 {
					t.Fatalf("enabled blocks=%d, want 1", before)
				}
				e.SetFilteringEnabled(false)
				reply := query()
				if reply == nil || reply.Rcode != dns.RcodeSuccess || len(reply.Answer) != 1 {
					t.Fatalf("disabled reply: %v", reply)
				}
				if e.blockedQueries.Load() != before {
					t.Fatal("disabled query counted as blocked")
				}
				logs := h.log.all()
				if len(logs) == 0 || logs[len(logs)-1].blocked {
					t.Fatalf("disabled log marked blocked: %v", logs)
				}
				e.SetFilteringEnabled(true)
				query()
				if e.blockedQueries.Load() != before+1 {
					t.Fatal("reenabling did not restore rules")
				}
			})
		}
	}
}

func TestFilteringOffPreservesMagicDNSSplit(t *testing.T) {
	up := startUpstream(t, defaultUpstream)
	h := newTunHarness(t, up.addr)
	h.e.ConfigureTailscale("", "https://controlplane.tailscale.com", "")
	h.e.SetDomainChecker(&fakeChecker{custom: map[string]int{"peer.ts.net": 1}})
	h.e.SetFilteringEnabled(false)
	for _, path := range []string{"tun", "socket"} {
		var reply *dns.Msg
		if path == "tun" {
			h.e.handleDNSQuery(queryInfo(t, "peer.ts.net", dns.TypeAAAA))
			reply = h.mustRead(t)
		} else {
			w := &fakeWriter{remote: udpClient(40000)}
			h.e.ServeDNS(w, msgFor("peer.ts.net", dns.TypeAAAA))
			reply = w.msg
		}
		if reply == nil || reply.Rcode != dns.RcodeServerFailure {
			t.Fatalf("%s: split bypassed: %v", path, reply)
		}
	}
	if up.count.Load() != 0 || h.e.blockedQueries.Load() != 0 {
		t.Fatal("MagicDNS leaked or was counted blocked")
	}
}

func TestFilteringOffDomainAndDoH(t *testing.T) {
	e := NewEngine()
	e.SetDomainChecker(&fakeChecker{custom: map[string]int{"ads.example": 1}})
	e.SetDoHBlocklist("dns.google")
	if !e.IsDomainBlocked("ads.example") || !e.IsDoHBlockingEnabled() {
		t.Fatal("baseline rule inactive")
	}
	e.SetFilteringEnabled(false)
	if e.IsDomainBlocked("ads.example") || e.IsDoHBlockingEnabled() || e.isDoHDomain("dns.google") {
		t.Fatal("filtering stayed active")
	}
	e.SetFilteringEnabled(true)
	if !e.IsDomainBlocked("ads.example") || !e.IsDoHBlockingEnabled() {
		t.Fatal("rules lost after toggle")
	}
}
