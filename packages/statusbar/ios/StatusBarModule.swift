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

/// Status bar module (default module name `HostStatusBar`), same contract as Android: `setStyle(colorHex, darkIcons)`.
/// On iOS the page's top color already shows behind the status bar, so only the icon style changes. iOS has no
/// navigation bar and its launch screen is already full screen, so `setNavigationStyle` and `setStartupFullscreen` exist on Android only.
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
