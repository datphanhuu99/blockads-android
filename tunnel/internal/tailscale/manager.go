package tailscale

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"hash/fnv"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/miekg/dns"
	"tailscale.com/envknob"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"

	"tailscale.com/logtail"
	"tailscale.com/tsnet"
)

func logf(format string, args ...interface{}) { fmt.Fprintf(os.Stderr, format+"\n", args...) }

type PeerInfo struct {
	ID     int64    `json:"id"`
	Name   string   `json:"name"`
	IPs    []string `json:"ips"`
	OS     string   `json:"os,omitempty"`
	Online bool     `json:"online"`
	IsExit bool     `json:"is_exit_node"`
}
type Status struct {
	State        string     `json:"state"`
	AuthURL      string     `json:"auth_url,omitempty"`
	Error        string     `json:"error,omitempty"`
	TailscaleIPs []string   `json:"tailscale_ips,omitempty"`
	MagicDNSName string     `json:"magic_dns_name,omitempty"`
	Peers        []PeerInfo `json:"peers,omitempty"`
	ActiveExitID int64      `json:"active_exit_id,omitempty"`
}

// Only one embedded engine may own the process-wide Android socket hook.
var socketOwner struct {
	sync.Mutex
	manager *Manager
}

type Manager struct {
	lifecycle sync.Mutex
	dnsSuffix string
	mu        sync.RWMutex
	state     *State
	protectFn func(int) bool
	server    *tsnet.Server
	store     persistentStore
	status    Status
	routes    []netip.Prefix
	dir       string
	cancel    context.CancelFunc
	stopped   bool
}

func NewManager(state *State, protectFn func(int) bool) *Manager {
	m := &Manager{state: state, protectFn: protectFn, status: Status{State: "DISCONNECTED"}}
	for _, raw := range state.AcceptedRoutes {
		if r, err := netip.ParsePrefix(raw); err == nil && r.Bits() > 0 {
			m.routes = append(m.routes, r)
		}
	}
	m.dnsSuffix = state.MagicDNSSuffix
	if state.OfficialState != nil {
		m.store.LoadFromMap(state.OfficialState)
	}
	return m
}
func (m *Manager) SetDirectory(dir string)        { m.mu.Lock(); defer m.mu.Unlock(); m.dir = dir }
func (m *Manager) SetProtectFn(fn func(int) bool) { m.mu.Lock(); defer m.mu.Unlock(); m.protectFn = fn }

