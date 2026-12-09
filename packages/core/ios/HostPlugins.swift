import Foundation
import Lynx
import UIKit

/// The one place plugins reach the host through. The host sets ``names`` (optional) before registering modules and
/// methods, and calls ``attach(_:)`` with the business LynxView once it exists (before it loads, if possible, so early
/// events are not lost). Plugins never reference a concrete view controller.
@objc(LNKHostPlugins)
public final class HostPlugins: NSObject {
  /// Module, event and method names. Defaults to the neutral table.
  @objc public static var names = HostNames()

  /// The business LynxView that receives global events.
  @objc public private(set) static weak var lynxView: LynxView?

  /// Directory inside the app bundle that holds the business bundle files (Xcode folder reference).
  @objc public static var bundleResourceRoot = "LynxResources"

  private static var readers: [(String) -> Data?] = []
  private static let lock = NSLock()

  /// Call with the business LynxView (and again whenever it is replaced).
  @objc public static func attach(_ view: LynxView) {
    lynxView = view
  }

  /// Sends a global event by its code in ``names`` (`back`, `notifyOpen`, `rtc`, ...) with one map argument.
  @objc public static func emit(_ eventCode: String, payload: [String: Any]) {
    emitNamed(names.event(eventCode), params: [payload])
  }

  /// Sends a global event with a literal name, on the main thread.
  @objc public static func emitNamed(_ name: String, params: [Any]) {
    let send: () -> Void = { lynxView?.sendGlobalEvent(name, withParams: params) }
    if Thread.isMainThread { send() } else { DispatchQueue.main.async { send() } }
  }

  /// The top-most presented view controller of the foreground key window (main thread).
  @objc public static func topViewController() -> UIViewController? {
    let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
    let scene = scenes.first { $0.activationState == .foregroundActive } ?? scenes.first
    var controller = scene?.windows.first { $0.isKeyWindow }?.rootViewController ?? scene?.windows.first?.rootViewController
    while let presented = controller?.presentedViewController, !presented.isBeingDismissed { controller = presented }
    return controller
  }

  /// Adds a reader for business bundle files (the resPack plugin registers the sealed hot-update version).
  public static func addBundleFileReader(_ reader: @escaping (String) -> Data?) {
    lock.lock(); defer { lock.unlock() }
    readers.insert(reader, at: 0)
  }

  /// Reads `relativePath` from the registered readers, then from `<app>/<bundleResourceRoot>/`.
  @objc public static func readBundleFile(_ relativePath: String) -> Data? {
    lock.lock(); let current = readers; lock.unlock()
    for reader in current {
      if let data = reader(relativePath) { return data }
    }
    guard !relativePath.contains(".."), let root = Bundle.main.resourceURL else { return nil }
    return try? Data(contentsOf: root.appendingPathComponent(bundleResourceRoot).appendingPathComponent(relativePath))
  }
}
