package tailscale

import (
	"encoding/json"
	"fmt"
	"net"
	"net/netip"
	"sync"

	"tailscale.com/net/netmon"
)

var interfaceSnapshot struct {
	sync.RWMutex
	list []netmon.Interface
}
var registerInterfaces sync.Once

// Register once: upstream registration itself is not synchronized with readers.
func UpdateInterfaces(description, defaultRoute string) error {
	var rows []struct {
		Name      string   `json:"name"`
		Index     int      `json:"index"`
		MTU       int      `json:"mtu"`
		Flags     int      `json:"flags"`
		Addresses []string `json:"addresses"`
	}
	if err := json.Unmarshal([]byte(description), &rows); err != nil {
		return err
	}
	list := make([]netmon.Interface, 0, len(rows))
	for _, row := range rows {
		addresses := make([]net.Addr, 0, len(row.Addresses))
		for _, raw := range row.Addresses {
			// Java exposes scoped IPv6 addresses; prefixes cannot contain zones.
			slash := -1
			for i := len(raw) - 1; i >= 0; i-- {
				if raw[i] == '/' {
					slash = i
					break
				}
			}
			if slash < 0 {
				return fmt.Errorf("interface address missing prefix")
			}
			addr, err := netip.ParseAddr(raw[:slash])
			if err != nil {
				return fmt.Errorf("invalid interface address")
			}
			prefix, err := netip.ParsePrefix(addr.WithZone("").String() + raw[slash:])
			if err != nil {
				return fmt.Errorf("invalid interface prefix")
			}
			addresses = append(addresses, &net.IPNet{IP: net.IP(prefix.Addr().AsSlice()), Mask: net.CIDRMask(prefix.Bits(), prefix.Addr().BitLen())})
		}
		list = append(list, netmon.Interface{Interface: &net.Interface{Name: row.Name, Index: row.Index, MTU: row.MTU, Flags: net.Flags(row.Flags)}, AltAddrs: addresses})
	}
	interfaceSnapshot.Lock()
	interfaceSnapshot.list = list
	interfaceSnapshot.Unlock()
	registerInterfaceSnapshot()
	updateDefaultRoute(defaultRoute)
	return nil
}

func registerInterfaceSnapshot() {
	registerInterfaces.Do(func() {
		netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
			interfaceSnapshot.RLock()
			defer interfaceSnapshot.RUnlock()
			return append([]netmon.Interface(nil), interfaceSnapshot.list...), nil
		})
	})
}
