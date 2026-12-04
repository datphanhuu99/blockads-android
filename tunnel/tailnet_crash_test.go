package tunnel

import (
	"context"
	"errors"
	"net"
	"sync/atomic"
	"testing"
	"time"
)

type panickingTailnet struct{ errors atomic.Int32 }

func (*panickingTailnet) MatchIP(net.IP) bool { return true }
func (*panickingTailnet) Dial(context.Context, string, string) (net.Conn, error) {
	panic("dial failure")
}
func (b *panickingTailnet) ReportError(error) { b.errors.Add(1) }

type panickingReadConn struct{ net.Conn }

func (panickingReadConn) Read([]byte) (int, error) { panic("read failure") }

func TestTailnetPanicFailsClosed(t *testing.T) {
	backend := new(panickingTailnet)
	local, peer := net.Pipe()
	defer peer.Close()
	if !relayTailnetFlow(backend, local, flowID{serverIP: net.ParseIP("100.64.0.2"), serverPort: 80}, "tcp") {
		t.Fatal("panic fell through to public route")
	}
	if backend.errors.Load() != 1 {
		t.Fatal("panic was not reported")
	}
}

func TestTailnetRelayGoroutinePanics(t *testing.T) {
	for _, network := range []string{"tcp", "udp"} {
		t.Run(network, func(t *testing.T) {
			backend := new(panickingTailnet)
			a, left := net.Pipe()
			defer left.Close()
			defer a.Close()
			b, right := net.Pipe()
			defer right.Close()
			defer b.Close()
			done := make(chan struct{})
			go func() {
				defer close(done)
				if network == "tcp" {
					relayTailnetTCP(panickingReadConn{a}, b, backend)
				} else {
					relayTailnetDatagrams(panickingReadConn{a}, b, backend)
				}
			}()
			select {
			case <-done:
			case <-time.After(time.Second):
				t.Fatal("relay stuck after panic")
			}
			if backend.errors.Load() != 1 {
				t.Fatal("goroutine panic was not reported")
			}
		})
	}
}

type failedReadConn struct{ net.Conn }

func (failedReadConn) Read([]byte) (int, error) { return 0, errors.New("connection reset") }

func TestTailnetTCPCopyErrorClosesReverse(t *testing.T) {
	a, left := net.Pipe()
	defer left.Close()
	defer a.Close()
	b, right := net.Pipe()
	defer right.Close()
	defer b.Close()
	done := make(chan struct{})
	go func() { defer close(done); relayTailnetTCP(failedReadConn{a}, halfCloseConn{b}, nil) }()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("reverse relay stuck after copy error")
	}
}

type failedHalfCloseConn struct{ net.Conn }

func (failedHalfCloseConn) CloseWrite() error { return errors.New("half-close failed") }

func TestTailnetTCPHalfCloseErrorClosesReverse(t *testing.T) {
	a, left := net.Pipe()
	defer left.Close()
	defer a.Close()
	b, right := net.Pipe()
	defer right.Close()
	defer b.Close()
	left.Close()
	done := make(chan struct{})
	go func() { defer close(done); relayTailnetTCP(a, failedHalfCloseConn{b}, nil) }()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("reverse relay stuck after half-close error")
	}
}

type halfCloseConn struct{ net.Conn }

func (halfCloseConn) CloseWrite() error { return nil }
