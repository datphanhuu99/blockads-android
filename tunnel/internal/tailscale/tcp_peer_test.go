package tailscale

import (
	"context"
	"io"
	"net"
	"net/http/httptest"
	"net/netip"
	"testing"
	"time"

	"tailscale.com/envknob"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/logtail"
	"tailscale.com/net/netns"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
)

func TestDialPeerWithPartialStatus(t *testing.T) {
	envknob.SetNoLogsNoSupport()
	logtail.Disable()
	netns.SetEnabled(false)
	t.Cleanup(func() { netns.SetEnabled(true) })
	control := &testcontrol.Server{DERPMap: integration.RunDERPAndSTUN(t, logger.Discard, "127.0.0.1"), Logf: t.Logf}
	control.HTTPTestServer = httptest.NewUnstartedServer(control)
	control.HTTPTestServer.Start()
	t.Cleanup(control.HTTPTestServer.Close)
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	start := func(name string) (*tsnet.Server, *ipnstate.Status) {
		s := &tsnet.Server{Dir: t.TempDir(), Hostname: name, ControlURL: control.HTTPTestServer.URL,
			Store: new(mem.Store), Ephemeral: true, Logf: logger.Discard, UserLogf: logger.Discard}
		t.Cleanup(func() { s.Close() })
		status, err := s.Up(ctx)
		if err != nil {
			t.Fatal(err)
		}
		return s, status
	}
	peer, peerStatus := start("ssh-peer")
	ln, err := peer.Listen("tcp", ":2222")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); io.WriteString(c, "SSH-2.0-peer\r\n") }()
		}
	}()
	client, _ := start("client")
	// No accept-routes flag is needed for a peer's own IPv4 or IPv6 address.
	m := NewManager(&State{}, nil)
	m.server = client
	for _, ip := range peerStatus.TailscaleIPs {
		t.Run(ip.String(), func(t *testing.T) {
			for !client.Sys().Dialer.Get().UseNetstackForIP(ip) {
				select {
				case <-ctx.Done():
					t.Fatal("live peer route not loaded")
				case <-time.After(20 * time.Millisecond):
				}
			}
			// Status may omit AllowedIPs even though the engine has a usable route.
			m.updateStatus(&ipnstate.Status{BackendState: "Running", Peer: map[key.NodePublic]*ipnstate.PeerStatus{
				peerStatus.Self.PublicKey: {TailscaleIPs: peerStatus.TailscaleIPs},
			}})
			conn, err := m.Dial(ctx, "tcp", net.JoinHostPort(ip.String(), "2222"))
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
			banner, err := io.ReadAll(conn)
			if err != nil || string(banner) != "SSH-2.0-peer\r\n" {
				t.Fatalf("banner %q: %v", banner, err)
			}
		})
	}
	if _, err := m.Dial(ctx, "tcp", net.JoinHostPort(netip.MustParseAddr("100.127.255.254").String(), "2222")); err == nil {
		t.Fatal("unknown peer dial did not fail closed")
	}
}
