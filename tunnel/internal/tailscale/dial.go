package tailscale

import (
	"context"
	"errors"
	"net"
	"net/netip"
)

func (m *Manager) Dial(ctx context.Context, network, address string) (net.Conn, error) {
	m.mu.RLock()
	s := m.server
	connected := m.status.State == "CONNECTED"
	m.mu.RUnlock()
	if s == nil || !connected {
		return nil, errors.New("Tailscale is not connected")
	}
	dst, err := netip.ParseAddrPort(address)
	if err != nil {
		return nil, err
	}
	dst = netip.AddrPortFrom(dst.Addr().Unmap(), dst.Port())
	dialer := s.Sys().Dialer.Get()
	// Use the engine's current network map, not the asynchronously polled UI status.
	if dialer.UseNetstackForIP == nil || !dialer.UseNetstackForIP(dst.Addr()) {
		return nil, errors.New("no Tailscale peer route for destination")
	}
	// Forced netstack dialing cannot fall back to an unprotected system socket.
	switch network {
	case "tcp":
		if dialer.NetstackDialTCP != nil {
			return dialer.NetstackDialTCP(ctx, dst)
		}
	case "udp":
		if dialer.NetstackDialUDP != nil {
			return dialer.NetstackDialUDP(ctx, dst)
		}
	}
	return nil, errors.New("unsupported or unavailable tailnet transport")
}
