import Compression
import CryptoKit
import Foundation

/// Hot-update file store, same contract as the Android ResPackStore: download into the app sandbox, write to disk,
/// check file hashes, seal a version directory and let the lazy-bundle loader read it.
/// All trust decisions (signatures of index and manifest, rollout, revocation, replay protection, rollback) are made
/// in JS; this class only trusts the paths, sizes and sha256 values JS passes from a manifest it has verified.
///
/// Layout: Documents/<directoryName>/{staging/<version>/…, versions/<version>/…, active}. Documents, because the
/// page builds `file://…/<directoryName>/versions/<version>/` from the sandbox Documents path to read images.
/// `seal` creates a version directory with one rename and writes a `.sealed` record (path, size and sha256 of every
/// file); reads check the record again.
@objc(LNKResPackStore)
public final class ResPackStore: NSObject {
  static let entry = "main.lynx.bundle"
  private static let sealedName = ".sealed"
  private static let maxFileBytes: Int64 = 16 * 1024 * 1024
  // Pack size limit, same as Android; the JS-side total limit should not exceed it.
  private static let maxPackBytes: Int64 = 64 * 1024 * 1024
  private static let maxPackEntries = 1024
  // The module and the loader each hold an instance over the same directory, so they share one lock.
  private static let lock = NSLock()

  private let root: URL
  private var staging: URL { root.appendingPathComponent("staging", isDirectory: true) }
  private var versions: URL { root.appendingPathComponent("versions", isDirectory: true) }
  private var pointer: URL { root.appendingPathComponent("active", isDirectory: false) }
  private let files = FileManager.default

  @objc public init(root: URL? = nil) {
    if let root {
      self.root = root
    } else {
      let documents = NSSearchPathForDirectoriesInDomains(.documentDirectory, .userDomainMask, true).first ?? NSTemporaryDirectory()
      self.root = URL(fileURLWithPath: documents, isDirectory: true).appendingPathComponent(ResPackPlugin.directoryName, isDirectory: true)
    }
    super.init()
  }

  /// Downloads one file into staging; a size or hash mismatch, a redirect or a non-HTTPS URL fails. Returns "ok" or an error string. Blocks the calling thread; not for the main thread.
  /// Incremental (same contract as Android): before any request, a verified copy already in staging is accepted (retries do not download again), then a file
  /// with the same path, size and sha256 in a sealed version is copied (to .part, synced, verified, then renamed); only then is it downloaded. No hard links (old versions get pruned).
  /// progress: bytes received by this request so far (throttled, see ResPackProgressGate), for display only.
  func download(version: Int, url: String, path: String, size: Int64, sha256: String,
                progress: ((Int64, Int64) -> Void)? = nil) -> String {
    guard version > 0, size >= 0, size <= Self.maxFileBytes, Self.isSha(sha256), Self.validPath(path) else { return "bad-args" }
    let target = staging.appendingPathComponent(String(version), isDirectory: true).appendingPathComponent(path)
    guard inside(target, root) else { return "bad-path" }
    guard let address = URL(string: url), address.scheme == "https", let host = address.host, !host.isEmpty,
          address.user == nil, address.password == nil else { return "bad-url" }
    let part = target.deletingLastPathComponent().appendingPathComponent(target.lastPathComponent + ".part")
    defer { try? files.removeItem(at: part) }
    let gate = ResPackProgressGate(sink: progress, total: size)
    // A file already in staging or in a sealed version needs no download: report it complete once.
    if intact(target, within: root, size: size, sha256: sha256) || reuse(path: path, target: target, part: part, size: size, sha256: sha256) {
      gate.finish()
      return "ok"
    }
    do {
      try ensureRoot()
      try files.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
      try? files.removeItem(at: part)
      guard files.createFile(atPath: part.path, contents: nil) else { return "write-failed" }
      let handle = try FileHandle(forWritingTo: part)
      let fetch = PackFetch(limit: size, handle: handle, gate: gate)
      let configuration = URLSessionConfiguration.ephemeral
      configuration.timeoutIntervalForRequest = 60
      configuration.timeoutIntervalForResource = 10 * 60
      configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
      let session = URLSession(configuration: configuration, delegate: fetch, delegateQueue: nil)
      var request = URLRequest(url: address)
      request.httpMethod = "GET"
      session.dataTask(with: request).resume()
      fetch.done.wait()
      session.finishTasksAndInvalidate()
      try? handle.synchronize()
      try? handle.close()
      if let failure = fetch.failure { return failure }
      if fetch.total != size { return "size-mismatch" }
      if Self.hex(fetch.hasher.finalize()) != sha256 { return "hash-mismatch" }
      gate.finish()
      try? files.removeItem(at: target)
      try files.moveItem(at: part, to: target)
      return "ok"
    } catch {
      return "error-" + error.localizedDescription
    }
  }

