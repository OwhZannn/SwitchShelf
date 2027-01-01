// Embedded WireGuard for SwitchShelf on macOS: a WireGuard tunnel in user
// space, offered to the app as a password-protected SOCKS5 proxy on 127.0.0.1.
// No system VPN, no administrator rights, nothing written to disk.
//
//	vpn-helper check   config on stdin; exit 0, or a fixed reason on stdout
//	vpn-helper run     "<port> <user> <password> <config length>\n" + config on
//	                   stdin. Prints "handshake <unix seconds>" lines. Exits
//	                   when stdin closes, so it never outlives the app.
package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/windtf/wireproxy"
	"golang.zx2c4.com/wireguard/device"
)

func main() {
	// wireproxy logs every site name it resolves. Never keep those.
	log.SetOutput(io.Discard)
	mode := ""
	if len(os.Args) == 2 {
		mode = os.Args[1]
	}
	switch mode {
	case "check":
		raw, err := io.ReadAll(io.LimitReader(os.Stdin, maxConfigBytes+1))
		if err == nil {
			// Importing must also work offline, so a name is not looked up here.
			_, err = parseConfig(raw, func(string) (netip.Addr, error) { return netip.IPv4Unspecified(), nil })
		}
		if err != nil {
			fmt.Println(err)
			os.Exit(2)
		}
	case "run":
		if err := run(os.Stdin, os.Stdout); err != nil {
			fmt.Println("error", err)
			os.Exit(1)
		}
	default:
		os.Exit(64)
	}
}

func run(stdin io.Reader, stdout io.Writer) error {
	in := bufio.NewReader(stdin)
	var port, length int
	var user, password string
	if _, err := fmt.Fscanf(in, "%d %s %s %d\n", &port, &user, &password, &length); err != nil ||
		port < 1 || port > 65535 || length < 1 || length > maxConfigBytes {
		return errFormat
	}
	raw := make([]byte, length)
	if _, err := io.ReadFull(in, raw); err != nil {
		return errFormat
	}
	closed := make(chan struct{})
	go func() {
		_, _ = io.Copy(io.Discard, in)
		close(closed)
	}()
	conf, err := parseConfig(raw, lookupServer)
	for errors.Is(err, errLookup) {
		// No network yet, for example right after waking up. The proxy port
		// is still closed, so accounts stay blocked while this retries.
		if _, werr := fmt.Fprintln(stdout, "handshake 0"); werr != nil {
			return nil
		}
		select {
		case <-closed:
			return nil
		case <-time.After(2 * time.Second):
		}
		conf, err = parseConfig(raw, lookupServer)
	}
	if err != nil {
		return err
	}
	tun, err := wireproxy.StartWireguard(conf, device.LogLevelSilent)
	if err != nil {
		return fmt.Errorf("the tunnel could not be started")
	}
	// Exits the process if the port cannot be opened.
	go (&wireproxy.Socks5Config{
		BindAddress: "127.0.0.1:" + strconv.Itoa(port), Username: user, Password: password,
	}).SpawnRoutine(tun)

	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for {
		select {
		case <-closed:
			tun.Dev.Close()
			return nil
		case <-tick.C:
			if _, err := fmt.Fprintln(stdout, "handshake", lastHandshake(tun.Dev)); err != nil {
				tun.Dev.Close()
				return nil
			}
		}
	}
}

func lookupServer(host string) (netip.Addr, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	found, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	if err != nil || len(found) == 0 {
		return netip.Addr{}, errLookup
	}
	for _, a := range found {
		if a.Unmap().Is4() {
			return a.Unmap(), nil
		}
	}
	return found[0], nil
}

func lastHandshake(dev *device.Device) int64 {
	state, err := dev.IpcGet()
	if err != nil {
		return 0
	}
	for _, line := range strings.Split(state, "\n") {
		if v, ok := strings.CutPrefix(line, "last_handshake_time_sec="); ok {
			n, _ := strconv.ParseInt(v, 10, 64)
			return n
		}
	}
	return 0
}
