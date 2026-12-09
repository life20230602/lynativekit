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
  // 整包上限与 Android 一致，JS 侧的总量上限应不大于它。
  private static let maxPackBytes: Int64 = 64 * 1024 * 1024
  private static let maxPackEntries = 1024
  // 模块和加载器各有一个实例，读写同一目录，锁要共用。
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

  /// 下载一个文件到暂存目录；大小或哈希不符、重定向、非 HTTPS 都算失败。返回 "ok" 或错误说明。会阻塞调用线程，不要在主线程调用。
  /// 增量（与 Android 同契约）：发请求前先看暂存目录里是不是已经有校验过的同一文件（重试时不重下），再在已封存的版本目录里
  /// 找同一路径、大小和 sha256 都一致的文件拷过来（拷到 .part、落盘、再校验一遍才改名）；都没有才下载。不用硬链接（旧版本目录会被 prune）。
  /// progress：边收边报这一次请求已收字节（节流见 ResPackProgressGate），只用于界面显示。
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
    // 暂存或已封存版本里已有的同一文件不用下载，直接按收满报一次。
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

  /// 单包里的一个文件：offset、size 是包内字节范围，sha256 来自 JS 已验签的清单。
  struct PackEntry {
    let path: String
    let offset: Int64
    let size: Int64
    let sha256: String
  }

  /// 整版单包下载（与 Android ResPackStore.downloadPack 同契约）：URL、大小上限检查同 download；
  /// 整包下载到 staging/<版本>.pack.part，核对整包大小和 sha256，再按 entries（JS 已验签清单推出的 path、offset、size、sha256）
  /// 逐个切到 staging/<版本>/<path>，每个文件写到 .part、复核 sha256、落盘再改名。目录项必须落在包内且互不重叠；
  /// 路径越出根目录（解析符号链接后）回 "bad-path"。成功回 "ok"；失败回错误串，并删掉这次写过的文件和整包临时文件。
  /// 会阻塞调用线程，不要在主线程调用。之后 JS 照旧调用 seal。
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

  /// 压缩单包下载（原始 deflate，与 Android ResPackStore.downloadPackDeflated 同契约）：
  /// 下载 pack.z（原始 deflate，RFC 1951）到 staging/<版本>.packz.part，核对压缩包大小和 sha256（来自 JS 已验签的 packz.json），
  /// 用系统 Compression 框架流式解压到 staging/<版本>.pack.part，超过 size 立即中止，解完核对整包大小和 sha256（来自 pack.json），
  /// 再按 entries 拆包（同 downloadPack）。进度按压缩包字节报。失败回错误串，两个临时文件总删。会阻塞调用线程。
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

  /// 原始 deflate 流式解到 target 并落盘；解出超过 limit 或不等于 limit、流没正常结束、数据损坏都回错误串，成功回 nil。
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
    // COMPRESSION_ZLIB 就是原始 deflate（RFC 1951，无 zlib 头尾）。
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
        // 输入读完、也没有新输出还没结束：截断的流。
        if atEnd && source.isEmpty && produced == 0 { return "inflate-truncated" }
      default: return "inflate-failed"
      }
    }
    try? output.synchronize()
    return total == limit ? nil : "size-mismatch"
  }

  /// 目录项检查：路径合法且不重复、大小和哈希格式对、落在 [0, size) 内、按 offset 排开后互不重叠，目标都在根目录内。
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

  /// 把已核对过整包哈希的 pack 按 entries 切到 staging/<版本>/：每个文件写 .part、复核 sha256、落盘再改名。任一失败就删掉这次写过的文件。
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
        // 父目录可能刚建：建完再按解析后的路径判一次（防已有的符号链接把写入引到根目录外）。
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

  /// 暂存目录里恰好是 paths 这些文件（并且都过了 download 的校验）才封存成 versions/<版本>。
  func seal(version: Int, paths: [String]) -> String {
    Self.lock.lock(); defer { Self.lock.unlock() }
    guard version > 0, !paths.isEmpty, paths.allSatisfy(Self.validPath), Set(paths).count == paths.count else { return "bad-args" }
    let source = staging.appendingPathComponent(String(version), isDirectory: true)
    let onDisk = listFiles(source)
    guard Set(onDisk) == Set(paths), paths.contains(Self.entry) else { return "file-set-mismatch" }
    do {
      // 封存记录：每行「路径 TAB 大小 TAB sha256」。路径不含 TAB 和换行（validPath 保证）。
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

  /// 0 = 安装包内置版本（iOS 正式包没有，加载器随之失败）。目录没封存或不存在时不改指针，返回 "not-sealed"。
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
      // atomically: 先写临时文件再改名，和 Android 的 active.tmp 一样。
      try String(version).write(to: pointer, atomically: true, encoding: .utf8)
      return "ok"
    } catch {
      return "error-" + error.localizedDescription
    }
  }

  /// 只留 keep 里的版本目录，清掉其余版本和全部暂存目录。
  func prune(keep: [Int]) -> String {
    Self.lock.lock(); defer { Self.lock.unlock() }
    let wanted = Set(keep.map(String.init))
    for child in (try? files.contentsOfDirectory(at: versions, includingPropertiesForKeys: nil)) ?? [] where !wanted.contains(child.lastPathComponent) {
      try? files.removeItem(at: child)
    }
    try? files.removeItem(at: staging)
    return "ok"
  }

  /// 当前指针指向的版本入口字节；没有、没封存、或和封存记录对不上就返回 nil。
  @objc public func readActiveEntry() -> Data? { readActiveFile(Self.entry) }

  /// 当前指针指向的已封存版本里某个文件的字节（入口，或通话用的声网 Web SDK `static/rtc/…`），按封存记录核对大小和 sha256；
  /// 没有、没封存、路径不合法、越出版本目录、是符号链接或对不上都返回 nil（调用方回落到安装包内置）。同 Android readActiveFile。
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

  /// res-hot 目录不进 iCloud／iTunes 备份（可以随时从桶重新下载）。
  private func ensureRoot() throws {
    if !files.fileExists(atPath: root.path) {
      try files.createDirectory(at: root, withIntermediateDirectories: true)
      var excluded = URLResourceValues()
      excluded.isExcludedFromBackup = true
      var url = root
      try? url.setResourceValues(excluded)
    }
  }

  /// 文件在 base 目录之内（符号链接解析后），是普通文件（不是链接），大小和 sha256 都对。
  private func intact(_ file: URL, within base: URL, size: Int64, sha256: String) -> Bool {
    guard inside(file, base),
          let values = try? file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]),
          values.isRegularFile == true, values.isSymbolicLink != true, Int64(values.fileSize ?? -1) == size,
          let digest = Self.fileSha(file) else { return false }
    return digest == sha256
  }

  /// 在已封存的版本目录（有 .sealed，含当前 active）里找同一路径且大小、sha256 一致的文件，拷进暂存目录。失败返回 false，调用方照常下载。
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

  /// 按解析符号链接后的路径判断 file 是否在 base 之内（同 Android canonicalPath）。
  private func inside(_ file: URL, _ base: URL) -> Bool {
    guard let parent = Self.realPath(base), let child = Self.realPath(file) else { return false }
    return child.hasPrefix(parent + "/")
  }

  /// realpath：最深的已存在祖先解析掉全部符号链接，后面不存在的部分原样接上（resolvingSymlinksInPath 遇到不存在的路径不解析）。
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

  /// 和 android-ledger.mjs、Android ResPackStore 的路径规则一致：每段 [a-zA-Z0-9_-] 开头、之后可含 .，不以 . 结尾，不能有 .. 或空段。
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

/// 下载进度节流（与 Android ResPackStore.ProgressGate 一致）：距上次报至少 interval 秒才转给 sink，收满（finish）总报一次，
/// 同一个值不重复报。sink 自己不能阻塞（模块里只是投到主线程发全局事件）。report 只在 URLSession 的串行代理队列上调，
/// finish 在下载线程等完信号量之后调，不会并发。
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

/// 单个文件的流式下载：不跟随重定向，非 200 即失败，超过清单大小立即中止，边收边算 sha256，边收边经 gate 报进度。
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
