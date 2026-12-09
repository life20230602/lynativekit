import Foundation
import Lynx
import LynativeKitCore

/// Hooks and settings for the call plugin.
@objc(LNKCallPlugin)
public final class CallPlugin: NSObject {
  /// Path of the web SDK inside the app's Lynx bundle (read with ``HostPlugins/readBundleFile(_:)``).
  @objc public static var sdkPath = "static/rtc/agora-rtc-sdk-ng.min.js"
}

/// Call module (default module name `HostCall`), same contract as Android: methods, results and the rtc event
/// (default `hostRtc`). Every method answers {ok:true} or {ok:false, code, message}; initialize also answers an
/// engineId that every later event carries. Media runs in the Agora web SDK inside a WKWebView (``RtcWebHost``);
/// the App ID comes from JS.
@objc(LNKCallModule)
public class CallModule: NSObject, LynxModule {
  @objc public static var name: String { HostPlugins.names.module("call") }

  @objc public static var methodLookup: [String: String] {
    [
      "initialize": NSStringFromSelector(#selector(initialize(_:callback:))),
      "configureVideo": NSStringFromSelector(#selector(configureVideo(_:callback:))),
      "join": NSStringFromSelector(#selector(join(_:callback:))),
      "leave": NSStringFromSelector(#selector(leave(_:))),
      "enableMicrophone": NSStringFromSelector(#selector(enableMicrophone(_:callback:))),
      "setSpeakerphone": NSStringFromSelector(#selector(setSpeakerphone(_:callback:))),
      "enableCamera": NSStringFromSelector(#selector(enableCamera(_:callback:))),
      "switchCamera": NSStringFromSelector(#selector(switchCamera(_:))),
      "renewToken": NSStringFromSelector(#selector(renewToken(_:callback:))),
      "setCallAlert": NSStringFromSelector(#selector(setCallAlert(_:))),
    ]
  }

  public required override init() { super.init() }
  public required init(param: Any) { super.init() }

  @objc func initialize(_ appId: String?, callback: LynxCallbackBlock?) {
    guard let appId, !appId.isEmpty else { return Self.fail(callback, -2, "appId") }
    RtcWebHost.initialize(appId: appId) { ok, code, message, engineId in
      ok ? Self.ok(callback, engineId: engineId) : Self.fail(callback, code, message)
    }
  }

  /// configureVideo: video uses 640x480 at 15 fps with a local preview; voice drops the camera track.
  @objc func configureVideo(_ video: Bool, callback: LynxCallbackBlock?) {
    RtcWebHost.configureVideo(video, done: Self.reply(callback))
  }

  /// params: token, channel, and either uid (uint32) or account (string user account).
  @objc func join(_ params: [String: Any]?, callback: LynxCallbackBlock?) {
    let token = params?["token"] as? String ?? ""
    guard let channel = params?["channel"] as? String, !channel.isEmpty else { return Self.fail(callback, -2, "channel") }
    let account = params?["account"] as? String
    // uid crosses as a JS number (uint32); truncate like the Android bridge (uid and 0xFFFFFFFF).
    let raw = (params?["uid"] as? NSNumber)?.doubleValue ?? 0
    let uid = raw.isFinite && raw > 0 && raw < 9e18 ? UInt32(truncatingIfNeeded: Int64(raw)) : 0
    RtcWebHost.join(token: token, channel: channel, uid: uid, account: account, done: Self.reply(callback))
  }

  /// Old leaveChannel also disposed the engine (here: the WKWebView session and the audio session).
  @objc func leave(_ callback: LynxCallbackBlock?) {
    CallAlert.stop()
    RtcWebHost.leave(done: Self.reply(callback))
  }

  /// "incoming": ring/vibrate for an unanswered incoming call; "outgoing":
  /// ringback while an outgoing call waits; "off" stops. See CallAlert.
  @objc func setCallAlert(_ mode: String?) { CallAlert.setMode(mode) }

  @objc func enableMicrophone(_ enabled: Bool, callback: LynxCallbackBlock?) {
    RtcWebHost.enableMicrophone(enabled, done: Self.reply(callback))
  }

  /// Earpiece or speaker through AVAudioSession.overrideOutputAudioPort.
  @objc func setSpeakerphone(_ enabled: Bool, callback: LynxCallbackBlock?) {
    RtcWebHost.setSpeakerphone(enabled, done: Self.reply(callback))
  }

  @objc func enableCamera(_ enabled: Bool, callback: LynxCallbackBlock?) {
    RtcWebHost.enableCamera(enabled, done: Self.reply(callback))
  }

  @objc func switchCamera(_ callback: LynxCallbackBlock?) {
    RtcWebHost.switchCamera(done: Self.reply(callback))
  }

  @objc func renewToken(_ token: String?, callback: LynxCallbackBlock?) {
    RtcWebHost.renewToken(token ?? "", done: Self.reply(callback))
  }

  private static func reply(_ callback: LynxCallbackBlock?) -> RtcWebHost.Done {
    { ok, code, message in ok ? Self.ok(callback) : Self.fail(callback, code, message) }
  }

  private static func ok(_ callback: LynxCallbackBlock?, engineId: Int? = nil) {
    var result: [String: Any] = ["ok": true]
    if let engineId { result["engineId"] = String(engineId) }
    callback?(result)
  }

  private static func fail(_ callback: LynxCallbackBlock?, _ code: Int, _ message: String) {
    callback?(["ok": false, "code": code, "message": message])
  }
}
