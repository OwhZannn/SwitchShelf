import Foundation

@main
struct SkillArchiveTest {
  static func main() throws {
    let root = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
    func bytes(_ name: String) throws -> Data { try Data(contentsOf: root.appendingPathComponent(name + ".zip")) }
    let valid = try SkillArchive.inspect(bytes("valid"))
    precondition(valid.skills.count == 2)
    precondition(valid.hasClaudeManifest)
    precondition(valid.entries.contains { $0.path == "reference/assets.txt" })
    precondition(valid.skills.contains { $0.markdown.contains("Review facts") })
    for bad in ["traversal", "absolute", "link", "duplicate", "large", "missing", "badcrc", "malformed", "wildcard", "encrypted", "localmismatch"] {
      do {
        _ = try SkillArchive.inspect(bytes(bad))
        fatalError("Unexpectedly accepted " + bad)
      } catch {
        print("PASS rejected " + bad)
      }
    }
    print("PASS valid ZIP with two skills, manifest and inert reference")
  }
}