  /// One file in a pack: offset and size are its byte range in the pack, sha256 comes from the verified manifest.
  struct PackEntry {
    let path: String
    let offset: Int64
    let size: Int64
    let sha256: String
  }

  /// Whole-version pack download (same contract as Android ResPackStore.downloadPack): URL and size checks as in download;
  /// the pack is downloaded to staging/<version>.pack.part, its size and sha256 checked, then each entry (path, offset, size, sha256 derived from the verified manifest)
  /// is cut to staging/<version>/<path>: written to .part, sha256 checked again, synced, renamed. Entries must lie inside the pack and not overlap;
  /// a path that leaves the root (after resolving symlinks) answers "bad-path". Returns "ok", or an error string after deleting the files this call wrote and the pack temp file.
  /// Blocks the calling thread; not for the main thread. JS then calls seal.
  func downloadPack(version: Int, url: String, size: Int64, sha256: String, entries: [PackEntry],
                    progress: ((Int64, Int64) -> Void)? = nil) -> String {
    guard version > 0, size > 0, size <= Self.maxPackBytes, Self.isSha(sha256) else { return "bad-args" }
    if let problem = checkEntries(version: version, size: size, entries: entries) { return problem }
    let pack = staging.appendingPathComponent("\(version).pack.part", isDirectory: false)
    guard inside(pack, root) else { return "bad-path" }
    guard let address = URL(string: url), address.scheme == "https", let host = address.host, !host.isEmpty,
          address.user == nil, address.password == nil else { return "bad-url" }
    defer { try? files.removeItem(at: pack) }
    do {
      try ensureRoot()
      try files.createDirectory(at: staging, withIntermediateDirectories: true)
      try? files.removeItem(at: pack)
      guard files.createFile(atPath: pack.path, contents: nil) else { return "write-failed" }
      let handle = try FileHandle(forWritingTo: pack)
      let gate = ResPackProgressGate(sink: progress, total: size)
      let fetch = PackFetch(limit: size, handle: handle, gate: gate)
      let configuration = URLSessionConfiguration.ephemeral
      configuration.timeoutIntervalForRequest = 60
      configuration.timeoutIntervalForResource = 15 * 60
      configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
      let session = URLSession(configuration: configuration, delegate: fetch, delegateQueue: nil)
      var request = URLRequest(url: address)
      request.httpMethod = "GET"
      session.dataTask(with: request).resume()
      fetch.done.wait()
      session.finishTasksAndInvalidate()
      try? handle.synchronize()
      try? handle.close()
      if let failure = fetch.failure { return failure }
      if fetch.total != size { return "size-mismatch" }
      if Self.hex(fetch.hasher.finalize()) != sha256 { return "hash-mismatch" }
      gate.finish()
      return unpack(version: version, pack: pack, entries: entries)
    } catch {
      return "error-" + error.localizedDescription
    }
  }

