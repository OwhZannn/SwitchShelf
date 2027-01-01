import AppKit
import CryptoKit
import Foundation

// Separate public prerelease channel. Never falls through to the production updater.
let devUpdateRepo = "OwhZannn/SwitchShelf"
let devUpdateAsset = "SwitchShelf-dev-macOS-arm64.zip"
let devUpdateBundleId = "com.fallahibagaskara.switchshelf.dev"
private let maxDevUpdateBytes: Int64 = 128 * 1024 * 1024

/// What one Dev build changed, as published with its release.
struct DevBuildNotes: Codable, Equatable {
  var build: Int
  var notes: String
}

func devBuildNumber(_ bundle: Bundle = .main) -> Int? {
  guard bundle.bundleIdentifier == devUpdateBundleId,
        let raw = bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String,
        let number = Int(raw), number >= 1000 else { return nil }
  return number
}

func devTagBuild(_ tag: String) -> Int? {
  let prefix = "macos-dev-"
  guard tag.hasPrefix(prefix), let n = Int(tag.dropFirst(prefix.count)), n >= 1000,
        tag == prefix + String(n) else { return nil }
  return n
}

func devVersionBuild(_ version: String?) -> Int? {
  guard let version, version.hasPrefix("dev."), let n = Int(version.dropFirst(4)),
        n >= 1000, version == "dev." + String(n) else { return nil }
  return n
}

func devDownloadURL(build: Int) -> String {
  "https://github.com/\(devUpdateRepo)/releases/download/macos-dev-\(build)/\(devUpdateAsset)"
}

func selectDevRelease(_ releases: [[String: Any]], currentBuild: Int, currentVersion: String) throws -> UpdateState {
  var state = UpdateState.initial(currentVersion: currentVersion)
  state.checkedAtMs = nowMs()
  let candidates = releases.compactMap { r -> (Int, [String: Any])? in
    guard r["prerelease"] as? Bool == true, r["draft"] as? Bool == false,
          let tag = r["tag_name"] as? String, let build = devTagBuild(tag), build > currentBuild else { return nil }
    return (build, r)
  }
  // Every build the user has not installed yet, newest first; when there is
  // none, the installed build, so its changes can still be read afterwards.
  let published = releases.compactMap { r -> DevBuildNotes? in
    guard r["prerelease"] as? Bool == true, r["draft"] as? Bool == false,
          let tag = r["tag_name"] as? String, let build = devTagBuild(tag),
          let body = r["body"] as? String, !body.isEmpty else { return nil }
    return DevBuildNotes(build: build, notes: String(body.prefix(8000)))
  }
  state.buildNotes = Array(published
    .filter { candidates.isEmpty ? $0.build == currentBuild : $0.build > currentBuild }
    .sorted { $0.build > $1.build }.prefix(10))
  guard let (build, release) = candidates.max(by: { $0.0 < $1.0 }) else {
    state.status = "up_to_date"
    state.message = "No newer macOS Dev build was found."
    return state
  }
  let expectedURL = devDownloadURL(build: build)
  guard let assets = release["assets"] as? [[String: Any]],
        let asset = assets.first(where: { $0["name"] as? String == devUpdateAsset }),
        asset["state"] as? String == "uploaded",
        let url = asset["browser_download_url"] as? String,
        url.lowercased() == expectedURL.lowercased(),
        let size = (asset["size"] as? NSNumber)?.int64Value, size >= 100_000, size <= maxDevUpdateBytes,
        let digest = parseGithubSha256Digest(asset["digest"] as? String)
  else { throw AppError("Newest Dev release has no valid ARM64 ZIP with a GitHub SHA-256 digest; update stopped.") }
  state.status = "available"
  state.hasUpdate = true
  state.latestVersion = "dev.\(build)"
  state.downloadUrl = expectedURL
  state.assetName = devUpdateAsset
  state.assetSize = size
  state.assetSha256 = digest
  state.releaseTitle = release["name"] as? String ?? "SwitchShelf macOS Dev \(build)"
  state.releaseNotes = release["body"] as? String
  state.releaseUrl = "https://github.com/\(devUpdateRepo)/releases/tag/macos-dev-\(build)"
  state.publishedAt = release["published_at"] as? String
  state.message = "New macOS Dev build \(build) available. Update & Restart when ready."
  return state
}

