import AVFoundation
import AVKit
import Foundation
import Lynx
import LynativeKitCore
import UIKit

/// Hooks the host fills in for ``ExitModule``.
@objc(LNKExitPlugin)
public final class ExitPlugin: NSObject {
  /// `reloadPage`: rebuild the Lynx page (the process and its stored data stay). Return false when it cannot.
  /// Nil (default) answers "fail", so JS keeps "takes effect next launch".
  public static var reloader: (() -> Bool)?

  /// `exit`: default parks the app (per Apple's HIG an app does not quit itself): keyboard down, playback stopped,
  /// network tasks cancelled and ``ExitModule/didRequestParkNotification`` posted. Replace to do something else.
  public static var exitHandler: (() -> Void)?
}

/// Exit and fallback playback module (default module name `HostExit`): exit, reloadPage, play. iOS has no back key, so no backResult.
@objc(LNKExitModule)
public class ExitModule: NSObject, LynxModule {
  @objc public static var name: String { HostPlugins.names.module("exit") }
  public static let didRequestParkNotification = Notification.Name("LynativeKitDidRequestPark")

  @objc public static var methodLookup: [String: String] {
    [
      "exit": NSStringFromSelector(#selector(exitApp)),
      "play": NSStringFromSelector(#selector(play(_:kind:callback:))),
      "reloadPage": NSStringFromSelector(#selector(reloadPage(_:))),
    ]
  }

  private static var player: AVPlayer?
  private static var screen: AVPlayerViewController?
  private static var answered = false

  public required override init() { super.init() }
  public required init(param: Any) { super.init() }

  /// Answers "ok" and then rebuilds the page through ``ExitPlugin/reloader``; "fail" when the host has none.
  @objc func reloadPage(_ callback: LynxCallbackBlock?) {
    DispatchQueue.main.async {
      guard let reload = ExitPlugin.reloader else { callback?("fail"); return }
      callback?("ok")
      DispatchQueue.main.async { _ = reload() }
    }
  }

  @objc func exitApp() {
    if let handler = ExitPlugin.exitHandler {
      DispatchQueue.main.async { handler() }
      return
    }
    URLSession.shared.getAllTasks { tasks in
      for task in tasks {
        task.cancel()
      }
    }
    DispatchQueue.main.async {
      UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
      for scene in UIApplication.shared.connectedScenes {
        guard let windowScene = scene as? UIWindowScene else { continue }
        for window in windowScene.windows {
          window.endEditing(true)
        }
      }
      Self.player?.pause()
      Self.player = nil
      Self.screen?.dismiss(animated: false)
      Self.screen = nil
      NotificationCenter.default.post(name: Self.didRequestParkNotification, object: nil)
    }
  }

  @objc func play(_ url: String?, kind: String?, callback: LynxCallbackBlock?) {
    guard let url, let remote = URL(string: url), remote.scheme == "https", remote.host != nil else {
      callback?("fail")
      return
    }
    DispatchQueue.main.async {
      Self.answered = false
      let item = AVPlayerItem(url: remote)
      let next = AVPlayer(playerItem: item)
      Self.player = next
      try? AVAudioSession.sharedInstance().setCategory(.playback)
      try? AVAudioSession.sharedInstance().setActive(true)
      if kind == "video" {
        let screen = AVPlayerViewController()
        screen.player = next
        Self.screen = screen
        guard let host = HostPlugins.topViewController() else { callback?("fail"); return }
        host.present(screen, animated: false) { next.play() }
      } else {
        Self.screen?.dismiss(animated: false)
        Self.screen = nil
        next.play()
      }
      DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
        guard !Self.answered else { return }
        Self.answered = true
        callback?(item.status == .failed ? "fail" : "ok")
      }
    }
  }
}
