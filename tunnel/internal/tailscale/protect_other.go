//go:build !android

package tailscale

func installSocketProtection(func(int) error) {}

func updateDefaultRoute(string) {}

func prepareRuntimeDirectory(string) error { return nil }
