import Foundation
import Lynx
import LynativeKitCore

/// Settings for the hot-update store and loader.
@objc(LNKResPackPlugin)
public final class ResPackPlugin: NSObject {
  /// Directory under the sandbox Documents.
  @objc public static var directoryName = "res-hot"

  /// Makes ``HostPlugins/readBundleFile(_:)`` read the sealed active version first (e.g. the call plugin's web SDK).
  @objc public static func install() {
    HostPlugins.addBundleFileReader { path in ResPackStore().readActiveFile(path) }
  }

  /// Wraps the LynxViewBuilder's fetcher so the lazy-bundle placeholder URL resolves to the active version.
  /// `builtinPath` (relative to the app bundle root) is used when no version is sealed; nil fails instead.
  @objc public static func installFetcher(on builder: LynxViewBuilder, placeholder: String = ResBundleFetcher.defaultPlaceholder,
                                          builtinPath: String? = nil) {
    builder.fetcher = ResBundleFetcher(store: ResPackStore(), fallback: builder.fetcher, placeholder: placeholder, builtinPath: builtinPath)
  }
}

/// 热更新落盘模块（默认模块名 `HostResPack`），与 Android 同一契约：JS 先验签清单，再整版调用
/// downloadPackDeflated（压缩单包）或 downloadPack（单包，原生拆包）或逐个文件调用 download，最后 seal、setActive、prune。
/// 每个方法都在后台队列执行，reply 回 "ok" 或错误串（setActive 的目录没封存回 "not-sealed"）。
/// 下载中经 resPackProgress 事件（默认 `hostResPackProgress`）报字节进度 {version, path, received, total}（单包 path 为空串），
/// 每个请求至多每 100 毫秒一次、收满（含增量复用、不用下载的文件）再报一次；只投到主线程发送，不阻塞下载。
@objc(LNKResPackModule)
public class ResPackModule: NSObject, LynxModule {
  @objc public static var name: String { HostPlugins.names.module("resPack") }