  /// Compressed pack download (raw deflate, same contract as Android ResPackStore.downloadPackDeflated):
  /// downloads pack.z (raw deflate, RFC 1951) to staging/<version>.packz.part, checks its size and sha256 (from the verified packz.json),
  /// inflates it as a stream with the Compression framework to staging/<version>.pack.part, aborting once over size, checks the pack's size and sha256 (from pack.json),
  /// then splits it by entries (as downloadPack). Progress counts compressed bytes. Returns an error string on failure; both temp files are always deleted. Blocks the calling thread.
  func downloadPackDeflated(version: Int, url: String, packedSize: Int64, packedSha256: String, size: Int64, sha256: String,
                            entries: [PackEntry], progress: ((Int64, Int64) -> Void)? = nil) -> String {
    guard version > 0, packedSize > 0, packedSize <= Self.maxPackBytes, Self.isSha(packedSha256),
          size > 0, size <= Self.maxPackBytes, Self.isSha(sha256) else { return "bad-args" }
    if let problem = checkEntries(version: version, size: size, entries: entries) { return problem }
    let packed = staging.appendingPathComponent("\(version).packz.part", isDirectory: false)
    let pack = staging.appendingPathComponent("\(version).pack.part", isDirectory: false)
    guard inside(packed, root), inside(pack, root) else { return "bad-path" }
    guard let address = URL(string: url), address.scheme == "https", let host = address.host, !host.isEmpty,
          address.user == nil, address.password == nil else { return "bad-url" }
    defer {
      try? files.removeItem(at: packed)
      try? files.removeItem(at: pack)
    }
    do {
      try ensureRoot()
      try files.createDirectory(at: staging, withIntermediateDirectories: true)
      try? files.removeItem(at: packed)
      guard files.createFile(atPath: packed.path, contents: nil) else { return "write-failed" }
      let handle = try FileHandle(forWritingTo: packed)
      let gate = ResPackProgressGate(sink: progress, total: packedSize)
      let fetch = PackFetch(limit: packedSize, handle: handle, gate: gate)
      let configuration = URLSessionConfiguration.ephemeral
      configuration.timeoutIntervalForRequest = 60
      configuration.timeoutIntervalForResource = 15 * 60
      configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
      let session = URLSession(configuration: configuration, delegate: fetch, delegateQueue: nil)
      var request = URLRequest(url: address)
      request.httpMethod = "GET"
      session.dataTask(with: request).resume()
      fetch.done.wait()
      session.finishTasksAndInvalidate()
      try? handle.synchronize()
      try? handle.close()
      if let failure = fetch.failure { return failure }
      if fetch.total != packedSize { return "size-mismatch" }
      if Self.hex(fetch.hasher.finalize()) != packedSha256 { return "hash-mismatch" }
      gate.finish()
      if let failure = Self.inflate(source: packed, target: pack, limit: size) { return failure }
      guard Self.fileSha(pack) == sha256 else { return "hash-mismatch" }
      return unpack(version: version, pack: pack, entries: entries)
    } catch {
      return "error-" + error.localizedDescription
    }
  }

  /// Inflates raw deflate from source into target and syncs it; output over or under limit, an unfinished stream or corrupt data answer an error string, success nil.
  static func inflate(source: URL, target: URL, limit: Int64) -> String? {
    let files = FileManager.default
    try? files.removeItem(at: target)
    guard files.createFile(atPath: target.path, contents: nil),
          let input = try? FileHandle(forReadingFrom: source),
          let output = try? FileHandle(forWritingTo: target) else { return "write-failed" }
    defer {
      try? input.close()
      try? output.close()
    }
    let chunk = 64 * 1024
    let destination = UnsafeMutablePointer<UInt8>.allocate(capacity: chunk)
    defer { destination.deallocate() }
    let stream = UnsafeMutablePointer<compression_stream>.allocate(capacity: 1)
    defer { stream.deallocate() }
    // COMPRESSION_ZLIB is raw deflate (RFC 1951, no zlib header or trailer).
    guard compression_stream_init(stream, COMPRESSION_STREAM_DECODE, COMPRESSION_ZLIB) == COMPRESSION_STATUS_OK else { return "inflate-failed" }
    defer { compression_stream_destroy(stream) }
    var total: Int64 = 0
    var finished = false
    var source = Data()
    var atEnd = false
    while !finished {
      if source.isEmpty && !atEnd {
        source = input.readData(ofLength: chunk)
        if source.isEmpty { atEnd = true }
      }
      let status: compression_status = source.withUnsafeBytes { (raw: UnsafeRawBufferPointer) -> compression_status in
        stream.pointee.src_ptr = raw.bindMemory(to: UInt8.self).baseAddress ?? UnsafePointer(destination)
        stream.pointee.src_size = raw.count
        stream.pointee.dst_ptr = destination
        stream.pointee.dst_size = chunk
        let flags = atEnd ? Int32(COMPRESSION_STREAM_FINALIZE.rawValue) : 0
        let result = compression_stream_process(stream, flags)
        let consumed = raw.count - stream.pointee.src_size
        source.removeFirst(consumed)
        return result
      }
      let produced = chunk - stream.pointee.dst_size
      if produced > 0 {
        total += Int64(produced)
        if total > limit { return "too-large" }
        output.write(Data(bytes: destination, count: produced))
      }
      switch status {
      case COMPRESSION_STATUS_END: finished = true
      case COMPRESSION_STATUS_OK:
        // Input exhausted, no new output, and not finished: a truncated stream.
        if atEnd && source.isEmpty && produced == 0 { return "inflate-truncated" }
      default: return "inflate-failed"
      }
    }
    try? output.synchronize()
    return total == limit ? nil : "size-mismatch"
  }

