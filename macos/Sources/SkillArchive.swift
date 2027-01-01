import Foundation

/// A package is data, not executable code. Validate the central directory and
/// read only SKILL.md entries to stdout; never extract paths or run package scripts.
struct SkillArchive {
  static let maxArchiveBytes = 64 * 1024 * 1024
  static let maxExpandedBytes = 256 * 1024 * 1024
  static let maxSkillBytes = 128 * 1024
  static let maxEntries = 3000
  static let maxSkills = 40

  struct Failure: LocalizedError {
    let message: String
    var errorDescription: String? { message }
    init(_ message: String) { self.message = message }
  }

  struct Entry {
    let path: String
    let size: Int
    let crc: UInt32
    let directory: Bool
  }

  struct Inspection {
    let entries: [Entry]
    let skills: [(path: String, markdown: String)]
    let hasClaudeManifest: Bool
  }

  private static func reject(_ reason: String) -> Failure { Failure("Skill package: " + reason) }

  /// Only a locally retained, regular, bounded ZIP with the generated name
  /// can be exported. Never accept a link to a different file.
  static func isRetainedPackage(_ url: URL, in folder: URL) -> Bool {
    guard url.deletingLastPathComponent().standardizedFileURL.path == folder.standardizedFileURL.path,
          url.pathExtension == "zip",
          UUID(uuidString: url.deletingPathExtension().lastPathComponent) != nil,
          let info = try? url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]),
          info.isRegularFile == true, info.isSymbolicLink != true,
          let size = info.fileSize, size > 0, size <= maxArchiveBytes else { return false }
    return true
  }


  static func entries(in data: Data) throws -> [Entry] {
    guard data.count >= 22, data.count <= maxArchiveBytes else { throw reject("invalid ZIP size (maximum 64 MiB)") }
    let b = [UInt8](data)
    func u16(_ i: Int) -> Int { Int(b[i]) | (Int(b[i + 1]) << 8) }
    func u32(_ i: Int) -> Int { u16(i) | (u16(i + 2) << 16) }
    let floor = max(0, b.count - 65557)
    var ending: Int?
    for i in stride(from: b.count - 22, through: floor, by: -1) {
      if u32(i) == 0x06054b50 && i + 22 + u16(i + 20) == b.count { ending = i; break }
    }
    guard let end = ending, u16(end + 4) == 0, u16(end + 6) == 0,
          u16(end + 8) == u16(end + 10) else { throw reject("invalid or multi-volume ZIP") }
    let count = u16(end + 10), size = u32(end + 12), start = u32(end + 16)
    guard count > 0, count <= maxEntries, start <= end, size == end - start else { throw reject("unsupported ZIP64 or directory limits") }
    var cursor = start, total = 0
    var seen = Set<String>()
    var regions: [Range<Int>] = []
    var result: [Entry] = []
    for _ in 0..<count {
      guard cursor <= end - 46, u32(cursor) == 0x02014b50 else { throw reject("damaged central directory") }
      let flags = u16(cursor + 8), method = u16(cursor + 10)
      let checksum = u32(cursor + 16)
      let compressed = u32(cursor + 20), expanded = u32(cursor + 24)
      let nameLen = u16(cursor + 28), extraLen = u16(cursor + 30), commentLen = u16(cursor + 32)
      let attributes = u32(cursor + 38), local = u32(cursor + 42)
      let next = cursor + 46 + nameLen + extraLen + commentLen
      guard flags & 0x2041 == 0, method == 0 || method == 8, u16(cursor + 34) == 0,
            nameLen > 0, next <= end, local <= start - 30, u32(local) == 0x04034b50,
            compressed <= maxArchiveBytes, expanded <= 64 * 1024 * 1024,
            expanded <= maxExpandedBytes - total else { throw reject("encrypted, oversized, or unsupported entry") }
      let raw = b[(cursor + 46)..<(cursor + 46 + nameLen)]
      guard let path = String(bytes: raw, encoding: .utf8),
            path.utf8.count <= 512, !path.hasPrefix("/"), !path.hasPrefix("-"),
            !path.contains("\\"), !path.contains(":"), !path.contains("*"), !path.contains("?"),
            !path.contains("["), !path.contains("]"),
            !path.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) })
      else { throw reject("unsafe or unsupported entry path") }
      let directory = path.hasSuffix("/")
      let parts = path.split(separator: "/", omittingEmptySubsequences: false)
      let components = directory ? parts.dropLast() : parts[...]
      guard !components.isEmpty, components.allSatisfy({ !$0.isEmpty && $0 != "." && $0 != ".." && !$0.hasPrefix("-") }),
            seen.insert(path.precomposedStringWithCanonicalMapping.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: "/"))).inserted
      else { throw reject("duplicate or traversal path") }
      let kind = (attributes >> 16) & 0xf000
      guard kind == 0 || (directory ? kind == 0x4000 : kind == 0x8000) else { throw reject("link or special file rejected") }
      if directory && expanded != 0 { throw reject("invalid directory") }

      // Reject disagreement with the local header, including hidden paths.
      let localNameLen = u16(local + 26), localExtraLen = u16(local + 28)
      let dataStart = local + 30 + localNameLen + localExtraLen
      guard localNameLen == nameLen, dataStart <= start, compressed <= start - dataStart,
            b[(local + 30)..<(local + 30 + localNameLen)].elementsEqual(raw),
            u16(local + 6) == flags, u16(local + 8) == method
      else { throw reject("inconsistent local ZIP header") }
      if flags & 8 == 0 {
        guard u32(local + 14) == checksum, u32(local + 18) == compressed, u32(local + 22) == expanded
        else { throw reject("inconsistent entry checksum or size") }
      }
      regions.append(local..<(dataStart + compressed))
      total += expanded
      result.append(Entry(path: path, size: expanded, crc: UInt32(checksum), directory: directory))
      cursor = next
    }
    guard cursor == end else { throw reject("invalid directory size") }
    let sorted = regions.sorted { $0.lowerBound < $1.lowerBound }
    for pair in zip(sorted, sorted.dropFirst()) {
      guard pair.0.upperBound <= pair.1.lowerBound else { throw reject("overlapping ZIP entries") }
    }
    return result
  }

  private static func crc32(_ data: Data) -> UInt32 {
    var crc: UInt32 = 0xffffffff
    for byte in data {
      crc ^= UInt32(byte)
      for _ in 0..<8 { crc = (crc & 1) == 1 ? (crc >> 1) ^ 0xedb88320 : crc >> 1 }
    }
    return crc ^ 0xffffffff
  }

  /// Read one validated literal path with a hard output bound. The archive
  /// is never extracted and no filename is interpolated into a shell.
  private static func readEntry(_ entry: Entry, archive: URL) throws -> Data {
    guard entry.size <= maxSkillBytes else { throw reject("SKILL.md exceeds 128 KiB") }
    let p = Process()
    p.executableURL = URL(fileURLWithPath: "/usr/bin/unzip")
    p.arguments = ["-p", archive.path, entry.path]
    p.environment = ["PATH": "/usr/bin:/bin", "LANG": "en_US.UTF-8"]
    let pipe = Pipe()
    p.standardOutput = pipe
    p.standardError = FileHandle.nullDevice
    try p.run()
    var output = Data()
    while let chunk = try pipe.fileHandleForReading.read(upToCount: 16384), !chunk.isEmpty {
      if output.count + chunk.count > maxSkillBytes || output.count + chunk.count > entry.size {
        p.terminate()
        try? pipe.fileHandleForReading.close()
        p.waitUntilExit()
        throw reject("entry expansion exceeds declared size")
      }
      output.append(chunk)
    }
    p.waitUntilExit()
    guard p.terminationStatus == 0, output.count == entry.size, crc32(output) == entry.crc else { throw reject("entry failed integrity check") }
    return output
  }

  static func inspect(_ data: Data) throws -> Inspection {
    let listing = try entries(in: data)
    let selected = listing.filter { !$0.directory && $0.path.split(separator: "/").last == "SKILL.md" && !$0.path.hasPrefix("__MACOSX/") }
    guard !selected.isEmpty, selected.count <= maxSkills else { throw reject("expected 1–40 SKILL.md files; manifest-only plugins are not supported") }
    let folder = FileManager.default.temporaryDirectory.appendingPathComponent("switchshelf-" + UUID().uuidString, isDirectory: true)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false, attributes: [.posixPermissions: 0o700])
    defer { try? FileManager.default.removeItem(at: folder) }
    let archive = folder.appendingPathComponent("package.zip")
    try data.write(to: archive, options: .atomic)
    try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: archive.path)
    var skills: [(String, String)] = []
    for item in selected {
      let raw = try readEntry(item, archive: archive)
      guard let markdown = String(data: raw, encoding: .utf8), !markdown.contains("\u{0}"),
            !markdown.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw reject("SKILL.md must be valid nonempty UTF-8") }
      skills.append((item.path, markdown))
    }
    let manifest = listing.contains { !$0.directory && ($0.path == ".claude-plugin/plugin.json" || $0.path.hasSuffix("/.claude-plugin/plugin.json")) }
    return Inspection(entries: listing, skills: skills, hasClaudeManifest: manifest)
  }
}
