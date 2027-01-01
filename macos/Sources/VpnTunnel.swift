import Foundation
#if canImport(Security)
import Security
#endif

/// Shown in Settings. Never carries keys, endpoints or the proxy password.
struct VpnState: Codable, Equatable {
  var available: Bool
  var label: String?
  var enabled: Bool
  var phase: String // "off" | "connecting" | "connected" | "waiting" | "error"
  var message: String?
}

/// WebRTC sends UDP past a web view's proxy and can reveal the real IP,
/// so pages routed through the VPN do not get it.
let vpnWebRtcBlockJs = """
(() => { for (const k of ["RTCPeerConnection", "webkitRTCPeerConnection"]) {
  try { Object.defineProperty(window, k, { value: undefined, writable: false, configurable: false }); } catch (e) {}
} })();
"""

/// The imported WireGuard file, in the login keychain of this Mac only.
enum VpnConfigStore {
  #if canImport(Security)
  private static var query: [String: Any] {
    [kSecClass as String: kSecClassGenericPassword,
     kSecAttrService as String: (Bundle.main.bundleIdentifier ?? "SwitchShelf") + ".wireguard",
     kSecAttrAccount as String: "default"]
  }

  static func save(_ config: Data) throws {
    var status = SecItemUpdate(query as CFDictionary, [kSecValueData as String: config] as CFDictionary)
    if status == errSecItemNotFound {
      var item = query
      item[kSecValueData as String] = config
      item[kSecAttrLabel as String] = "SwitchShelf WireGuard configuration"
      status = SecItemAdd(item as CFDictionary, nil)
    }
    guard status == errSecSuccess else { throw AppError("Could not save the VPN configuration in Keychain (\(status))") }
  }

  static func load() throws -> Data {
    var q = query
    q[kSecReturnData as String] = true
    q[kSecMatchLimit as String] = kSecMatchLimitOne
    var out: CFTypeRef?
    let status = SecItemCopyMatching(q as CFDictionary, &out)
    guard status == errSecSuccess, let data = out as? Data else {
      throw AppError(status == errSecItemNotFound
        ? "The VPN configuration is missing from Keychain. Import the .conf file again."
        : "Keychain did not allow reading the VPN configuration (\(status)). Choose Reconnect and allow access.")
    }
    return data
  }

  static func remove() throws {
    let status = SecItemDelete(query as CFDictionary)
    guard status == errSecSuccess || status == errSecItemNotFound else {
      throw AppError("Could not remove the VPN configuration from Keychain (\(status))")
    }
  }
  #endif
}

/// Runs the bundled WireGuard helper (macos/vpn-helper) and exposes it as a
/// local SOCKS5 proxy. The address stays the same for the life of the app, so
/// with the helper stopped or dead the accounts simply cannot connect: there
/// is no other route to fall back to.
@MainActor
final class VpnTunnel {
  let helper: URL?
  let proxyUrl: String
  var onChange: (() -> Void)?
  private(set) var phase = "off"
  private(set) var message: String?

  private let port: UInt16
  private let password = UUID().uuidString + UUID().uuidString
  private var process: Process?
  private var input: FileHandle?
  private var generation = 0
  private var startedAt = Date()

  init(helper: URL?) {
    self.helper = helper
    // Port 9 (discard) is closed: no free port means no connection.
    port = VpnTunnel.freeLoopbackPort() ?? 9
    proxyUrl = "socks5://switchshelf:\(password)@127.0.0.1:\(port)"
  }

  func start(config: Data) throws {
    stop()
    guard let helper else { throw AppError("This build does not include the VPN component") }
    let run = generation
    let p = Process(), stdin = Pipe(), stdout = Pipe()
    p.executableURL = helper
    p.arguments = ["run"]
    p.environment = [:]
    p.standardInput = stdin
    p.standardOutput = stdout
    p.standardError = FileHandle.nullDevice
    stdout.fileHandleForReading.readabilityHandler = { [weak self] handle in
      let chunk = handle.availableData
      if chunk.isEmpty { handle.readabilityHandler = nil; return }
      let lines = String(decoding: chunk, as: UTF8.self).split(separator: "\n").map(String.init)
      Task { @MainActor [weak self] in self?.report(lines, run: run) }
    }
    p.terminationHandler = { [weak self] _ in
      Task { @MainActor [weak self] in self?.ended(run: run) }
    }
    startedAt = Date()
    set("connecting", nil)
    do { try p.run() } catch {
      set("error", "The VPN component could not start")
      throw AppError("The VPN component could not start")
    }
    process = p
    let writer = stdin.fileHandleForWriting
    input = writer
    var payload = Data("\(port) switchshelf \(password) \(config.count)\n".utf8)
    payload.append(config)
    VpnTunnel.send(payload, to: writer)
  }

