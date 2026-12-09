import Foundation
import Lynx
import LynativeKitCore
import UIKit

/// Hooks for ``StatusBarModule``.
@objc(LNKStatusBarPlugin)
public final class StatusBarPlugin: NSObject {
  /// Applies the icon style. The default uses `UIApplication.setStatusBarStyle`, which needs Info.plist
  /// `UIViewControllerBasedStatusBarAppearance = NO`. A Sparkling host sets it to the container's
  /// `update(statusBarStyle:)` so the container keeps the same style.
  public static var applyStyle: ((UIStatusBarStyle) -> Void)?
}

/// 状态栏模块（默认模块名 `HostStatusBar`），与 Android 同一契约 `setStyle(colorHex, darkIcons)`。
/// iOS 状态栏后面本来就是页面顶色，所以这里只切换图标深浅。iOS 没有导航栏，启动页本来就全屏，
/// `setNavigationStyle`、`setStartupFullscreen` 只在 Android 有（JS 在 iOS 上不调用）。
@objc(LNKStatusBarModule)
public class StatusBarModule: NSObject, LynxModule {
  @objc public static var name: String { HostPlugins.names.module("statusBar") }
  @objc public static var methodLookup: [String: String] {
    ["setStyle": NSStringFromSelector(#selector(setStyle(_:darkIcons:)))]
  }

  public required override init() { super.init() }
  public required init(param: Any) { super.init() }

  @objc func setStyle(_ colorHex: String?, darkIcons: Bool) {
    DispatchQueue.main.async {
      let style: UIStatusBarStyle = darkIcons ? .darkContent : .lightContent
      if let apply = StatusBarPlugin.applyStyle {
        apply(style)
      } else {
        UIApplication.shared.setStatusBarStyle(style, animated: false)
      }
    }
  }
}
