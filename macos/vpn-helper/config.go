package main

import (
	"bytes"
	"errors"
	"net"
	"net/netip"
	"regexp"
	"strconv"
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
	errEndpoint = errors.New("Endpoint must be a server address and port")
	errLookup   = errors.New("the VPN server name could not be found")
	errRoutes   = errors.New("AllowedIPs must cover the whole internet (0.0.0.0/0)")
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

// coversInternet accepts 0.0.0.0/0 and the equivalents WireGuard apps write:
// two halves, or a long list that leaves out private networks. It probes one
// public address in every /8. What a list leaves out is dropped by the tunnel,
// never sent outside it, so this rule is about usefulness, not safety.
func coversInternet(routes []netip.Prefix) bool {
	for i := 1; i < 224; i++ {
		if i == 10 || i == 127 {
			continue
		}
		if !routed(routes, netip.AddrFrom4([4]byte{byte(i), 200, 7, 7})) {
			return false
		}
	}
	return true
}

func routed(routes []netip.Prefix, a netip.Addr) bool {
	for _, p := range routes {
		if p.Contains(a) {
			return true
		}
	}
	return false
}

// parseEndpoint splits "host:port". The host may be a name: looking it up
// reveals only the VPN server, as with any WireGuard app.
func parseEndpoint(v string) (host string, port string, ok bool) {
	host, port, err := net.SplitHostPort(v)
	if err != nil {
		return "", "", false
	}
	if n, err := strconv.ParseUint(port, 10, 16); err != nil || n == 0 {
		return "", "", false
	}
	if a, err := netip.ParseAddr(host); err == nil {
		return host, port, a.Zone() == ""
	}
	// A numeric-looking name is a mistyped address, not a host name.
	if !hostName.MatchString(host) || len(host) > 253 || strings.Trim(host, "0123456789.") == "" {
		return "", "", false
	}
	return host, port, true
}

var hostName = regexp.MustCompile(`^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*\.?$`)

// parseConfig accepts one peer that carries all internet traffic and a DNS
// server inside the tunnel. PostUp and similar commands are ignored, never
// executed. lookup turns a server name into an address; nothing else is ever
// looked up outside the tunnel.
func parseConfig(raw []byte, lookup func(host string) (netip.Addr, error)) (*wireproxy.Configuration, error) {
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

	host, port, ok := parseEndpoint(peer.Key("endpoint").String())
	if !ok {
		return nil, errEndpoint
	}
	var routes []netip.Prefix
	for _, v := range values(peer, "allowedips") {
		p, err := netip.ParsePrefix(v)
		if err != nil {
			a, aerr := netip.ParseAddr(v)
			if aerr != nil {
				return nil, errRoutes
			}
			p = netip.PrefixFrom(a, a.BitLen())
		}
		routes = append(routes, p.Masked())
	}
	if !coversInternet(routes) {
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
	// A list without private networks can leave out the tunnel's own DNS.
	for _, a := range servers {
		if !routed(routes, a) {
			routes = append(routes, netip.PrefixFrom(a, a.BitLen()))
		}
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
	allowed := make([]string, len(routes))
	for i, p := range routes {
		allowed[i] = p.String()
	}
	peer.DeleteKey("allowedips")
	if _, err := peer.NewKey("allowedips", strings.Join(allowed, ",")); err != nil {
		return nil, errRoutes
	}
	// wireproxy would look a name up itself; it only ever gets an address.
	peer.DeleteKey("endpoint")
	device := &wireproxy.DeviceConfig{MTU: 1420}
	if err := wireproxy.ParseInterface(file, device); err != nil {
		return nil, errKeys
	}
	if err := wireproxy.ParsePeers(file, &device.Peers); err != nil {
		return nil, errKeys
	}
	addr, err := netip.ParseAddr(host)
	if err != nil {
		if addr, err = lookup(host); err != nil {
			return nil, errLookup
		}
	}
	target := net.JoinHostPort(addr.String(), port)
	device.Peers[0].Endpoint = &target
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
