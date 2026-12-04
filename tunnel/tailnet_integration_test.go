package tunnel

import (
	"context"
	"errors"
	"net"
	"testing"
	"time"

	"github.com/miekg/dns"
)

type fakeTailnet struct {
	handles bool
	matched bool
	err     error
	answer  *dns.Msg
	dials   int
}

func (f *fakeTailnet) MatchIP(net.IP) bool    { return f.matched }
func (f *fakeTailnet) HandlesDNS(string) bool { return f.handles }
func (f *fakeTailnet) Dial(context.Context, string, string) (net.Conn, error) {
	f.dials++
	return nil, f.err
}
func (f *fakeTailnet) ResolveDNS(context.Context, *dns.Msg) (*dns.Msg, error) { return f.answer, f.err }

func TestTailnetDNSFailureDoesNotFallThrough(t *testing.T) {
	req := new(dns.Msg)
	req.SetQuestion("Missing.TS.NET.", dns.TypeAAAA)
	reply, handled := resolveTailnetDNS(&fakeTailnet{handles: true, err: errors.New("offline")}, req)
	if !handled || reply == nil || reply.Rcode != dns.RcodeServerFailure {
		t.Fatalf("offline query must fail closed: %v %v", reply, handled)
	}
}
func TestTailnetDNSDisabledFallsThrough(t *testing.T) {
	req := new(dns.Msg)
	req.SetQuestion("peer.ts.net.", dns.TypeA)
	if _, handled := resolveTailnetDNS(nil, req); handled {
		t.Fatal("disabled backend intercepted query")
	}
	if _, handled := resolveTailnetDNS(&fakeTailnet{}, req); handled {
		t.Fatal("ordinary query intercepted")
	}
}
func TestTailnetDNSPreservesIPv6AndNegativeAnswers(t *testing.T) {
	for _, code := range []int{dns.RcodeSuccess, dns.RcodeNameError} {
		req := new(dns.Msg)
		req.SetQuestion("Peer.", dns.TypeAAAA)
		answer := new(dns.Msg)
		answer.SetRcode(req, code)
		if code == dns.RcodeSuccess {
			rr, _ := dns.NewRR("Peer. 60 IN AAAA fd7a:115c:a1e0::1")
			answer.Answer = []dns.RR{rr}
		}
		reply, handled := resolveTailnetDNS(&fakeTailnet{handles: true, answer: answer}, req)
		if !handled || reply.Rcode != code || len(reply.Answer) != len(answer.Answer) {
			t.Fatalf("unexpected reply: %v", reply)
		}
	}
}
func TestTailnetSelectedDialFailureDoesNotFallThrough(t *testing.T) {
	backend := &fakeTailnet{matched: true, err: errors.New("offline")}
	local, peer := net.Pipe()
	defer peer.Close()
	if !relayTailnetFlow(backend, local, flowID{serverIP: net.ParseIP("100.64.0.2"), serverPort: 443}, "tcp") {
		t.Fatal("selected flow fell through")
	}
	if backend.dials != 1 {
		t.Fatalf("dials = %d", backend.dials)
	}
}
func TestTailnetUnmatchedFlowFallsThrough(t *testing.T) {
	local, peer := net.Pipe()
	defer local.Close()
	defer peer.Close()
	if relayTailnetFlow(&fakeTailnet{}, local, flowID{serverIP: net.ParseIP("1.1.1.1"), serverPort: 443}, "tcp") {
		t.Fatal("public flow intercepted")
	}
}

func TestTailnetUDPDatagramBoundaries(t *testing.T) {
	listen := func() *net.UDPConn {
		conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { conn.Close() })
		return conn
	}
	left, right := listen(), listen()
	dial := func(server *net.UDPConn) net.Conn {
		conn, err := net.Dial("udp4", server.LocalAddr().String())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { conn.Close() })
		return conn
	}
	a, b := dial(left), dial(right)
	done := make(chan struct{})
	go func() { relayTailnetDatagrams(a, b); close(done) }()
	for _, payload := range [][]byte{[]byte("one"), {}, []byte("second datagram")} {
		if _, err := left.WriteToUDP(payload, a.LocalAddr().(*net.UDPAddr)); err != nil {
			t.Fatal(err)
		}
		_ = right.SetReadDeadline(time.Now().Add(time.Second))
		buf := make([]byte, 100)
		n, _, err := right.ReadFromUDP(buf)
		if err != nil {
			t.Fatal(err)
		}
		if string(buf[:n]) != string(payload) {
			t.Fatalf("datagram changed: %q != %q", buf[:n], payload)
		}
	}
	if _, err := right.WriteToUDP([]byte("reply"), b.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = left.SetReadDeadline(time.Now().Add(time.Second))
	buf := make([]byte, 100)
	n, _, err := left.ReadFromUDP(buf)
	if err != nil || string(buf[:n]) != "reply" {
		t.Fatalf("reverse relay: %q %v", buf[:n], err)
	}
	a.Close()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("relay did not stop after close")
	}
}