  /// Closing stdin is what ends the helper; it also happens if the app dies.
  func stop() {
    generation += 1
    try? input?.close()
    input = nil
    if let process, process.isRunning { process.terminate() }
    process = nil
    set("off", nil)
  }

  func fail(_ text: String) {
    stop()
    set("error", text)
  }

  func waitUntilConnected(seconds: Int) async -> Bool {
    for _ in 0..<(seconds * 5) {
      if phase != "connecting" { break }
      try? await Task.sleep(nanoseconds: 200_000_000)
    }
    return phase == "connected"
  }

  /// Validates without starting anything. The helper owns the rules and only
  /// answers with fixed texts, never with file contents.
  nonisolated static func check(_ config: Data, helper: URL) async throws {
    try await Task.detached {
      let p = Process(), stdin = Pipe(), stdout = Pipe()
      p.executableURL = helper
      p.arguments = ["check"]
      p.environment = [:]
      p.standardInput = stdin
      p.standardOutput = stdout
      p.standardError = FileHandle.nullDevice
      do { try p.run() } catch { throw AppError("The VPN component could not start") }
      send(config, to: stdin.fileHandleForWriting, close: true)
      let answer = String(decoding: stdout.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
        .trimmingCharacters(in: .whitespacesAndNewlines)
      p.waitUntilExit()
      guard p.terminationStatus == 0 else {
        throw AppError("This .conf cannot be used: " + (answer.isEmpty ? "the check failed" : answer))
      }
    }.value
  }

  private func report(_ lines: [String], run: Int) {
    guard run == generation else { return }
    for line in lines {
      if line.hasPrefix("error ") { set("error", "VPN stopped: " + line.dropFirst(6)); return }
      guard line.hasPrefix("handshake "), let at = TimeInterval(line.dropFirst(10)) else { continue }
      // WireGuard renews the handshake about every two minutes.
      if at > 0, Date().timeIntervalSince1970 - at < 180 {
        set("connected", nil)
      } else if Date().timeIntervalSince(startedAt) > 20 {
        set("waiting", "No answer from the VPN server. Accounts stay blocked until it answers.")
      }
    }
  }

  private func ended(run: Int) {
    guard run == generation else { return }
    process = nil
    input = nil
    if phase != "error" { set("error", "The VPN component stopped. Accounts stay blocked; choose Reconnect.") }
  }

  private func set(_ next: String, _ text: String?) {
    guard next != phase || text != message else { return }
    phase = next
    message = text
    onChange?()
  }

  private nonisolated static func send(_ data: Data, to handle: FileHandle, close: Bool = false) {
    #if canImport(Darwin)
    // A helper that already exited must not take the app down with SIGPIPE.
    _ = fcntl(handle.fileDescriptor, F_SETNOSIGPIPE, 1)
    #endif
    DispatchQueue.global(qos: .userInitiated).async {
      try? handle.write(contentsOf: data)
      if close { try? handle.close() }
    }
  }

  private static func freeLoopbackPort() -> UInt16? {
    #if canImport(Darwin)
    let fd = socket(AF_INET, SOCK_STREAM, 0)
    #else
    let fd = socket(AF_INET, Int32(SOCK_STREAM.rawValue), 0)
    #endif
    guard fd >= 0 else { return nil }
    defer { close(fd) }
    var addr = sockaddr_in()
    addr.sin_family = sa_family_t(AF_INET)
    addr.sin_addr.s_addr = inet_addr("127.0.0.1")
    var length = socklen_t(MemoryLayout<sockaddr_in>.size)
    let ok = withUnsafeMutablePointer(to: &addr) {
      $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
        bind(fd, $0, length) == 0 && getsockname(fd, $0, &length) == 0
      }
    }
    return ok ? UInt16(bigEndian: addr.sin_port) : nil
  }
}
