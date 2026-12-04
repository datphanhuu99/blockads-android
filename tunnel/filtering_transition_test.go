package tunnel

import (
	"testing"

	"github.com/miekg/dns"
)

type disablingDomainChecker struct {
	fakeChecker
	engine *Engine
}

func (c *disablingDomainChecker) HasCustomRule(string) int {
	c.engine.SetFilteringEnabled(false)
	return 1
}

type disablingFirewall struct{ engine *Engine }

func (f *disablingFirewall) ShouldBlock(string) bool {
	f.engine.SetFilteringEnabled(false)
	return true
}

func TestFilteringDisableDuringTailnetPolicyDoesNotLeak(t *testing.T) {
	for _, path := range []string{"tun", "socket"} {
		for _, policy := range []string{"custom", "firewall"} {
			t.Run(path+"/"+policy, func(t *testing.T) {
				up := startUpstream(t, defaultUpstream)
				h := newTunHarness(t, up.addr)
				e := h.e
				e.ConfigureTailscale("", "https://controlplane.tailscale.com", "")
				e.SetAppResolver(&fakeAppResolver{name: "com.test"})
				if policy == "custom" {
					e.SetDomainChecker(&disablingDomainChecker{engine: e})
				} else {
					e.SetFirewallChecker(&disablingFirewall{engine: e})
				}
				var reply *dns.Msg
				if path == "tun" {
					e.handleDNSQuery(queryInfo(t, "peer.ts.net", dns.TypeA))
					reply = h.mustRead(t)
				} else {
					w := &fakeWriter{remote: udpClient(40000)}
					e.ServeDNS(w, msgFor("peer.ts.net", dns.TypeA))
					reply = w.msg
				}
				if reply == nil || reply.Rcode != dns.RcodeServerFailure {
					t.Fatalf("tailnet split bypassed after disabling: %v", reply)
				}
				if up.count.Load() != 0 || e.blockedQueries.Load() != 0 {
					t.Fatal("private DNS leaked or was counted blocked")
				}
			})
		}
	}
}