func fetchDevGithubRelease(currentBuild: Int?, currentVersion: String) async -> UpdateState {
  var state = UpdateState.initial(currentVersion: currentVersion)
  state.checkedAtMs = nowMs()
  guard let currentBuild else {
    state.status = "error"
    state.message = "This local Dev build has no CI build number. Install a published Dev DMG once."
    return state
  }
  do {
    let url = URL(string: "https://api.github.com/repos/\(devUpdateRepo)/releases?per_page=100")!
    var request = URLRequest(url: url, timeoutInterval: 20)
    request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
    request.setValue("SwitchShelf-Dev/\(currentBuild)", forHTTPHeaderField: "User-Agent")
    let session = makeUpdaterSession(timeout: 20, development: true)
    defer { session.invalidateAndCancel() }
    let (data, response) = try await session.data(for: request)
    guard (response as? HTTPURLResponse)?.statusCode == 200, data.count <= 8 * 1024 * 1024,
          let releases = try JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
      throw AppError("Could not read the macOS Dev release feed (HTTP \((response as? HTTPURLResponse)?.statusCode ?? 0)).")
    }
    return try selectDevRelease(releases, currentBuild: currentBuild, currentVersion: currentVersion)
  } catch {
    state.status = "error"
    state.message = "Dev update check failed: \(error.localizedDescription)"
    return state
  }
}

private func runDevTool(_ executable: String, _ arguments: [String]) throws {
  let process = Process()
  process.executableURL = URL(fileURLWithPath: executable)
  process.arguments = arguments
  process.standardOutput = FileHandle.nullDevice
  process.standardError = FileHandle.nullDevice
  try process.run()
  process.waitUntilExit()
  guard process.terminationStatus == 0 else { throw AppError("Update validation failed (\(URL(fileURLWithPath: executable).lastPathComponent)).") }
}

func prepareDevAutoUpdate(
  state: UpdateState, currentBuild: Int?, currentVersion: String,
  onProgress: @escaping @Sendable (String, Double, String) -> Void
) async throws -> (scriptArgs: [String], targetAppPath: String) {
  guard let currentBuild, let build = devVersionBuild(state.latestVersion), build > currentBuild,
        state.hasUpdate, let rawURL = state.downloadUrl, rawURL == devDownloadURL(build: build),
        let url = URL(string: rawURL), let size = state.assetSize, size >= 100_000, size <= maxDevUpdateBytes,
        let expectedDigest = parseGithubSha256Digest(state.assetSha256) else {
    throw AppError("Invalid Dev update metadata; check for updates again.")
  }
  let fm = FileManager.default
  let target = Bundle.main.bundleURL.standardizedFileURL
  let parent = target.deletingLastPathComponent()
  guard Bundle.main.bundleIdentifier == devUpdateBundleId, target.pathExtension == "app",
        !target.path.hasPrefix("/Volumes/"), !target.path.contains("/AppTranslocation/"),
        target.resolvingSymlinksInPath().path == target.path,
        fm.isWritableFile(atPath: parent.path) else {
    throw AppError("Install SwitchShelf Dev.app in a writable Applications folder first. No production app will be replaced.")
  }
  let workDir = fm.temporaryDirectory.appendingPathComponent("switchshelf-dev-update-\(UUID().uuidString)", isDirectory: true)
  try fm.createDirectory(at: workDir, withIntermediateDirectories: false, attributes: [.posixPermissions: 0o700])
  var prepared = false
  defer { if !prepared { try? fm.removeItem(at: workDir) } }
  let zip = workDir.appendingPathComponent("update.zip")
  let extract = workDir.appendingPathComponent("extracted", isDirectory: true)
  try fm.createDirectory(at: extract, withIntermediateDirectories: false)
  onProgress("downloading", 0.05, "Downloading macOS Dev ARM64 update…")
  let received = try await downloadViaURLSession(url: url, zipFile: zip, expectedSize: size,
    currentVersion: currentVersion, maxBytes: size, development: true, onProgress: onProgress)
  guard received == size else { throw AppError("Dev update size does not match GitHub metadata.") }
  onProgress("installing", 0.84, "Verifying GitHub SHA-256…")
  let digest = SHA256.hash(data: try Data(contentsOf: zip, options: .mappedIfSafe)).map { String(format: "%02x", $0) }.joined()
  guard digest == expectedDigest else { throw AppError("Dev update SHA-256 mismatch; installation stopped.") }
  // Only extract after GitHub's authenticated release metadata and byte digest match.
  try runDevTool("/usr/bin/ditto", ["-xk", zip.path, extract.path])
  let app = extract.appendingPathComponent("SwitchShelf Dev.app", isDirectory: true)
  guard app.resolvingSymlinksInPath().path == extract.resolvingSymlinksInPath().appendingPathComponent("SwitchShelf Dev.app").path,
        let bundle = Bundle(url: app), bundle.bundleIdentifier == devUpdateBundleId,
        devBuildNumber(bundle) == build else { throw AppError("Dev update bundle/channel/build mismatch.") }
  let binary = app.appendingPathComponent("Contents/MacOS/MuseSwitcher")
  guard fm.isExecutableFile(atPath: binary.path) else { throw AppError("Dev update executable is missing.") }
  let file = try FileHandle(forReadingFrom: binary)
  defer { try? file.close() }
  let header = try file.read(upToCount: 8)
  guard header == Data([0xcf,0xfa,0xed,0xfe,0x0c,0x00,0x00,0x01]) else {
    throw AppError("Dev update executable is not an ARM64 Mach-O.")
  }
  try runDevTool("/usr/bin/codesign", ["--verify", "--deep", "--strict", app.path])
  onProgress("installing", 0.96, "Verified Dev bundle. Preparing restart…")
  prepared = true
  return ([String(ProcessInfo.processInfo.processIdentifier), app.path, target.path, workDir.path], target.path)
}

