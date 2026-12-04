package tunnel

import (
	"net"
	"testing"

	"github.com/miekg/dns"
)

func TestTailnetDNSPolicyBeforeSplit(t *testing.T) {
	for _, path := range []string{"tun", "udp", "tcp"} {
		for _, connectedBackend := range []bool{false, true} {
			for _, policy := range []string{"none", "firewall", "block", "allow"} {
				t.Run(path+"/"+map[bool]string{false: "disabled", true: "disconnected"}[connectedBackend]+"/"+policy, func(t *testing.T) {
					up := startUpstream(t, defaultUpstream)
					h := newTunHarness(t, up.addr)
					e := h.e
					if connectedBackend {
						e.ConfigureTailscale("", "https://controlplane.tailscale.com", "")
					}
					e.SetPreferredIPType("ipv4")
					e.SetBlockResponseType("NXDOMAIN")
					e.SetAppResolver(&fakeAppResolver{name: "com.test"})
					switch policy {
					case "firewall":
						e.SetFirewallChecker(&fakeFirewall{block: map[string]bool{"com.test": true}})
					case "block":
						e.SetDomainChecker(&fakeChecker{custom: map[string]int{"peer.ts.net": 1}})
					case "allow":
						e.SetDomainChecker(&fakeChecker{custom: map[string]int{"peer.ts.net": 0}})
					}
					var reply *dns.Msg
					if path == "tun" {
						e.handleDNSQuery(queryInfo(t, "peer.ts.net", dns.TypeA))
						reply = h.mustRead(t)
					} else {
						var remote net.Addr = udpClient(40000)
						if path == "tcp" {
							remote = &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 40000}
						}
						w := &fakeWriter{remote: remote}
						e.ServeDNS(w, msgFor("peer.ts.net", dns.TypeA))
						reply = w.msg
					}
					wantCode, wantUpstream := dns.RcodeSuccess, int64(1)
					if policy == "firewall" || policy == "block" {
						wantCode, wantUpstream = dns.RcodeNameError, 0
					} else if connectedBackend {
						wantCode, wantUpstream = dns.RcodeServerFailure, 0
					}
					if reply == nil || reply.Rcode != wantCode {
						t.Fatalf("reply=%v, want rcode %d", reply, wantCode)
					}
					if got := up.count.Load(); got != wantUpstream {
						t.Fatalf("public upstream queries=%d, want %d", got, wantUpstream)
					}
					if connectedBackend && policy == "none" {
						// IPv4 preference must not turn disconnected tailnet AAAA into a successful empty reply.
						if path == "tun" {
							e.handleDNSQuery(queryInfo(t, "peer.ts.net", dns.TypeAAAA))
							reply = h.mustRead(t)
						} else {
							w := &fakeWriter{remote: udpClient(40000)}
							e.ServeDNS(w, msgFor("peer.ts.net", dns.TypeAAAA))
							reply = w.msg
						}
						if reply == nil || reply.Rcode != dns.RcodeServerFailure {
							t.Fatalf("AAAA bypassed tailnet split: %v", reply)
						}
						if up.count.Load() != 0 {
							t.Fatal("AAAA leaked to public upstream")
						}
					}
				})
			}
		}
	}
}
