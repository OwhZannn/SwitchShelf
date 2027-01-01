package main

import (
	"bufio"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

func key(t *testing.T) *ecdh.PrivateKey {
	t.Helper()
	k, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return k
}

func b64(b []byte) string { return base64.StdEncoding.EncodeToString(b) }

func freePort(t *testing.T) int {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	return l.Addr().(*net.TCPAddr).Port
}

// server is a WireGuard peer whose DNS and web server exist only inside the
// tunnel: reaching them proves both the route and the name lookup used it.
func server(t *testing.T, priv, client *ecdh.PrivateKey, port int) *device.Device {
	t.Helper()
	tun, tnet, err := netstack.CreateNetTUN([]netip.Addr{netip.MustParseAddr("10.9.0.1")}, nil, 1420)
	if err != nil {
		t.Fatal(err)
	}
	dev := device.NewDevice(tun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	t.Cleanup(dev.Close)
	if err := dev.IpcSet(fmt.Sprintf("private_key=%s\nlisten_port=%d\npublic_key=%s\nallowed_ip=10.9.0.2/32\n",
		hex.EncodeToString(priv.Bytes()), port, hex.EncodeToString(client.PublicKey().Bytes()))); err != nil {
		t.Fatal(err)
	}
	if err := dev.Up(); err != nil {
		t.Fatal(err)
	}
	web, err := tnet.ListenTCP(&net.TCPAddr{Port: 80})
	if err != nil {
		t.Fatal(err)
	}
	go http.Serve(web, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		host, _, _ := net.SplitHostPort(r.RemoteAddr)
		fmt.Fprint(w, "tunnel "+host)
	}))
	dns, err := tnet.ListenUDP(&net.UDPAddr{Port: 53})
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		buf := make([]byte, 1500)
		for {
			n, from, err := dns.ReadFrom(buf)
			if err != nil {
				return
			}
			var m dnsmessage.Message
			if m.Unpack(buf[:n]) != nil || len(m.Questions) != 1 {
				continue
			}
			m.Response, m.Additionals = true, nil
			if q := m.Questions[0]; q.Name.String() == "only-in-tunnel.test." && q.Type == dnsmessage.TypeA {
				m.Answers = []dnsmessage.Resource{{
					Header: dnsmessage.ResourceHeader{Name: q.Name, Type: q.Type, Class: q.Class, TTL: 1},
					Body:   &dnsmessage.AResource{A: [4]byte{10, 9, 0, 1}},
				}}
			}
			if out, err := m.Pack(); err == nil {
				_, _ = dns.WriteTo(out, from)
			}
		}
	}()
	return dev
}

func TestTunnelCarriesTrafficAndNamesAndFailsClosed(t *testing.T) {
	sk, ck := key(t), key(t)
	wgPort := freePort(t)
	peer := server(t, sk, ck, wgPort)
	conf := fmt.Sprintf("[Interface]\nPrivateKey = %s\nAddress = 10.9.0.2/32\nDNS = 10.9.0.1\n\n[Peer]\nPublicKey = %s\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = 127.0.0.1:%d\n",
		b64(ck.Bytes()), b64(sk.PublicKey().Bytes()), wgPort)

	port := freePort(t)
	inR, inW := io.Pipe()
	outR, outW := io.Pipe()
	done := make(chan error, 1)
	go func() { done <- run(inR, outW) }()
	go fmt.Fprintf(inW, "%d app secret %d\n%s", port, len(conf), conf)

	shaken := make(chan struct{})
	go func() {
		sent := false
		for s := bufio.NewScanner(outR); s.Scan(); {
			if !sent && strings.HasPrefix(s.Text(), "handshake ") && s.Text() != "handshake 0" {
				sent = true
				close(shaken)
			}
		}
	}()
	select {
	case <-shaken:
	case err := <-done:
		t.Fatalf("helper stopped early: %v", err)
	case <-time.After(15 * time.Second):
		t.Fatal("no handshake without traffic")
	}

	fetch := func(user *url.Userinfo, wait time.Duration) (string, error) {
		tr := &http.Transport{DisableKeepAlives: true,
			Proxy: http.ProxyURL(&url.URL{Scheme: "socks5h", User: user, Host: fmt.Sprintf("127.0.0.1:%d", port)})}
		ctx, cancel := context.WithTimeout(context.Background(), wait)
		defer cancel()
		req, _ := http.NewRequestWithContext(ctx, "GET", "http://only-in-tunnel.test/", nil)
		res, err := tr.RoundTrip(req)
		if err != nil {
			return "", err
		}
		defer res.Body.Close()
		b, err := io.ReadAll(res.Body)
		return string(b), err
	}
	good := url.UserPassword("app", "secret")
	if got, err := fetch(good, 10*time.Second); err != nil || got != "tunnel 10.9.0.2" {
		t.Fatalf("through tunnel: %q %v", got, err)
	}
	if _, err := fetch(url.UserPassword("app", "wrong"), 5*time.Second); err == nil {
		t.Fatal("wrong password accepted")
	}
	if _, err := fetch(nil, 5*time.Second); err == nil {
		t.Fatal("anonymous use accepted")
	}

	peer.Close()
	if got, err := fetch(good, 4*time.Second); err == nil {
		t.Fatalf("loaded %q with the VPN server gone", got)
	}

	inW.Close() // the app quit or crashed
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("helper outlived the app")
	}
}

