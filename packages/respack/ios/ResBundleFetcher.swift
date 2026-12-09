import Foundation
import Lynx

/// Lazy-bundle loader for the hot-updated bundle (the iOS side of Android ResBundleProvider).
/// The placeholder URL (default `https://res.bundle.invalid/main.lynx.bundle`, never fetched) resolves to the entry of
/// the sealed active version (``ResPackStore``); with no sealed version only `builtinPath` inside the app bundle is
/// used, or the load fails (the page then offers download / retry). Any other URL goes to the previous fetcher.
///
/// Lynx 4.2 looks up lazy bundles through LynxTemplateResourceFetcher, then LynxViewBuilder.fetcher (this class), then
/// a DYNAMIC_COMPONENT provider. Install it with ``ResPackPlugin/installFetcher(on:placeholder:builtinPath:)`` while
/// building the LynxView (for a Sparkling host: in `rawViewBuilderBlock`, after Sparkling set its own fetcher).
@objc(LNKResBundleFetcher)
public final class ResBundleFetcher: NSObject, LynxDynamicComponentFetcher {
  public static let defaultPlaceholder = "https://res.bundle.invalid/main.lynx.bundle"

  private let store: ResPackStore
  private let fallback: LynxDynamicComponentFetcher?
  private let placeholder: String
  private let builtinPath: String?

  public init(store: ResPackStore, fallback: LynxDynamicComponentFetcher?, placeholder: String = ResBundleFetcher.defaultPlaceholder,
              builtinPath: String? = nil) {
    self.store = store
    self.fallback = fallback
    self.placeholder = placeholder
    self.builtinPath = builtinPath
  }

  public func loadDynamicComponent(_ url: String, withLoadedBlock block: @escaping onComponentLoaded) {
    guard url == placeholder else {
      if let fallback {
        fallback.loadDynamicComponent(url, withLoadedBlock: block)
      } else {
        block(nil, NSError(domain: "ResBundleFetcher", code: 1, userInfo: [NSLocalizedDescriptionKey: url]))
      }
      return
    }
    DispatchQueue.global(qos: .userInitiated).async { [store, builtinPath] in
      let bytes = store.readActiveEntry() ?? Self.builtinEntry(builtinPath)
      if let bytes, !bytes.isEmpty {
        block(bytes, nil)
      } else {
        block(nil, NSError(domain: "ResBundleFetcher", code: 2, userInfo: [NSLocalizedDescriptionKey: "bundle missing"]))
      }
    }
  }

  private static func builtinEntry(_ path: String?) -> Data? {
    guard let path, !path.contains(".."), let root = Bundle.main.resourceURL else { return nil }
    return try? Data(contentsOf: root.appendingPathComponent(path))
  }
}
