package tunnel

import (
	"context"
	"fmt"
	"io"
	"net"
	"strconv"
	"time"
)

type tailnetDialer interface {
	MatchIP(net.IP) bool
	Dial(context.Context, string, string) (net.Conn, error)
}

func (e *Engine) relayTailnet(conn net.Conn, flow flowID, network string) (handled bool) {
	mgr := e.tsManager.Load()
	if mgr == nil {
		return false
	}
	handled = true
	defer mgr.Recover("tailnet relay")
	if !mgr.MatchIP(flow.serverIP) {
		return false
	}
	protocol := ProtocolTCP
	if network == "udp" {
		protocol = ProtocolUDP
	}
	if e.IsDomainBlocked(flow.serverIP.String()) {
		conn.Close()
		return true
	}
	e.logConnection(flow, protocol)
	return relayTailnetFlow(mgr, conn, flow, network)
}

// Selection owns the flow even when dialing fails, preventing public fallback.
func relayTailnetFlow(backend tailnetDialer, conn net.Conn, flow flowID, network string) (handled bool) {
	handled = true
	defer recoverTailnet(backend)
	if backend == nil || !backend.MatchIP(flow.serverIP) {
		return false
	}
	defer conn.Close()
	ctx, cancel := context.WithTimeout(context.Background(), flowDialTimeout)
	defer cancel()
	remote, err := backend.Dial(ctx, network, net.JoinHostPort(flow.serverIP.String(), strconv.Itoa(flow.serverPort)))
	if err != nil {
		logf("[Tailscale] %s relay to %s:%d failed: %v", network, flow.serverIP, flow.serverPort, err)
		return true
	}
	defer remote.Close()
	if network == "udp" {
		relayTailnetDatagrams(conn, remote, backend)
		return true
	}
	relayTailnetTCP(conn, remote, backend)
	return true
}

const (
	tailnetUDPIdleTimeout = 60 * time.Second
	tailnetUDPMaxLifetime = 5 * time.Minute
)

// Each read maps to one write: io.Copy may coalesce UDP datagrams.
func relayTailnetDatagrams(a, b net.Conn, backends ...tailnetDialer) {
	var backend tailnetDialer
	if len(backends) > 0 {
		backend = backends[0]
	}
	timer := time.AfterFunc(tailnetUDPMaxLifetime, func() { defer recoverTailnet(backend); a.Close(); b.Close() })
	defer timer.Stop()
	done := make(chan struct{}, 2)
	copyDatagrams := func(dst, src net.Conn) {
		defer func() { done <- struct{}{} }()
		defer recoverTailnet(backend)
		buf := make([]byte, 65535)
		for {
			_ = src.SetReadDeadline(time.Now().Add(tailnetUDPIdleTimeout))
			n, err := src.Read(buf)
			if err != nil {
				return
			}
			_ = dst.SetWriteDeadline(time.Now().Add(tailnetUDPIdleTimeout))
			written, err := dst.Write(buf[:n])
			if err != nil || written != n {
				return
			}
		}
	}
	go copyDatagrams(a, b)
	go copyDatagrams(b, a)
	<-done
	a.Close()
	b.Close()
	<-done
}

func recoverTailnet(backend tailnetDialer, conns ...net.Conn) {
	if value := recover(); value != nil {
		for _, conn := range conns {
			conn.Close()
		}
		err := fmt.Errorf("tailnet relay panic: %v", value)
		if reporter, ok := backend.(interface{ ReportError(error) }); ok {
			reporter.ReportError(err)
		} else {
			logf("[Tailscale] relay panic recovered")
		}
	}
}

func relayTailnetTCP(a, b net.Conn, backend tailnetDialer) {
	done := make(chan struct{}, 2)
	copyStream := func(dst, src net.Conn) {
		defer func() { done <- struct{}{} }()
		defer recoverTailnet(backend, a, b)
		if _, err := io.Copy(dst, src); err != nil {
			a.Close()
			b.Close()
			return
		}
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			if err := cw.CloseWrite(); err != nil {
				a.Close()
				b.Close()
			}
		} else {
			dst.Close()
		}
	}
	go copyStream(a, b)
	go copyStream(b, a)
	<-done
	<-done
}
