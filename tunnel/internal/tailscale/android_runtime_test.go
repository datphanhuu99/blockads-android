package tailscale

import (
	"context"
	"strings"
	"testing"
	"time"

	"tailscale.com/ipn/store/mem"
	"tailscale.com/net/netmon"
)

func TestRuntimeInterfaces(t *testing.T) {
	if err := UpdateInterfaces(`[{"name":"wlan0","index":3,"mtu":1500,"flags":3,"addresses":["192.168.1.20/24","fe80::1%wlan0/64"]}]`, "wlan0"); err != nil {
		t.Fatal(err)
	}
	list, err := netmon.GetInterfaceList()
	if err != nil || len(list) != 1 {
		t.Fatalf("interfaces: %v %v", list, err)
	}
	addrs, err := list[0].Addrs()
	if err != nil || len(addrs) != 2 {
		t.Fatalf("addresses: %v %v", addrs, err)
	}
	if err := UpdateInterfaces(`[{"name":"bad","addresses":["invalid"]}]`, ""); err == nil {
		t.Fatal("invalid address accepted")
	}
	list, _ = netmon.GetInterfaceList()
	if len(list) != 1 || list[0].Name != "wlan0" {
		t.Fatal("bad update replaced snapshot")
	}
}

func TestRuntimeRecovery(t *testing.T) {
	m := NewManager(&State{}, nil)
	func() {
		defer m.Recover("test")
		panic("secret https://login.tailscale.com/a/secret tskey-auth-secret")
	}()
	status := m.GetStatusJSON()
	if !strings.Contains(status, `"ERROR"`) || strings.Contains(status, "tskey-auth-secret") || strings.Contains(status, "/a/secret") {
		t.Fatal(status)
	}
	m.Stop()
}

func TestRuntimeStateStoreIsPersistent(t *testing.T) {
	m := NewManager(&State{}, nil)
	var store any = &m.store
	if _, rejected := store.(*mem.Store); rejected {
		t.Fatal("tsnet rejects concrete mem.Store for persistent nodes")
	}
}

func TestRuntimeDirectoryRequired(t *testing.T) {
	m := NewManager(&State{}, func(int) bool { return true })
	defer m.Stop()
	if err := m.StartSession("test"); err == nil {
		t.Fatal("missing private directory accepted")
	}
}

func TestRuntimeSessionPanicReleasesLifecycle(t *testing.T) {
	m := NewManager(&State{}, nil)
	m.run(context.Background(), nil)
	if !strings.Contains(m.GetStatusJSON(), `"ERROR"`) {
		t.Fatal(m.GetStatusJSON())
	}
	done := make(chan struct{})
	go func() { m.Stop(); close(done) }()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("lifecycle lock leaked after panic")
	}
}
