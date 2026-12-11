import Foundation

/// The names the app's JS and the host agree on (`host-names.json`): native module names, method names, global
/// event names, iOS Sparkling method names and node ids, keyed by neutral codes (`module.notify`, ...).
///
/// Module names, event names and Sparkling method names (`method.*`) are read from here when the plugins register,
/// so set ``HostPlugins/names`` before registering modules and methods. Lynx module method names are the selector
/// lookup keys and keep their default values.
@objc(LNKHostNames)
public final class HostNames: NSObject {
  /// The neutral defaults, identical to `host-names.example.json`.
  public static let defaults: [String: String] = [
    "module.notify": "HostNotify",
    "notify.show": "show",
    "notify.clear": "clear",
    "notify.clearAll": "clearAll",
    "notify.playCue": "playCue",
    "notify.keepAlive": "keepAlive",
    "notify.permissionState": "permissionState",
    "notify.requestPermission": "requestPermission",
    "notify.openSettings": "openSettings",
    "notify.takeLaunchPayload": "takeLaunchPayload",
    "notify.registerRemote": "registerRemote",
    "notify.remoteToken": "remoteToken",
    "notify.takeRemoteMessages": "takeRemoteMessages",
    "module.call": "HostCall",
    "call.initialize": "initialize",
    "call.configureVideo": "configureVideo",
    "call.join": "join",
    "call.leave": "leave",
    "call.enableMicrophone": "enableMicrophone",
    "call.setSpeakerphone": "setSpeakerphone",
    "call.enableCamera": "enableCamera",
    "call.switchCamera": "switchCamera",
    "call.renewToken": "renewToken",
    "call.setCallAlert": "setCallAlert",
    "module.media": "HostMedia",
    "media.pickVisualMedia": "pickVisualMedia",
    "media.selectVisualMedia": "selectVisualMedia",
    "media.prepareVisualMedia": "prepareVisualMedia",
    "media.pickDocuments": "pickDocuments",
    "media.captureCamera": "captureCamera",
    "media.saveImage": "saveImage",
    "media.shareImage": "shareImage",
    "media.shareText": "shareText",
    "media.openFile": "openFile",
    "media.writeImageFile": "writeImageFile",
    "media.clearImageFiles": "clearImageFiles",
    "module.scan": "HostScan",
    "scan.cameraPermission": "cameraPermission",
    "scan.requestCamera": "requestCamera",
    "scan.canFlash": "canFlash",
    "scan.setFlash": "setFlash",
    "scan.openSettings": "openSettings",
    "scan.pickQrFromAlbum": "pickQrFromAlbum",
    "module.exit": "HostExit",
    "exit.exit": "exit",
    "exit.backResult": "backResult",
    "exit.reloadPage": "reloadPage",
    "exit.play": "play",
    "module.statusBar": "HostStatusBar",
    "statusBar.setStyle": "setStyle",
    "statusBar.setNavigationStyle": "setNavigationStyle",
    "statusBar.setStartupFullscreen": "setStartupFullscreen",
    "module.resPack": "HostResPack",
    "resPack.download": "download",
    "resPack.downloadPack": "downloadPack",
    "resPack.downloadPackDeflated": "downloadPackDeflated",
    "resPack.seal": "seal",
    "resPack.setActive": "setActive",
    "resPack.prune": "prune",
    "module.locate": "HostLocate",
    "locate.permissionState": "permissionState",
    "locate.requestPermission": "requestPermission",
    "locate.current": "current",
    "locate.openSettings": "openSettings",
    "event.back": "hostBack",
    "event.notifyOpen": "hostNotifyOpen",
    "event.netChanged": "hostNetChanged",
    "event.scanCode": "hostScanCode",
    "event.resPackProgress": "hostResPackProgress",
    "event.rtc": "hostRtc",
    "event.remoteToken": "hostRemoteToken",
    "event.remoteTokenError": "hostRemoteTokenError",
    "event.remoteMessage": "hostRemoteMessage",
    "method.pickAlbum": "host.pickAlbum",
    "method.saveImage": "host.saveImage",
    "method.shareImage": "host.shareImage",
    "method.shareFile": "host.shareFile",
    "method.openFile": "host.openFile",
    "method.decodeVoice": "host.decodeVoice",
    "method.writeImageFile": "host.writeImageFile",
    "method.clearImageFiles": "host.clearImageFiles",
    "node.imeCloser": "host-ime-closer",
  ]

  private let table: [String: String]

  public init(_ overrides: [String: String] = [:]) {
    self.table = overrides.filter { !$0.value.isEmpty }
  }

  /// Parses a `host-names.json` style object; non-string entries (comments) are ignored.
  @objc public static func fromJSON(_ data: Data) -> HostNames? {
    guard let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return nil }
    return HostNames(object.compactMapValues { $0 as? String })
  }

  /// The name for `code`; falls back to the defaults, then to the code itself.
  @objc public func name(_ code: String) -> String {
    table[code] ?? Self.defaults[code] ?? code
  }

  /// Lynx module name for a plugin (`notify`, `call`, ...).
  @objc public func module(_ plugin: String) -> String { name("module.\(plugin)") }

  /// Global event name (`back`, `notifyOpen`, ...).
  @objc public func event(_ event: String) -> String { name("event.\(event)") }

  /// iOS Sparkling method name (`pickAlbum`, `saveImage`, ...).
  @objc public func method(_ method: String) -> String { name("method.\(method)") }

  /// A copy with `overrides` on top.
  @objc public func with(_ overrides: [String: String]) -> HostNames {
    HostNames(table.merging(overrides) { _, new in new })
  }
}