func (m *Manager) StartSession(hostname string) (err error) {
	defer func() {
		if value := recover(); value != nil {
			err = fmt.Errorf("session startup panic: %v", value)
		}
		if err != nil {
			m.setError(err)
		}
	}()
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.stopped {
		return errors.New("Tailscale manager stopped")
	}
	if m.server != nil {
		return nil
	}
	if m.protectFn == nil {
		return errors.New("Tailscale requires VPN socket protection")
	}
	dir := m.dir
	if dir == "" || !filepath.IsAbs(dir) {
		return errors.New("Tailscale requires an absolute app-private directory")
	}
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	if err := prepareRuntimeDirectory(dir); err != nil {
		return err
	}

	socketOwner.Lock()
	if socketOwner.manager != nil && socketOwner.manager != m {
		socketOwner.Unlock()
		return errors.New("another Tailscale engine is active")
	}
	socketOwner.manager = m
	socketOwner.Unlock()
	installSocketProtection(func(fd int) (err error) {
		defer func() {
			if v := recover(); v != nil {
				err = fmt.Errorf("socket protection panic: %v", v)
				m.ReportError(err)
			}
		}()
		socketOwner.Lock()
		owner := socketOwner.manager
		socketOwner.Unlock()
		if owner == nil {
			return errors.New("Tailscale socket owner stopped")
		}
		owner.mu.RLock()
		fn := owner.protectFn
		owner.mu.RUnlock()
		if fn == nil || !fn(fd) {
			return errors.New("VpnService.protect failed")
		}
		return nil
	})
	envknob.SetNoLogsNoSupport()
	logtail.Disable()
	s := &tsnet.Server{Dir: dir, Store: &m.store, Hostname: hostname, ControlURL: m.state.ControlURL, AuthKey: m.state.AuthKey, UserLogf: safeLogf, Logf: safeLogf}
	m.state.AuthKey = ""
	m.server = s
	m.status.State = "CONNECTING"
	ctx, cancel := context.WithCancel(context.Background())
	m.cancel = cancel
	go m.run(ctx, s)
	return nil
}
func (m *Manager) run(ctx context.Context, s *tsnet.Server) {
	defer m.Recover("session/status polling")
	startErr := func() error {
		m.lifecycle.Lock()
		defer m.lifecycle.Unlock()
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return s.Start()
	}()
	if startErr != nil {
		m.setError(startErr)
		return
	}
	lc, err := s.LocalClient()
	if err != nil {
		m.setError(err)
		return
	}
	_, err = lc.EditPrefs(ctx, &ipn.MaskedPrefs{Prefs: ipn.Prefs{RouteAll: true, CorpDNS: false}, RouteAllSet: true, CorpDNSSet: true})
	if err != nil {
		m.setError(err)
		return
	}
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		st, err := lc.Status(ctx)
		if err == nil {
			m.updateStatus(st)
		} else if ctx.Err() == nil {
			m.setError(err)
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}
func (m *Manager) setError(err error) {
	safeLogf("Tailscale failure: %v", err)
	m.mu.Lock()
	defer m.mu.Unlock()
	if !m.stopped {
		m.status = Status{State: "ERROR", Error: redact(err.Error())}
	}
}
func (m *Manager) StartAuth(_, _, hostname string) (string, error) {
	if err := m.StartSession(hostname); err != nil {
		return "", err
	}
	// tsnet automatically starts interactive login for an unauthenticated node.
	for i := 0; i < 100; i++ {
		m.mu.RLock()
		st := m.status
		m.mu.RUnlock()
		if st.AuthURL != "" || st.State == "CONNECTED" {
			return st.AuthURL, nil
		}
		if st.State == "ERROR" {
			return "", errors.New(st.Error)
		}
		if st.State == "DISCONNECTED" {
			return "", errors.New("Tailscale stopped")
		}
		time.Sleep(100 * time.Millisecond)
	}
	return "", nil
}
func (m *Manager) updateStatus(st *ipnstate.Status) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.stopped {
		return
	}
	state := "CONNECTING"
	switch st.BackendState {
	case "Running":
		state = "CONNECTED"
	case "NeedsLogin":
		state = "NEEDS_AUTH"
	case "Stopped":
		state = "DISCONNECTED"
	case "NeedsMachineAuth":
		state = "AUTHENTICATING"
	}
	status := Status{State: state, AuthURL: st.AuthURL}
	for _, ip := range st.TailscaleIPs {
		status.TailscaleIPs = append(status.TailscaleIPs, ip.String())
	}
	if st.Self != nil {
		status.MagicDNSName = st.Self.DNSName
	}
	var routes []netip.Prefix
	for _, p := range st.Peer {
		peer := PeerInfo{ID: peerID(string(p.ID)), Name: strings.TrimSuffix(p.DNSName, "."), OS: p.OS, Online: p.Online}
		for _, ip := range p.TailscaleIPs {
			peer.IPs = append(peer.IPs, ip.String())
		}
		if p.PrimaryRoutes != nil {
			for _, r := range p.PrimaryRoutes.All() {
				if r.Bits() > 0 {
					routes = append(routes, r)
				}
			}
		}
		status.Peers = append(status.Peers, peer)
	}
	if st.BackendState == "Running" {
		m.routes = routes

	}
	if st.MagicDNSSuffix != "" {
		m.dnsSuffix = st.MagicDNSSuffix
	}
	if st.CurrentTailnet != nil && st.CurrentTailnet.MagicDNSSuffix != "" {
		m.dnsSuffix = st.CurrentTailnet.MagicDNSSuffix
	}
	m.status = status
}
func (m *Manager) MatchIP(ip net.IP) bool {
	addr, ok := netip.AddrFromSlice(ip)
	if !ok {
		return false
	}
	addr = addr.Unmap()
	if netip.MustParsePrefix("100.64.0.0/10").Contains(addr) || netip.MustParsePrefix("fd7a:115c:a1e0::/48").Contains(addr) {
		return true
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	for _, r := range m.routes {
		if r.Bits() > 0 && r.Contains(addr) {
			return true
		}
	}
	return false
}
func (m *Manager) HandlesDNS(name string) bool {
	name = strings.ToLower(strings.TrimSuffix(name, "."))
	m.mu.RLock()
	suffix := strings.ToLower(strings.Trim(m.dnsSuffix, "."))
	m.mu.RUnlock()
	return name != "" && (!strings.Contains(name, ".") || name == "ts.net" || strings.HasSuffix(name, ".ts.net") || (suffix != "" && (name == suffix || strings.HasSuffix(name, "."+suffix))))
}
func (m *Manager) ResolveDNS(ctx context.Context, req *dns.Msg) (*dns.Msg, error) {
	m.mu.RLock()
	s := m.server
	connected := m.status.State == "CONNECTED"
	m.mu.RUnlock()
	if s == nil || !connected {
		return nil, errors.New("Tailscale is not connected")
	}
	if len(req.Question) != 1 {
		return nil, errors.New("expected one DNS question")
	}
	lc, err := s.LocalClient()
	if err != nil {
		return nil, err
	}
	q := req.Question[0]
	m.mu.RLock()
	suffix := m.dnsSuffix
	m.mu.RUnlock()
	name := tailnetDNSName(q.Name, suffix)
	if name == "" {
		out := new(dns.Msg)
		out.SetRcode(req, dns.RcodeNameError)
		return out, nil
	}
	raw, _, err := lc.QueryDNS(ctx, name, dns.TypeToString[q.Qtype])
	if err != nil {
		return nil, err
	}
	out := new(dns.Msg)
	if err = out.Unpack(raw); err != nil {
		return nil, err
	}
	out.Id = req.Id
	out.Question = req.Question
	for _, rr := range out.Answer {
		if strings.EqualFold(rr.Header().Name, name) {
			rr.Header().Name = q.Name
		}
	}
	return out, nil
}
func (m *Manager) GetStatusJSON() string {
	m.mu.RLock()
	defer m.mu.RUnlock()
	b, _ := json.Marshal(m.status)
	return string(b)
}
func (m *Manager) GetStateJSON() string {
	raw, _ := m.store.ExportToJSON()
	var state map[string][]byte
	_ = json.Unmarshal(raw, &state)
	m.mu.RLock()
	control := m.state.ControlURL
	suffix := m.dnsSuffix
	routes := make([]string, 0, len(m.routes))
	for _, r := range m.routes {
		routes = append(routes, r.String())
	}
	m.mu.RUnlock()
	b, _ := json.Marshal(struct {
		ControlURL string            `json:"control_url"`
		Store      map[string][]byte `json:"official_state"`
		Routes     []string          `json:"accepted_routes,omitempty"`
		Suffix     string            `json:"magic_dns_suffix,omitempty"`
	}{control, state, routes, suffix})
	return string(b)
}
func (m *Manager) SetExitNode(id int64) {
	if id != 0 {
		m.setError(errors.New("embedded exit nodes are not supported"))
	}
}
func (m *Manager) Stop() {
	m.mu.Lock()
	if m.stopped {
		m.mu.Unlock()
		return
	}
	m.stopped = true
	if m.cancel != nil {
		m.cancel()
	}
	s := m.server
	m.status = Status{State: "DISCONNECTED"}
	m.mu.Unlock()
	m.lifecycle.Lock()
	defer m.lifecycle.Unlock()
	if s != nil {
		_ = s.Close()
	}
	socketOwner.Lock()
	if socketOwner.manager == m {
		socketOwner.manager = nil
	}
	socketOwner.Unlock()
	// Leave the fail-closed hook installed so late shutdown sockets cannot escape.
}

func peerID(id string) int64 {
	h := fnv.New64a()
	_, _ = h.Write([]byte(id))
	return int64(h.Sum64() & ((1 << 63) - 1))
}

func tailnetDNSName(name, suffix string) string {
	name = strings.ToLower(strings.TrimSuffix(name, "."))
	suffix = strings.ToLower(strings.Trim(suffix, "."))
	if suffix == "" {
		return ""
	}
	if !strings.Contains(name, ".") {
		return name + "." + suffix + "."
	}
	if name == suffix || strings.HasSuffix(name, "."+suffix) {
		return name + "."
	}
	return ""
}