  @objc public static var methodLookup: [String: String] {
    [
      "download": NSStringFromSelector(#selector(download(_:url:path:size:sha256:callback:))),
      "downloadPack": NSStringFromSelector(#selector(downloadPack(_:url:size:sha256:entriesJson:callback:))),
      "downloadPackDeflated": NSStringFromSelector(#selector(downloadPackDeflated(_:url:packedSize:packedSha256:size:sha256:entriesJson:callback:))),
      "seal": NSStringFromSelector(#selector(seal(_:pathsJson:callback:))),
      "setActive": NSStringFromSelector(#selector(setActive(_:callback:))),
      "prune": NSStringFromSelector(#selector(prune(_:callback:))),
    ]
  }

  private static let work = DispatchQueue(label: "io.lynativekit.respack", qos: .utility, attributes: .concurrent)
  private let store = ResPackStore()

  public required override init() { super.init() }
  public required init(param: Any) { super.init() }

  @objc func download(_ version: NSNumber?, url: String?, path: String?, size: NSNumber?, sha256: String?, callback: LynxCallbackBlock?) {
    guard let version = Self.integer(version), let url, let path, let size = Self.integer(size), let sha256 else {
      callback?("bad-args")
      return
    }
    let progress = Self.progress(version: version, path: path)
    Self.work.async { [store] in
      callback?(store.download(version: version, url: url, path: path, size: Int64(size), sha256: sha256, progress: progress))
    }
  }

  /// entriesJson：[{"path","offset","size","sha256"}]，来自 JS 已验签的清单和 pack.json。
  @objc func downloadPack(_ version: NSNumber?, url: String?, size: NSNumber?, sha256: String?, entriesJson: String?, callback: LynxCallbackBlock?) {
    guard let version = Self.integer(version), let url, let size = Self.integer(size), let sha256,
          let data = entriesJson?.data(using: .utf8),
          let raw = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]] else {
      callback?("bad-args")
      return
    }
    var entries: [ResPackStore.PackEntry] = []
    for item in raw {
      guard let path = item["path"] as? String, let offset = Self.integer(item["offset"] as? NSNumber),
            let length = Self.integer(item["size"] as? NSNumber), let digest = item["sha256"] as? String else {
        callback?("bad-args")
        return
      }
      entries.append(ResPackStore.PackEntry(path: path, offset: Int64(offset), size: Int64(length), sha256: digest))
    }
    Self.work.async { [store] in
      callback?(store.downloadPack(version: version, url: url, size: Int64(size), sha256: sha256, entries: entries,
                                   progress: Self.progress(version: version, path: "")))
    }
  }

  /// 压缩单包 pack.z（原始 deflate）：packedSize、packedSha256 来自 JS 已验签的 packz.json，size、sha256、entriesJson 同 downloadPack；
  /// 进度按压缩包字节报（total 为 packedSize）。
  @objc func downloadPackDeflated(_ version: NSNumber?, url: String?, packedSize: NSNumber?, packedSha256: String?, size: NSNumber?,
                                  sha256: String?, entriesJson: String?, callback: LynxCallbackBlock?) {
    guard let version = Self.integer(version), let url, let packedSize = Self.integer(packedSize), let packedSha256,
          let size = Self.integer(size), let sha256, let entries = Self.entries(entriesJson) else {
      callback?("bad-args")
      return
    }
    Self.work.async { [store] in
      callback?(store.downloadPackDeflated(version: version, url: url, packedSize: Int64(packedSize), packedSha256: packedSha256,
                                           size: Int64(size), sha256: sha256, entries: entries,
                                           progress: Self.progress(version: version, path: "")))
    }
  }

  private static func entries(_ json: String?) -> [ResPackStore.PackEntry]? {
    guard let data = json?.data(using: .utf8),
          let raw = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]] else { return nil }
    var entries: [ResPackStore.PackEntry] = []
    for item in raw {
      guard let path = item["path"] as? String, let offset = integer(item["offset"] as? NSNumber),
            let length = integer(item["size"] as? NSNumber), let digest = item["sha256"] as? String else { return nil }
      entries.append(ResPackStore.PackEntry(path: path, offset: Int64(offset), size: Int64(length), sha256: digest))
    }
    return entries
  }

  @objc func seal(_ version: NSNumber?, pathsJson: String?, callback: LynxCallbackBlock?) {
    guard let version = Self.integer(version),
          let data = pathsJson?.data(using: .utf8),
          let paths = (try? JSONSerialization.jsonObject(with: data)) as? [String] else {
      callback?("bad-args")
      return
    }
    Self.work.async { [store] in callback?(store.seal(version: version, paths: paths)) }
  }

  @objc func setActive(_ version: NSNumber?, callback: LynxCallbackBlock?) {
    guard let version = Self.integer(version) else {
      callback?("bad-args")
      return
    }
    Self.work.async { [store] in callback?(store.setActive(version: version)) }
  }

  @objc func prune(_ keepJson: String?, callback: LynxCallbackBlock?) {
    guard let data = keepJson?.data(using: .utf8),
          let raw = (try? JSONSerialization.jsonObject(with: data)) as? [Any] else {
      callback?("bad-args")
      return
    }
    let keep = raw.compactMap { Self.integer($0 as? NSNumber) }
    guard keep.count == raw.count else {
      callback?("bad-args")
      return
    }
    Self.work.async { [store] in callback?(store.prune(keep: keep)) }
  }

  private static func progress(version: Int, path: String) -> (Int64, Int64) -> Void {
    return { received, total in
      DispatchQueue.main.async {
        HostPlugins.emit("resPackProgress", payload: [
          "version": version, "path": path, "received": Double(received), "total": Double(total),
        ])
      }
    }
  }

  /// JS 数字到这里是 NSNumber（double）；只收整数。
  private static func integer(_ value: NSNumber?) -> Int? {
    guard let value else { return nil }
    let double = value.doubleValue
    guard double.isFinite, double == double.rounded(), abs(double) <= 9_007_199_254_740_991 else { return nil }
    return Int(double)
  }
}
