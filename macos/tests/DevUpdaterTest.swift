import Foundation
struct AppError: LocalizedError {
  let message: String
  init(_ message: String) { self.message = message }
  var errorDescription: String? { message }
}
func nowMs() -> Int64 { 0 }
struct UpdateState: Codable, Equatable {
  var status: String // "idle" | "checking" | "available" | "up_to_date" | "downloading" | "installing" | "error"
  var currentVersion: String
  var latestVersion: String?
  var hasUpdate: Bool
  var releaseTitle: String?
  var releaseNotes: String?
  var releaseUrl: String?
  var downloadUrl: String?
  var assetName: String?
  var assetSize: Int64?
  var assetSha256: String? = nil
  var buildNotes: [DevBuildNotes]? = nil
  var publishedAt: String?
  var checkedAtMs: Int64?
  var progress: Double
  var message: String?

  static func initial(currentVersion: String) -> UpdateState {
    UpdateState(
      status: "idle",
      currentVersion: currentVersion,
      latestVersion: nil,
      hasUpdate: false,
      releaseTitle: nil,
      releaseNotes: nil,
      releaseUrl: nil,
      downloadUrl: nil,
      assetName: nil,
      assetSize: nil,
      publishedAt: nil,
      checkedAtMs: nil,
      progress: 0,
      message: nil
    )
  }
}

@main struct DevUpdaterTest {
  static func release(_ n: Int, prerelease: Bool = true, draft: Bool = false,
                      name: String = devUpdateAsset, digest: String? = "sha256:" + String(repeating: "a", count: 64),
                      url: String? = nil, size: Int = 200_000) -> [String: Any] {
    var asset: [String: Any] = ["name": name, "state": "uploaded", "size": size, "browser_download_url": url ?? devDownloadURL(build: n)]
    asset["digest"] = digest
    return ["tag_name": "macos-dev-\(n)", "prerelease": prerelease, "draft": draft, "assets": [asset], "body": "notes \(n)"]
  }
  static func main() throws {
    func select(_ items: [[String: Any]]) throws -> UpdateState {
      try selectDevRelease(items, currentBuild: 3001, currentVersion: "0.1.4-dev.3001")
    }
    let normal = try select([release(3002), release(2999), release(4001), release(5001, prerelease: false), release(6001, draft: true)])
    precondition(normal.hasUpdate && normal.latestVersion == "dev.4001" && normal.assetSha256 == String(repeating: "a", count: 64))
    precondition(normal.buildNotes?.map(\.build) == [4001, 3002] && normal.buildNotes?.first?.notes == "notes 4001")
    let onlyOld = try select([release(3001), release(2001)])
    precondition(!onlyOld.hasUpdate && onlyOld.status == "up_to_date")
    precondition(onlyOld.buildNotes?.map(\.build) == [3001])
    let stable = try select([["tag_name":"v99.0.0","prerelease":false,"draft":false], release(5000, prerelease: false)])
    precondition(!stable.hasUpdate)
    let invalid = [release(4001, name: "SwitchShelf-win.zip"), release(4001, digest: nil), release(4001, digest: "bad"),
                   release(4001, url: "https://evil.invalid/archive.zip"), release(4001, size: 1),
                   release(4001, size: 200 * 1024 * 1024)]
    for item in invalid {
      do { _ = try select([release(3002), item]); fatalError("Invalid newest release accepted") }
      catch { /* expected */ }
    }
    precondition(devTagBuild("macos-dev-04001") == nil && devTagBuild("v4001") == nil)
    precondition(devVersionBuild("dev.4001") == 4001 && devVersionBuild("dev.03001") == nil)
    print("PASS: Dev prerelease isolation, newest build selection, no downgrade, missing/invalid SHA, URL, asset and size rejection")
  }
}
