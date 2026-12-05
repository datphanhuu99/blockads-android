package tunnel

import (
	"encoding/json"
	"os"
	"sync/atomic"
	"syscall"
)

// Packet counters for the active full-tunnel TUN. Only one tunnel runs at a
// time; counters are cumulative for the process and only compared as deltas.
var (
	tunRxPackets   atomic.Int64 // packets apps sent into the TUN
	tunTxPackets   atomic.Int64 // packets written back to apps
	tunTxDropped   atomic.Int64 // replies dropped because the write queue was full
	tunWriteErrors atomic.Int64 // replies dropped because TUN write failed
)

type tunStats struct {
	Rx          int64 `json:"rx"`
	Tx          int64 `json:"tx"`
	Dropped     int64 `json:"dropped"`
	WriteErrors int64 `json:"writeErrors"`
}

// GetTunStats returns TUN packet counters as JSON so the app can detect a
// tunnel that still reads packets but never delivers replies.
func GetTunStats() string {
	data, _ := json.Marshal(tunStats{
		Rx:          tunRxPackets.Load(),
		Tx:          tunTxPackets.Load(),
		Dropped:     tunTxDropped.Load(),
		WriteErrors: tunWriteErrors.Load(),
	})
	return string(data)
}

// RedirectStderr points fd 2 at path (append) so Go logs — which only go to
// stderr, discarded on Android — end up in a readable file. Returns "" or
// the error message.
func RedirectStderr(path string) string {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600)
	if err != nil {
		return err.Error()
	}
	if err := syscall.Dup3(int(f.Fd()), 2, 0); err != nil {
		f.Close()
		return err.Error()
	}
	// fd 2 now holds its own reference; keep f open is unnecessary.
	f.Close()
	return ""
}
