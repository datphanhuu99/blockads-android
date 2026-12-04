package tunnel

import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http/httptest"
	"strconv"
	"testing"
	"time"

	"github.com/nqmgaming/blockads-tunnel/internal/tailscale"
	"tailscale.com/envknob"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/logtail"
	"tailscale.com/net/netns"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/logger"
)

func TestTailnetTCPPeerRelay(t *testing.T) {
	envknob.SetNoLogsNoSupport()
	logtail.Disable()
	netns.SetEnabled(false)
	t.Cleanup(func() { netns.SetEnabled(true) })
	control := &testcontrol.Server{
		DERPMap:        integration.RunDERPAndSTUN(t, logger.Discard, "127.0.0.1"),
		DNSConfig:      &tailcfg.DNSConfig{Proxied: true},
		MagicDNSDomain: "relay-test.ts.net", Logf: t.Logf,
	}
	control.HTTPTestServer = httptest.NewUnstartedServer(control)
	control.HTTPTestServer.Start()
	t.Cleanup(control.HTTPTestServer.Close)
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	peer := &tsnet.Server{
		Dir: t.TempDir(), Hostname: "ssh-peer", ControlURL: control.HTTPTestServer.URL,
		Store: new(mem.Store), Ephemeral: true, Logf: logger.Discard, UserLogf: logger.Discard,
	}
	t.Cleanup(func() { peer.Close() })
	peerStatus, err := peer.Up(ctx)
	if err != nil {
		t.Fatal(err)
	}
	listener, err := peer.Listen("tcp", ":2222")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	go func() {
		for {
			c, err := listener.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); io.Copy(c, c) }()
		}
	}()
	manager := tailscale.NewManager(&tailscale.State{ControlURL: control.HTTPTestServer.URL}, func(int) bool { return true })
	manager.SetDirectory(t.TempDir())
	t.Cleanup(manager.Stop)
	if err := manager.StartSession("relay-client"); err != nil {
		t.Fatal(err)
	}
	for {
		var status tailscale.Status
		if err := json.Unmarshal([]byte(manager.GetStatusJSON()), &status); err != nil {
			t.Fatal(err)
		}
		if status.State == "CONNECTED" && len(status.Peers) > 0 {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatalf("manager not ready: %s", manager.GetStatusJSON())
		case <-time.After(20 * time.Millisecond):
		}
	}
	engine := NewEngine()
	engine.tsManager.Store(manager)
	for _, ip := range peerStatus.TailscaleIPs {
		t.Run(ip.String(), func(t *testing.T) {
			app, vpn := net.Pipe()
			defer app.Close()
			defer vpn.Close()
			done := make(chan bool, 1)
			flow := flowID{serverIP: net.IP(ip.AsSlice()), serverPort: 2222}
			go func() { done <- engine.relayTailnet(vpn, flow, "tcp") }()
			_ = app.SetDeadline(time.Now().Add(10 * time.Second))
			payload := "SSH-2.0-BlockAds-relay-test\r\n" + strconv.Itoa(ip.BitLen())
			if _, err := io.WriteString(app, payload); err != nil {
				t.Fatal(err)
			}
			got := make([]byte, len(payload))
			if _, err := io.ReadFull(app, got); err != nil {
				t.Fatal(err)
			}
			if string(got) != payload {
				t.Fatalf("echo = %q", got)
			}
			app.Close()
			select {
			case handled := <-done:
				if !handled {
					t.Fatal("relay fell through")
				}
			case <-time.After(time.Second):
				t.Fatal("relay did not close")
			}
		})
	}
}
