package tunnel

import (
	"encoding/json"
	"fmt"
	"runtime/debug"

	"github.com/nqmgaming/blockads-tunnel/internal/tailscale"
)

// ConfigureTailscale initializes or loads Tailscale state with optional authKey and controlURL.
// Returns the updated state JSON string to be saved by Kotlin DataStore.
func (e *Engine) ConfigureTailscale(stateJSON, controlURL, authKey string) string {
	defer e.recoverTailscale("ConfigureTailscale")
	var st *tailscale.State
	var err error

	if stateJSON != "" {
		st = &tailscale.State{}
		err = json.Unmarshal([]byte(stateJSON), st)
	}
	if err != nil || st == nil {
		st = &tailscale.State{ControlURL: controlURL}
		if err != nil {
			logf("[Tailscale] failed to create state: %v", err)
			return "{}"
		}
	}

	if controlURL != "" {
		st.ControlURL = controlURL
	}
	st.AuthKey = ""
	if authKey != "" {
		st.AuthKey = authKey
	}

	e.mu.Lock()
	protectFn, directory := e.protectFn, e.tailscaleDirectory
	e.mu.Unlock()
	mgr := tailscale.NewManager(st, protectFn)
	mgr.SetDirectory(directory)
	if old := e.tsManager.Swap(mgr); old != nil {
		old.Stop()
	}
	logf("[Tailscale] manager configured")
	return mgr.GetStateJSON()
}

// StartTailscaleAuth initiates machine registration with the control plane.
// Returns AuthURL (if user needs to sign in via browser) or empty string on immediate success.
func (e *Engine) StartTailscaleAuth(hostname string) string {
	defer e.recoverTailscale("StartTailscaleAuth")
	mgr := e.tsManager.Load()
	if mgr == nil {
		logf("[Tailscale] cannot auth: manager not configured")
		return ""
	}
	authURL, err := mgr.StartAuth("", "", hostname)
	if err != nil {
		mgr.ReportError(err)
		return ""
	}
	if authURL != "" {
		logf("[Tailscale] interactive login required")
		return authURL
	}
	logf("[Tailscale] session starting")
	_ = mgr.StartSession(hostname)
	return ""
}

// StartTailscaleSession connects to /machine/map and starts receiving network updates.
func (e *Engine) StartTailscaleSession(hostname string) (err error) {
	defer func() {
		if v := recover(); v != nil {
			err = fmt.Errorf("Tailscale session panic")
			e.tailscaleFailure("StartTailscaleSession", v)
		}
	}()
	mgr := e.tsManager.Load()
	if mgr == nil {
		return nil
	}
	return mgr.StartSession(hostname)
}

// StopTailscale stops the Tailscale session and disconnects.
func (e *Engine) StopTailscale() {
	defer e.recoverTailscale("StopTailscale")
	if mgr := e.tsManager.Swap(nil); mgr != nil {
		mgr.Stop()
		logf("[Tailscale] stopped")
	}
}

// GetTailscaleStatus returns the current connection status as a JSON string for the UI.
func (e *Engine) GetTailscaleStatus() string {
	defer e.recoverTailscale("GetTailscaleStatus")
	mgr := e.tsManager.Load()
	if mgr == nil {
		return `{"state":"DISCONNECTED"}`
	}
	return mgr.GetStatusJSON()
}

// GetTailscaleState returns the serialized cryptographic state.
func (e *Engine) GetTailscaleState() string {
	defer e.recoverTailscale("GetTailscaleState")
	mgr := e.tsManager.Load()
	if mgr == nil {
		return "{}"
	}
	return mgr.GetStateJSON()
}

// SetTailscaleExitNode sets the active exit node peer ID (0 to disable).
func (e *Engine) SetTailscaleExitNode(nodeID int64) {
	defer e.recoverTailscale("SetTailscaleExitNode")
	if mgr := e.tsManager.Load(); mgr != nil {
		mgr.SetExitNode(nodeID)
	}
}

// IsTailscaleActive returns true if Tailscale is active and configured.
func (e *Engine) IsTailscaleActive() bool {
	defer e.recoverTailscale("IsTailscaleActive")
	return e.tsManager.Load() != nil
}

// SetTailscaleSocketProtector installs the VPN underlay protection before login.
func (e *Engine) SetTailscaleSocketProtector(protector SocketProtector) {
	defer e.recoverTailscale("SetTailscaleSocketProtector")
	e.mu.Lock()
	defer e.mu.Unlock()
	if protector != nil {
		e.protectFn = func(fd int) bool { return protector.Protect(fd) }
	}
	if mgr := e.tsManager.Load(); mgr != nil {
		mgr.SetProtectFn(e.protectFn)
	}
}

// ConfigureTailscaleDirectory sets private storage for upstream runtime metadata.
func (e *Engine) ConfigureTailscaleDirectory(path string) {
	defer e.recoverTailscale("ConfigureTailscaleDirectory")
	e.mu.Lock()
	defer e.mu.Unlock()
	e.tailscaleDirectory = path
}

// UpdateTailscaleInterfaces installs Android-provided interfaces before tsnet starts.
func (e *Engine) UpdateTailscaleInterfaces(description, defaultRoute string) (err error) {
	defer func() {
		if v := recover(); v != nil {
			err = fmt.Errorf("Tailscale interface update panic")
			e.tailscaleFailure("UpdateTailscaleInterfaces", v)
		}
	}()
	if err := tailscale.UpdateInterfaces(description, defaultRoute); err != nil {
		return err
	}
	if mgr := e.tsManager.Load(); mgr != nil {
		mgr.NetworkChanged()
	}
	return nil
}

func (e *Engine) recoverTailscale(operation string) {
	if value := recover(); value != nil {
		e.tailscaleFailure(operation, value)
	}
}

func (e *Engine) tailscaleFailure(operation string, value any) {
	mgr := e.tsManager.Load()
	if mgr == nil {
		mgr = tailscale.NewManager(&tailscale.State{}, nil)
		e.tsManager.CompareAndSwap(nil, mgr)
		mgr = e.tsManager.Load()
	}
	mgr.ReportError(fmt.Errorf("%s panic: %v", operation, value))
	// Stack has no argument values; panic text is redacted by Manager.
	logf("[Tailscale] recovered panic stack: %s", debug.Stack())
}
