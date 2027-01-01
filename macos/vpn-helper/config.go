package main

import (
	"bytes"
	"errors"
	"net"
	"net/netip"
	"strings"

	"github.com/go-ini/ini"
	"github.com/windtf/wireproxy"
)

const maxConfigBytes = 64 * 1024

// Fixed texts only: parser errors can quote keys and endpoints, so they are
// never passed on.
var (
	errFormat   = errors.New("not a valid WireGuard .conf file")
	errPeer     = errors.New("the file must contain exactly one [Peer]")
	errKeys     = errors.New("a WireGuard key is missing or invalid")
	errAddress  = errors.New("an IPv4 Address is required")
	errDNS      = errors.New("a DNS server is required, otherwise site names would be looked up outside the VPN")
	errEndpoint = errors.New("Endpoint must be a numeric IP address and port")
	errRoutes   = errors.New("AllowedIPs must route all traffic (0.0.0.0/0)")
)

func values(s *ini.Section, name string) []string {
	var out []string
	if k, err := s.GetKey(name); err == nil {
		for _, line := range k.ValueWithShadows() {
			for _, v := range strings.Split(line, ",") {
				if v = strings.TrimSpace(v); v != "" {
					out = append(out, v)
				}
			}
		}
	}
	return out
}

// parseConfig applies the same rules as the Android import: one peer, a full
// IPv4 route, tunnel DNS and a numeric endpoint. PostUp and similar commands
// are ignored, never executed.
func parseConfig(raw []byte) (*wireproxy.Configuration, error) {
	if len(raw) == 0 || len(raw) > maxConfigBytes {
		return nil, errFormat
	}
	file, err := ini.LoadSources(ini.LoadOptions{
		Insensitive: true, AllowShadows: true, AllowNonUniqueSections: true,
	}, bytes.Clone(raw))
	if err != nil {
		return nil, errFormat
	}
	ifaces, err := file.SectionsByName("Interface")
	if err != nil || len(ifaces) != 1 {
		return nil, errFormat
	}
	peers, err := file.SectionsByName("Peer")
	if err != nil || len(peers) != 1 {
		return nil, errPeer
	}
	iface, peer := ifaces[0], peers[0]
	// wireproxy expands "$NAME" from the environment; a tunnel file must not.
	for _, s := range []*ini.Section{iface, peer} {
		for _, k := range s.Keys() {
			for _, v := range k.ValueWithShadows() {
				if strings.HasPrefix(v, "$") {
					return nil, errFormat
				}
			}
		}
	}

	endpoint, err := netip.ParseAddrPort(peer.Key("endpoint").String())
	if err != nil || endpoint.Port() == 0 || endpoint.Addr().Zone() != "" {
		return nil, errEndpoint
	}
	full := false
	for _, v := range values(peer, "allowedips") {
		p, err := netip.ParsePrefix(v)
		if err != nil || p.Bits() != 0 {
			return nil, errRoutes
		}
		full = full || p.Addr().Is4()
	}
	if !full {
		return nil, errRoutes
	}
	dns := values(iface, "dns")
	var servers []netip.Addr
	for _, v := range dns {
		if a, err := netip.ParseAddr(v); err == nil {
			servers = append(servers, a)
		} else if net.ParseIP(v) == nil && strings.ContainsAny(v, ":/") {
			return nil, errDNS
		} // else: a search domain, which wg-quick allows; not needed here
	}
	if len(servers) == 0 {
		return nil, errDNS
	}
	var addresses []netip.Addr
	has4 := false
	for _, v := range values(iface, "address") {
		a, err := netip.ParseAddr(v)
		if err != nil {
			p, perr := netip.ParsePrefix(v)
			if perr != nil {
				return nil, errAddress
			}
			a = p.Addr()
		}
		has4 = has4 || a.Is4()
		addresses = append(addresses, a)
	}
	if !has4 {
		return nil, errAddress
	}

	// Already validated above; drop them so wireproxy's single-line parser
	// does not see search domains or repeated lines.
	iface.DeleteKey("dns")
	iface.DeleteKey("address")
	if iface.Key("privatekey").String() == "" || peer.Key("publickey").String() == "" {
		return nil, errKeys
	}
	device := &wireproxy.DeviceConfig{MTU: 1420}
	if err := wireproxy.ParseInterface(file, device); err != nil {
		return nil, errKeys
	}
	if err := wireproxy.ParsePeers(file, &device.Peers); err != nil {
		return nil, errKeys
	}
	if device.MTU < 576 || device.MTU > 65535 {
		return nil, errFormat
	}
	device.DNS, device.Endpoint = servers, addresses
	device.CheckAlive = nil
	// Keeps the handshake fresh so the app can tell a live tunnel from a dead one.
	device.Peers[0].KeepAlive = 25
	return &wireproxy.Configuration{
		Device: device,
		// IPv4 first: the full IPv4 route is the one that was checked.
		Resolve: &wireproxy.ResolveConfig{ResolveStrategy: "ipv4"},
	}, nil
}