func TestParseConfig(t *testing.T) {
	priv, pub := b64(key(t).Bytes()), b64(key(t).PublicKey().Bytes())
	valid := "# Proton style\n[Interface]\nPrivateKey = " + priv + "\nAddress = 10.2.0.2/32\nDNS = 10.2.0.1\n\n[Peer]\n# ID-FREE#1\nPublicKey = " + pub +
		"\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = 192.0.2.7:51820\nPersistentKeepalive = 25\n"
	edit := func(old, new string) string {
		if !strings.Contains(valid, old) {
			t.Fatalf("fixture lacks %q", old)
		}
		return strings.Replace(valid, old, new, 1)
	}
	for name, c := range map[string]struct {
		conf string
		want error
	}{
		"valid":              {valid, nil},
		"windows line ends":  {strings.ReplaceAll(valid, "\n", "\r\n"), nil},
		"ipv6 endpoint":      {edit("192.0.2.7:", "[2001:db8::7]:"), nil},
		"dual stack":         {edit("10.2.0.2/32", "10.2.0.2/32, fd00::2/128"), nil},
		"search domain":      {edit("DNS = 10.2.0.1", "DNS = 10.2.0.1, corp.example"), nil},
		"commands ignored":   {edit("DNS =", "PostUp = touch /tmp/never\nDNS ="), nil},
		"empty":              {"", errFormat},
		"not a config":       {"hello", errFormat},
		"too large":          {valid + strings.Repeat("#", maxConfigBytes), errFormat},
		"two peers":          {valid + "\n[Peer]\nPublicKey = " + pub + "\n", errPeer},
		"no dns":             {edit("DNS = 10.2.0.1\n", ""), errDNS},
		"host name endpoint": {edit("192.0.2.7:", "vpn.example.com:"), errEndpoint},
		"split route":        {edit("0.0.0.0/0, ::/0", "10.0.0.0/8"), errRoutes},
		"partly split":       {edit("0.0.0.0/0, ::/0", "0.0.0.0/0, 10.0.0.0/8"), errRoutes},
		"split second line":  {edit("AllowedIPs = 0.0.0.0/0, ::/0", "AllowedIPs = 0.0.0.0/0\nAllowedIPs = 10.0.0.0/8"), errRoutes},
		"ipv6 only address":  {edit("10.2.0.2/32", "fd00::2/128"), errAddress},
		"short key":          {edit(priv, "abcd"), errKeys},
		"no key":             {edit("PrivateKey = "+priv+"\n", ""), errKeys},
		"environment":        {edit(priv, "$HOME"), errFormat},
	} {
		got, err := parseConfig([]byte(c.conf))
		if err != c.want {
			t.Errorf("%s: got %v, want %v", name, err, c.want)
		}
		if err == nil && (got.Device.Peers[0].KeepAlive != 25 || len(got.Device.DNS) != 1) {
			t.Errorf("%s: keepalive or DNS lost", name)
		}
	}
}
