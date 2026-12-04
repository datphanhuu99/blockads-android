package tailscale

import (
	"fmt"
	"regexp"
	"runtime/debug"

	"tailscale.com/ipn/store/mem"
)

// Kotlin persists this store through encrypted DataStore; it is not ephemeral.
type persistentStore struct{ mem.Store }

var sensitiveLog = regexp.MustCompile(`(?i)https?://[^\s"<>]+|tskey-[a-z0-9_-]+|(?:privkey|nodekey|machinekey):[a-z0-9]+`)

func redact(s string) string { return sensitiveLog.ReplaceAllString(s, "[redacted]") }
func safeLogf(format string, args ...any) {
	logf("[Tailscale] %s", redact(fmt.Sprintf(format, args...)))
}

// Recover must be deferred directly at each owned goroutine or JNI boundary.
func (m *Manager) Recover(operation string) {
	if value := recover(); value != nil {
		m.ReportError(fmt.Errorf("%s panic: %v", operation, value))
		safeLogf("%s", debug.Stack())
	}
}

func (m *Manager) ReportError(err error) { m.setError(err) }

func (m *Manager) NetworkChanged() {
	defer m.Recover("network update")
	m.lifecycle.Lock()
	defer m.lifecycle.Unlock()
	m.mu.RLock()
	s := m.server
	stopped := m.stopped
	m.mu.RUnlock()
	if s != nil && !stopped && s.Sys() != nil {
		if mon, ok := s.Sys().NetMon.GetOK(); ok {
			mon.InjectEvent()
		}
	}
}