// No sudo, no quarantine removal, no stable-app fallback. A sibling staging
// directory keeps renames on one volume and retains the previous app for recovery.
func spawnDevSwapAndRelaunchHelper(scriptArgs: [String]) throws {
  guard scriptArgs.count == 4 else { throw AppError("Invalid Dev update helper arguments.") }
  let script = """
  set -eu
  pid="$1"; new="$2"; target="$3"; work="$4"
  for _ in $(/usr/bin/seq 1 160); do
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    sleep 0.15
  done
  if kill -0 "$pid" 2>/dev/null; then exit 1; fi
  test -d "$target" && test ! -L "$target"
  test "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$target/Contents/Info.plist")" = "com.fallahibagaskara.switchshelf.dev"
  parent="$(/usr/bin/dirname "$target")"
  stage="$(/usr/bin/mktemp -d "$parent/.switchshelf-dev-update.XXXXXX")"
  /usr/bin/ditto "$new" "$stage/new.app"
  /usr/bin/codesign --verify --deep --strict "$stage/new.app"
  /bin/mv "$target" "$stage/previous.app"
  if ! /bin/mv "$stage/new.app" "$target"; then
    /bin/mv "$stage/previous.app" "$target"
    /usr/bin/open "$target" || true
    exit 1
  fi
  if ! /usr/bin/open -n "$target"; then
    /bin/mv "$target" "$stage/failed.app"
    /bin/mv "$stage/previous.app" "$target"
    /usr/bin/open "$target" || true
    exit 1
  fi
  /bin/rm -rf "$work"
  printf 'Previous Dev bundle retained at %s/previous.app\\n' "$stage"
  """
  let helper = URL(fileURLWithPath: scriptArgs[3]).appendingPathComponent("swap.sh")
  try script.write(to: helper, atomically: true, encoding: .utf8)
  try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: helper.path)
  let logDir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Logs/SwitchShelfDev", isDirectory: true)
  try FileManager.default.createDirectory(at: logDir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
  let log = logDir.appendingPathComponent("updater.log")
  let launcher = Process()
  launcher.executableURL = URL(fileURLWithPath: "/bin/sh")
  launcher.arguments = ["-c", "/usr/bin/nohup /bin/sh \"$1\" \"$2\" \"$3\" \"$4\" \"$5\" </dev/null >>\"$6\" 2>&1 &", "dev-updater", helper.path] + scriptArgs + [log.path]
  launcher.standardInput = FileHandle.nullDevice
  launcher.standardOutput = FileHandle.nullDevice
  launcher.standardError = FileHandle.nullDevice
  try launcher.run()
  launcher.waitUntilExit()
  guard launcher.terminationStatus == 0 else { throw AppError("Could not start Dev update helper.") }
}
