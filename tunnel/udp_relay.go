package tunnel

import (
	"errors"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

// UDP passthrough relays (QUIC, NTP, games…) have no FIN, so without an idle
// timeout every flow kept its gVisor endpoint, protected socket and two
// goroutines until the VPN restarted. Facebook/Instagram open dozens of QUIC
// flows a minute, so sockets and RAM piled up — and after a Wi-Fi↔4G switch or
// wake the protected socket stayed bound to the dead network, silently
// black-holing the app's QUIC connection until its own idle timeout fired.

const (
	udpRelayIdleTimeout  = 60 * time.Second // QUIC default idle is 30s; apps ping well inside 60s
	udpRelayShortTimeout = 10 * time.Second // request/response protocols (NTP, DNS-like)
)

func udpIdleTimeoutFor(port int) time.Duration {
	switch port {
	case 53, 123, 5353:
		return udpRelayShortTimeout
	}
	return udpRelayIdleTimeout
}

// activeUDPRelays tracks live relays so they can be torn down on network change.
var activeUDPRelays sync.Map // *udpRelay → struct{}

type udpRelay struct {
	a, b      net.Conn
	idle      time.Duration
	last      atomic.Int64 // unix nanos of last datagram in either direction
	closeOnce sync.Once
}

func (r *udpRelay) close() {
	r.closeOnce.Do(func() {
		_ = r.a.Close()
		_ = r.b.Close()
	})
}

func (r *udpRelay) touch() { r.last.Store(time.Now().UnixNano()) }

// pump copies src→dst until error, close, or the whole flow is idle.
func (r *udpRelay) pump(dst, src net.Conn) {
	buf := make([]byte, 64*1024)
	for {
		_ = src.SetReadDeadline(time.Now().Add(r.idle))
		n, err := src.Read(buf)
		if n > 0 {
			r.touch()
			if _, werr := dst.Write(buf[:n]); werr != nil {
				r.close()
				return
			}
		}
		if err != nil {
			if isTimeout(err) && time.Since(time.Unix(0, r.last.Load())) < r.idle {
				continue // other direction is still active
			}
			r.close()
			return
		}
	}
}

func isTimeout(err error) bool {
	if errors.Is(err, os.ErrDeadlineExceeded) {
		return true
	}
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}

// relayUDPFlow relays datagrams between the app-side conn and the protected
// remote socket, closing both once neither side has sent anything for the
// port's idle timeout (or when resetUDPRelays is called).
func relayUDPFlow(app, remote net.Conn, serverPort int) {
	r := &udpRelay{a: app, b: remote, idle: udpIdleTimeoutFor(serverPort)}
	r.touch()
	activeUDPRelays.Store(r, struct{}{})
	defer activeUDPRelays.Delete(r)

	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); r.pump(remote, app) }()
	go func() { defer wg.Done(); r.pump(app, remote) }()
	wg.Wait()
	r.close()
}

// resetUDPRelays closes every active UDP passthrough relay. Called after the
// underlying network changes so apps re-open QUIC on the new network right
// away instead of sending into a socket bound to the old one. Returns the
// number of relays closed.
func resetUDPRelays() int {
	n := 0
	activeUDPRelays.Range(func(k, _ any) bool {
		k.(*udpRelay).close()
		n++
		return true
	})
	return n
}

// activeUDPRelayCount reports how many UDP passthrough relays are open.
func activeUDPRelayCount() int {
	n := 0
	activeUDPRelays.Range(func(_, _ any) bool { n++; return true })
	return n
}

// ResetUDPRelays — engine-bound wrapper for the Android binding.
func (e *Engine) ResetUDPRelays() int64 {
	n := resetUDPRelays()
	if n > 0 {
		logf("[TcpStack] reset %d UDP relays (network changed)", n)
	}
	return int64(n)
}
