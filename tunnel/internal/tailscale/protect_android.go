//go:build android

package tailscale

import (
	"errors"
	"os"
	"sync"

	"tailscale.com/net/netmon"
	"tailscale.com/net/netns"
)

func init() { registerInterfaceSnapshot() }

func installSocketProtection(fn func(int) error) { netns.SetAndroidProtectFunc(fn) }

func updateDefaultRoute(name string) { netmon.UpdateLastKnownDefaultRouteInterface(name) }

func prepareRuntimeDirectory(dir string) error {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	runtimeDirectory.Lock()
	defer runtimeDirectory.Unlock()
	if runtimeDirectory.path != "" && runtimeDirectory.path != dir {
		return errors.New("Tailscale runtime directory cannot change")
	}
	if err := os.Setenv("HOME", dir); err != nil {
		return err
	}
	if err := os.Setenv("TMPDIR", dir); err != nil {
		return err
	}
	runtimeDirectory.path = dir
	return nil
}

var runtimeDirectory struct {
	sync.Mutex
	path string
}
