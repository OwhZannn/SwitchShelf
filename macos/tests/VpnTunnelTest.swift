import Foundation

// Usage: vpn-tunnel-test <vpn-helper built for this machine>
@main
struct VpnTunnelTest {
  static func expect(_ ok: Bool, _ what: String) {
    if !ok { print("FAIL: \(what)"); exit(1) }
  }

  @MainActor
  static func wait(_ tunnel: VpnTunnel, for phase: String, seconds: Int) async -> Bool {
    for _ in 0..<(seconds * 10) where tunnel.phase != phase { try? await Task.sleep(nanoseconds: 100_000_000) }
    return tunnel.phase == phase
  }

  @MainActor
  static func main() async throws {
    let helper = URL(fileURLWithPath: CommandLine.arguments[1])
    func key() -> String { Data((0..<32).map { _ in UInt8.random(in: 0...255) }).base64EncodedString() }
    let secret = key()
    // Port 9 on this machine: nobody answers.
    let config = Data("[Interface]\nPrivateKey = \(secret)\nAddress = 10.2.0.2/32\nDNS = 10.2.0.1\n[Peer]\nPublicKey = \(key())\nAllowedIPs = 0.0.0.0/0\nEndpoint = 127.0.0.1:9\n".utf8)

    try await VpnTunnel.check(config, helper: helper)
    do {
      try await VpnTunnel.check(Data("PrivateKey = \(secret)".utf8), helper: helper)
      expect(false, "invalid file accepted")
    } catch {
      expect(!error.localizedDescription.contains(secret), "error text quotes the key")
    }

    #if canImport(Security)
    // The keychain this Mac really uses. No bundle id here, so the app's own entry is not touched.
    try VpnConfigStore.save(config)
    let changed = config + Data("# 2\n".utf8)
    try VpnConfigStore.save(changed)
    let stored = try VpnConfigStore.load()
    expect(stored == changed, "keychain returned something else")
    try VpnConfigStore.remove()
    expect((try? VpnConfigStore.load()) == nil, "keychain entry not removed")
    #endif

    let tunnel = VpnTunnel(helper: helper)
    var phases: [String] = []
    tunnel.onChange = { phases.append(tunnel.phase) }
    let route = tunnel.proxyUrl
    expect(route.hasPrefix("socks5://switchshelf:") && !route.hasSuffix(":9"), "no local port")

    try tunnel.start(config: config)
    let connected = await tunnel.waitUntilConnected(seconds: 3)
    expect(!connected && tunnel.phase == "connecting", "claimed a connection without a handshake")
    let waiting = await wait(tunnel, for: "waiting", seconds: 25)
    expect(waiting, "silent server not reported")

    // Restart, then a helper that refuses its input: reported, same route.
    try tunnel.start(config: config)
    try? await Task.sleep(nanoseconds: 1_500_000_000)
    expect(tunnel.phase == "connecting", "a stale report reached the new run")
    try tunnel.start(config: Data("broken".utf8))
    let failed = await wait(tunnel, for: "error", seconds: 5)
    expect(failed, "stopped helper not reported")
    expect(tunnel.proxyUrl == route, "route changed after a failure")

    tunnel.stop()
    expect(tunnel.phase == "off", "stop")
    expect(!phases.contains("connected"), "never connected")
    print("VPN tunnel controller: PASS")
  }
}