  /// Entry check: valid unique paths, well-formed sizes and hashes, inside [0, size), no overlap once sorted by offset, every target under the root.
  private func checkEntries(version: Int, size: Int64, entries: [PackEntry]) -> String? {
    guard !entries.isEmpty, entries.count <= Self.maxPackEntries, Set(entries.map(\.path)).count == entries.count else { return "bad-args" }
    for entry in entries {
      guard Self.validPath(entry.path), entry.size >= 0, entry.size <= Self.maxFileBytes, Self.isSha(entry.sha256),
            entry.offset >= 0, entry.offset <= size - entry.size else { return "bad-args" }
    }
    let sorted = entries.sorted { $0.offset < $1.offset }
    for index in sorted.indices.dropFirst() where sorted[index - 1].offset + sorted[index - 1].size > sorted[index].offset {
      return "bad-args"
    }
    let directory = staging.appendingPathComponent(String(version), isDirectory: true)
    if entries.contains(where: { !inside(directory.appendingPathComponent($0.path), root) }) { return "bad-path" }
    return nil
  }

  /// Cuts a pack whose hash is already checked into staging/<version>/ by entries: each file is written to .part, its sha256 checked, synced and renamed. Any failure deletes the files written so far.
  func unpack(version: Int, pack: URL, entries: [PackEntry]) -> String {
    let packSize = Int64((try? pack.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? -1)
    if let problem = checkEntries(version: version, size: packSize, entries: entries) { return problem }
    let directory = staging.appendingPathComponent(String(version), isDirectory: true)
    var written: [URL] = []
    var success = false
    defer { if !success { for url in written { try? files.removeItem(at: url) } } }
    do {
      let source = try FileHandle(forReadingFrom: pack)
      defer { try? source.close() }
      for entry in entries {
        let target = directory.appendingPathComponent(entry.path)
        // The parent directory may be new: check the resolved path again (an existing symlink must not lead writes outside the root).
        try files.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        guard inside(target, root) else { return "bad-path" }
        let part = target.deletingLastPathComponent().appendingPathComponent(target.lastPathComponent + ".part")
        try? files.removeItem(at: part)
        written.append(part)
        guard files.createFile(atPath: part.path, contents: nil) else { return "write-failed" }
        let output = try FileHandle(forWritingTo: part)
        var hasher = SHA256()
        var left = entry.size
        do {
          defer { try? output.close() }
          try source.seek(toOffset: UInt64(entry.offset))
          while left > 0 {
            guard let chunk = try source.read(upToCount: Int(min(Int64(64 * 1024), left))), !chunk.isEmpty else { break }
            hasher.update(data: chunk)
            try output.write(contentsOf: chunk)
            left -= Int64(chunk.count)
          }
          try? output.synchronize()
        }
        if left != 0 { return "size-mismatch" }
        if Self.hex(hasher.finalize()) != entry.sha256 { return "hash-mismatch" }
        try? files.removeItem(at: target)
        written.append(target)
        do { try files.moveItem(at: part, to: target) } catch { return "rename-failed" }
      }
      success = true
      return "ok"
    } catch {
      return "error-" + error.localizedDescription
    }
  }

  /// Seals staging/<version> into versions/<version> only when it holds exactly `paths` (all verified by download).
  func seal(version: Int, paths: [String]) -> String {
    Self.lock.lock(); defer { Self.lock.unlock() }
    guard version > 0, !paths.isEmpty, paths.allSatisfy(Self.validPath), Set(paths).count == paths.count else { return "bad-args" }
    let source = staging.appendingPathComponent(String(version), isDirectory: true)
    let onDisk = listFiles(source)
    guard Set(onDisk) == Set(paths), paths.contains(Self.entry) else { return "file-set-mismatch" }
    do {
      // Seal record: one "path TAB size TAB sha256" line per file. Paths contain no TAB or newline (validPath).
      var lines: [String] = []
      for path in paths {
        let file = source.appendingPathComponent(path)
        let data = try Data(contentsOf: file, options: .mappedIfSafe)
        lines.append("\(path)\t\(data.count)\t\(Self.hex(SHA256.hash(data: data)))")
      }
      try lines.joined(separator: "\n").write(to: source.appendingPathComponent(Self.sealedName), atomically: true, encoding: .utf8)
      try files.createDirectory(at: versions, withIntermediateDirectories: true)
      let destination = versions.appendingPathComponent(String(version), isDirectory: true)
      if files.fileExists(atPath: destination.path) {
        do { try files.removeItem(at: destination) } catch { return "replace-failed" }
      }
      do { try files.moveItem(at: source, to: destination) } catch { return "rename-failed" }
      return "ok"
    } catch {
      return "error-" + error.localizedDescription
    }
  }

  /// 0 = the version built into the app (the loader fails when the app bundle has none). A version that is missing or not sealed leaves the pointer and answers "not-sealed".
  func setActive(version: Int) -> String {
    Self.lock.lock(); defer { Self.lock.unlock() }
    guard version >= 0 else { return "bad-args" }
    if version == 0 {
      try? files.removeItem(at: pointer)
      return "ok"
    }
    let marker = versions.appendingPathComponent(String(version), isDirectory: true).appendingPathComponent(Self.sealedName)
    var isDirectory: ObjCBool = false
    guard files.fileExists(atPath: marker.path, isDirectory: &isDirectory), !isDirectory.boolValue else { return "not-sealed" }
    do {
      try ensureRoot()
      // atomically: write a temp file, then rename, like Android's active.tmp.
      try String(version).write(to: pointer, atomically: true, encoding: .utf8)
      return "ok"
    } catch {
      return "error-" + error.localizedDescription
    }
  }

  /// Keeps only the versions in keep; removes the others and all of staging.
  func prune(keep: [Int]) -> String {
    Self.lock.lock(); defer { Self.lock.unlock() }
    let wanted = Set(keep.map(String.init))
    for child in (try? files.contentsOfDirectory(at: versions, includingPropertiesForKeys: nil)) ?? [] where !wanted.contains(child.lastPathComponent) {
      try? files.removeItem(at: child)
    }
    try? files.removeItem(at: staging)
    return "ok"
  }

  /// Bytes of the active version's entry; nil when missing, not sealed or not matching its seal record.
  @objc public func readActiveEntry() -> Data? { readActiveFile(Self.entry) }

  /// Bytes of one file of the active sealed version (the entry, or for example the call plugin's web SDK `static/rtc/…`), checked against the seal record's size and sha256;
  /// nil when missing, not sealed, an invalid path, outside the version directory, a symlink or not matching (callers fall back to the app bundle). Same as Android readActiveFile.
  @objc public func readActiveFile(_ path: String) -> Data? {
    Self.lock.lock(); defer { Self.lock.unlock() }
    guard Self.validPath(path),
          let text = try? String(contentsOf: pointer, encoding: .utf8),
          let version = Int(text.trimmingCharacters(in: .whitespacesAndNewlines)), version > 0 else { return nil }
    let directory = versions.appendingPathComponent(String(version), isDirectory: true)
    guard let record = try? String(contentsOf: directory.appendingPathComponent(Self.sealedName), encoding: .utf8) else { return nil }
    guard let fields = record.split(separator: "\n").map({ $0.split(separator: "\t", omittingEmptySubsequences: false) })
      .first(where: { $0.count == 3 && String($0[0]) == path }) else { return nil }
    let file = directory.appendingPathComponent(path)
    guard inside(file, directory),
          let values = try? file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey]),
          values.isRegularFile == true, values.isSymbolicLink != true,
          let bytes = try? Data(contentsOf: file),
          Int64(fields[1]) == Int64(bytes.count), Self.hex(SHA256.hash(data: bytes)) == String(fields[2]) else { return nil }
    return bytes
  }

  /// The res-hot directory is excluded from iCloud / iTunes backup (it can be downloaded again at any time).
  private func ensureRoot() throws {
    if !files.fileExists(atPath: root.path) {
      try files.createDirectory(at: root, withIntermediateDirectories: true)
      var excluded = URLResourceValues()
      excluded.isExcludedFromBackup = true
      var url = root
      try? url.setResourceValues(excluded)
    }
  }

  /// The file is inside base (symlinks resolved), a regular file (not a link), with the right size and sha256.
  private func intact(_ file: URL, within base: URL, size: Int64, sha256: String) -> Bool {
    guard inside(file, base),
          let values = try? file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]),
          values.isRegularFile == true, values.isSymbolicLink != true, Int64(values.fileSize ?? -1) == size,
          let digest = Self.fileSha(file) else { return false }
    return digest == sha256
  }

  /// Copies a file with the same path, size and sha256 from a sealed version (one with .sealed, the active one included) into staging. False when none works; the caller then downloads.
  private func reuse(path: String, target: URL, part: URL, size: Int64, sha256: String) -> Bool {
    let children = (try? files.contentsOfDirectory(at: versions, includingPropertiesForKeys: nil)) ?? []
    let sealed = children.filter { files.fileExists(atPath: $0.appendingPathComponent(Self.sealedName).path) }
      .sorted { (Int($0.lastPathComponent) ?? 0) > (Int($1.lastPathComponent) ?? 0) }
    for directory in sealed {
      let source = directory.appendingPathComponent(path)
      guard intact(source, within: versions, size: size, sha256: sha256) else { continue }
      do {
        try ensureRoot()
        try files.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? files.removeItem(at: part)
        try files.copyItem(at: source, to: part)
        let handle = try FileHandle(forWritingTo: part)
        try? handle.synchronize()
        try? handle.close()
        guard intact(part, within: root, size: size, sha256: sha256) else { try? files.removeItem(at: part); continue }
        try? files.removeItem(at: target)
        try files.moveItem(at: part, to: target)
        return true
      } catch {
        try? files.removeItem(at: part)
      }
    }
    return false
  }

  /// Whether file is inside base, judged on paths with symlinks resolved (as Android canonicalPath).
  private func inside(_ file: URL, _ base: URL) -> Bool {
    guard let parent = Self.realPath(base), let child = Self.realPath(file) else { return false }
    return child.hasPrefix(parent + "/")
  }

  /// realpath: resolves every symlink of the deepest existing ancestor and appends the missing rest unchanged (resolvingSymlinksInPath does not resolve paths that do not exist).
  private static func realPath(_ url: URL) -> String? {
    var existing = url.standardizedFileURL.path
    var rest: [String] = []
    while true {
      if let resolved = realpath(existing, nil) {
        defer { free(resolved) }
        return ([String(cString: resolved)] + rest.reversed()).joined(separator: "/")
      }
      let current = existing as NSString
      let parent = current.deletingLastPathComponent
      if parent == existing || parent.isEmpty { return nil }
      rest.append(current.lastPathComponent)
      existing = parent
    }
  }

  private static func fileSha(_ url: URL) -> String? {
    guard let handle = try? FileHandle(forReadingFrom: url) else { return nil }
    defer { try? handle.close() }
    var hasher = SHA256()
    while true {
      let chunk: Data?
      do { chunk = try handle.read(upToCount: 64 * 1024) } catch { return nil }
      guard let data = chunk, !data.isEmpty else { break }
      hasher.update(data: data)
    }
    return hex(hasher.finalize())
  }

  private func listFiles(_ base: URL) -> [String] {
    guard let walker = files.enumerator(at: base, includingPropertiesForKeys: [.isRegularFileKey], options: []) else { return [] }
    let prefix = base.standardizedFileURL.resolvingSymlinksInPath().path + "/"
    var result: [String] = []
    for case let url as URL in walker {
      guard (try? url.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true, url.lastPathComponent != Self.sealedName else { continue }
      let full = url.standardizedFileURL.resolvingSymlinksInPath().path
      result.append(full.hasPrefix(prefix) ? String(full.dropFirst(prefix.count)) : full)
    }
    return result
  }

  private static func isSha(_ value: String) -> Bool {
    value.count == 64 && value.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
  }

  /// Path rule (same as Android ResPackStore and the JS manifest builder): each segment starts with [a-zA-Z0-9_-] and may contain '.', does not end with '.', no '..' or empty segments.
  static func validPath(_ path: String) -> Bool {
    guard !path.isEmpty, path.count <= 240 else { return false }
    return path.split(separator: "/", omittingEmptySubsequences: false).allSatisfy { segment in
      guard let first = segment.first, !segment.hasSuffix(".") else { return false }
      let head: (Character) -> Bool = { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "_" || $0 == "-") }
      return head(first) && segment.allSatisfy { head($0) || $0 == "." }
    }
  }

  static func hex<D: Sequence>(_ digest: D) -> String where D.Element == UInt8 {
    digest.map { String(format: "%02x", $0) }.joined()
  }
}

