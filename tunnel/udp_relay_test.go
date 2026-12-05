package tunnel

import (
	"net"
	"testing"
	"time"
)

// udpPair returns two connected UDP sockets on loopback.
func udpPair(t *testing.T) (*net.UDPConn, *net.UDPConn) {
	t.Helper()
	a, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	b, err := net.DialUDP("udp", nil, a.LocalAddr().(*net.UDPAddr))
	if err != nil {
		t.Fatal(err)
	}
	return a, b
}

func TestRelayUDPFlowClosesWhenIdle(t *testing.T) {
	_, app := udpPair(t)
	_, remote := udpPair(t)
	r := &udpRelay{a: app, b: remote, idle: 200 * time.Millisecond}
	r.touch()
	done := make(chan struct{})
	go func() {
		activeUDPRelays.Store(r, struct{}{})
		defer activeUDPRelays.Delete(r)
		go r.pump(remote, app)
		r.pump(app, remote)
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("idle UDP relay was not closed")
	}
}

func TestRelayUDPFlowForwardsAndReset(t *testing.T) {
	appPeer, app := udpPair(t)   // app side: appPeer plays the gVisor stack
	server, remote := udpPair(t) // remote side: server plays the internet host
	done := make(chan struct{})
	go func() { relayUDPFlow(app, remote, 443); close(done) }()

	// app → server
	if _, err := appPeer.WriteToUDP([]byte("ping"), app.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 16)
	_ = server.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, from, err := server.ReadFromUDP(buf)
	if err != nil || string(buf[:n]) != "ping" {
		t.Fatalf("forward failed: %q %v", buf[:n], err)
	}
	// server → app
	if _, err := server.WriteToUDP([]byte("pong"), from); err != nil {
		t.Fatal(err)
	}
	_ = appPeer.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err = appPeer.ReadFromUDP(buf)
	if err != nil || string(buf[:n]) != "pong" {
		t.Fatalf("reverse failed: %q %v", buf[:n], err)
	}

	time.Sleep(50 * time.Millisecond)
	if c := activeUDPRelayCount(); c != 1 {
		t.Fatalf("active relays = %d, want 1", c)
	}
	if n := resetUDPRelays(); n != 1 {
		t.Fatalf("reset closed %d, want 1", n)
	}
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("relay did not stop after reset")
	}
	if c := activeUDPRelayCount(); c != 0 {
		t.Fatalf("active relays after reset = %d", c)
	}
}