/// Download progress throttle (same as Android ResPackStore.ProgressGate): forwards to the sink at most every interval seconds, and always once on finish;
/// the same value is never sent twice. The sink must not block (the module only posts a global event to the main thread). report runs only on URLSession's
/// serial delegate queue and finish after the download thread's semaphore wait, so they never run concurrently.
final class ResPackProgressGate {
  private let sink: ((Int64, Int64) -> Void)?
  private let total: Int64
  private let interval: TimeInterval
  private var lastAt: TimeInterval = -.greatestFiniteMagnitude
  private var lastValue: Int64 = -1

  init(sink: ((Int64, Int64) -> Void)?, total: Int64, interval: TimeInterval = 0.1) {
    self.sink = sink
    self.total = total
    self.interval = interval
  }

  func report(_ received: Int64) {
    guard sink != nil else { return }
    let now = ProcessInfo.processInfo.systemUptime
    if now - lastAt < interval { return }
    lastAt = now
    emit(received)
  }

  func finish() {
    if sink != nil { emit(total) }
  }

  private func emit(_ received: Int64) {
    if received == lastValue { return }
    lastValue = received
    sink?(received, total)
  }
}

/// Streaming download of one file: no redirects, anything but 200 fails, aborts once over the manifest size, hashes and reports progress through gate while receiving.
private final class PackFetch: NSObject, URLSessionDataDelegate {
  let limit: Int64
  let handle: FileHandle
  let gate: ResPackProgressGate
  let done = DispatchSemaphore(value: 0)
  var hasher = SHA256()
  var total: Int64 = 0
  var failure: String?

  init(limit: Int64, handle: FileHandle, gate: ResPackProgressGate) {
    self.limit = limit
    self.handle = handle
    self.gate = gate
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                  newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
    if failure == nil { failure = "http-\(response.statusCode)" }
    completionHandler(nil)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                  completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
    let status = (response as? HTTPURLResponse)?.statusCode ?? 0
    if status != 200 {
      if failure == nil { failure = "http-\(status)" }
      completionHandler(.cancel)
      return
    }
    completionHandler(.allow)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
    guard failure == nil else { return }
    total += Int64(data.count)
    if total > limit {
      failure = "too-large"
      dataTask.cancel()
      return
    }
    hasher.update(data: data)
    do { try handle.write(contentsOf: data) } catch {
      failure = "write-failed"
      dataTask.cancel()
      return
    }
    gate.report(total)
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
    if failure == nil, let error { failure = "error-" + error.localizedDescription }
    done.signal()
  }
}
