import AudioToolbox
import Foundation
import Lynx
import LynativeKitCore
import Network
import UIKit
import UserNotifications

/// 消息通知中心代理、网络切换感知与后台延续：
/// 1. 点通知时把载荷记下，等 JS 用 `takeLaunchPayload` 取走；页面在跑时再发 notifyOpen 事件（默认 `hostNotifyOpen`）让 JS 现在来取。
///    本地消息通知的载荷是 JS 在 `showMessage` 时交的 `tap`（`{"im":{...}}`），原样交回；
///    远程 APNs 通知按同样形状拼成 `{"im":{notificationId,actionIdentifier,data}}`。
/// 2. 只在 JS 打开 `keepAlive` 时用 `NWPathMonitor` 报网络断开、恢复和切换（netChanged 事件，默认 `hostNetChanged`），
///    退入后台时用公开 API `UIApplication.beginBackgroundTask` 申请系统给的后台延续时间，到期或回前台释放。
///    不使用私有 API、静音音频或后台模式。
@objc(LNKNotifyCenter)
public final class NotifyCenter: NSObject, UNUserNotificationCenterDelegate {
  @objc public static let shared = NotifyCenter()

  /// 本地消息通知 userInfo 里放 JS 载荷的键。
  static let tapKey = "hostTap"
  static let kindKey = "hostKind"

  private let lock = NSLock()
  private var started = false
  private var launchPayload: String?
  private var keepAliveOn = false
  private var backgroundTaskId: UIBackgroundTaskIdentifier = .invalid
  private var pathMonitor: NWPathMonitor?
  private let monitorQueue = DispatchQueue(label: "io.lynativekit.notify.network")
  private var lastInterfaceSignature = ""
  private var wasSatisfied: Bool?

  /// AppDelegate 在 didFinishLaunching 返回前调用，冷启动时点开的通知也能交到这里。
  @objc public func startIfNeeded() {
    lock.lock()
    if started {
      lock.unlock()
      return
    }
    started = true
    lock.unlock()

    UNUserNotificationCenter.current().delegate = self
    let nc = NotificationCenter.default
    nc.addObserver(self, selector: #selector(handleDidBecomeActive), name: UIApplication.didBecomeActiveNotification, object: nil)
    nc.addObserver(self, selector: #selector(handleWillEnterForeground), name: UIApplication.willEnterForegroundNotification, object: nil)
    nc.addObserver(self, selector: #selector(handleDidEnterBackground), name: UIApplication.didEnterBackgroundNotification, object: nil)
  }

  func takeLaunchPayload() -> String {
    lock.lock()
    defer { lock.unlock() }
    let value = launchPayload ?? ""
    launchPayload = nil
    return value
  }

  // MARK: keep-alive

  func setKeepAlive(_ on: Bool) {
    DispatchQueue.main.async {
      guard self.keepAliveOn != on else { return }
      self.keepAliveOn = on
      if on {
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in self?.pathChanged(path) }
        monitor.start(queue: self.monitorQueue)
        self.pathMonitor = monitor
      } else {
        self.pathMonitor?.cancel()
        self.pathMonitor = nil
        self.monitorQueue.async {
          self.wasSatisfied = nil
          self.lastInterfaceSignature = ""
        }
        self.endBackgroundTaskIfNeeded()
      }
    }
  }

  private func pathChanged(_ path: NWPath) {
    let online = path.status == .satisfied
    let signature = path.availableInterfaces.map { "\($0.type):\($0.name)" }.joined(separator: ",")
    let prevOnline = wasSatisfied
    let prevSig = lastInterfaceSignature
    wasSatisfied = online
    if online { lastInterfaceSignature = signature }
    let switched = online && prevOnline == true && !prevSig.isEmpty && prevSig != signature
    // 第一次回报只记下状态。
    guard prevOnline != nil, prevOnline != online || switched else { return }
    DispatchQueue.main.async {
      HostPlugins.emit("netChanged", payload: ["online": online, "switched": switched])
    }
  }

  @objc private func handleDidBecomeActive() {
    endBackgroundTaskIfNeeded()
    if UNUserNotificationCenter.current().delegate !== self {
      UNUserNotificationCenter.current().delegate = self
    }
  }

  @objc private func handleWillEnterForeground() {
    endBackgroundTaskIfNeeded()
  }

  @objc private func handleDidEnterBackground() {
    guard keepAliveOn else { return }
    endBackgroundTaskIfNeeded()
    var taskId: UIBackgroundTaskIdentifier = .invalid
    taskId = UIApplication.shared.beginBackgroundTask(withName: "HostBackgroundContinuity") { [weak self] in
      self?.endBackgroundTask(id: taskId)
    }
    lock.lock()
    backgroundTaskId = taskId
    lock.unlock()
  }

  private func endBackgroundTaskIfNeeded() {
    lock.lock()
    let current = backgroundTaskId
    backgroundTaskId = .invalid
    lock.unlock()
    if current != .invalid {
      UIApplication.shared.endBackgroundTask(current)
    }
  }

  private func endBackgroundTask(id: UIBackgroundTaskIdentifier) {
    guard id != .invalid else { return }
    lock.lock()
    if backgroundTaskId == id {
      backgroundTaskId = .invalid
    }
    lock.unlock()
    UIApplication.shared.endBackgroundTask(id)
  }

  // MARK: - UNUserNotificationCenterDelegate

  public func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    willPresent notification: UNNotification,
    withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
  ) {
    if notification.request.trigger is UNPushNotificationTrigger {
      // 前台收到远程推送仅更新角标，前台提示由页面自己的实时通道决定。
      completionHandler([.badge])
    } else {
      // 前台不弹本地通知横幅（实时通道自己用 playCue 提示），后台由系统正常展示。
      completionHandler([])
    }
  }

  public func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    didReceive response: UNNotificationResponse,
    withCompletionHandler completionHandler: @escaping () -> Void
  ) {
    defer { completionHandler() }
    guard response.actionIdentifier == UNNotificationDefaultActionIdentifier else { return }
    let info = response.notification.request.content.userInfo
    if let action = info["action"] as? String, action == "mark_read" { return }

    let threadId = response.notification.request.content.threadIdentifier
    if !threadId.isEmpty {
      center.getDeliveredNotifications { delivered in
        let ids = delivered
          .filter { $0.request.content.threadIdentifier == threadId }
          .map { $0.request.identifier }
        if !ids.isEmpty {
          center.removeDeliveredNotifications(withIdentifiers: ids)
        }
      }
    }

    guard let tap = Self.tapPayload(response.notification.request) else { return }
    lock.lock()
    launchPayload = tap
    lock.unlock()
    // JS 用 takeLaunchPayload 取载荷；事件只提醒正在监听的 JS 现在来取。
    DispatchQueue.main.async {
      HostPlugins.emit("notifyOpen", payload: ["payload": tap])
    }
  }

  /// 本地消息通知直接用 JS 交的载荷；远程通知拼成同样的 `{"im":{notificationId,actionIdentifier,data}}`。
  private static func tapPayload(_ request: UNNotificationRequest) -> String? {
    let info = request.content.userInfo
    if let tap = info[tapKey] as? String, !tap.isEmpty { return tap }
    guard request.trigger is UNPushNotificationTrigger else { return nil }
    var data: [String: String] = [:]
    var notificationId = request.identifier
    for (k, v) in info {
      guard let key = k as? String, key != "aps", !(v is NSNull) else { continue }
      if key == "notification_id" || key == "notificationId" {
        let candidate = "\(v)"
        if !candidate.isEmpty { notificationId = candidate }
        continue
      }
      if key == "group_key" { continue }
      data[key] = "\(v)"
    }
    let envelope: [String: Any] = ["im": ["notificationId": notificationId, "actionIdentifier": "default", "data": data]]
    guard let raw = try? JSONSerialization.data(withJSONObject: envelope) else { return nil }
    return String(data: raw, encoding: .utf8)
  }
}

/// 消息通知栏、前台提示与后台支持模块（默认模块名 `HostNotify`），方法、参数和回调同 Android。
@objc(LNKNotifyModule)
public class NotifyModule: NSObject, LynxModule {
  @objc public static var name: String { HostPlugins.names.module("notify") }

  @objc public static var methodLookup: [String: String] {
    [
      "permissionState": NSStringFromSelector(#selector(permissionState(_:))),
      "requestPermission": NSStringFromSelector(#selector(requestPermission(_:))),
      "openSettings": NSStringFromSelector(#selector(openSettings)),
      "takeLaunchPayload": NSStringFromSelector(#selector(takeLaunchPayload(_:))),
      "showMessage": NSStringFromSelector(#selector(showMessage(_:callback:))),
      "clearMessageChannel": NSStringFromSelector(#selector(clearMessageChannel(_:channelType:))),
      "clearFriendRequests": NSStringFromSelector(#selector(clearFriendRequests)),
      "clearAllMessages": NSStringFromSelector(#selector(clearAllMessages)),
      "playCue": NSStringFromSelector(#selector(playCue(_:vibration:))),
      "keepAlive": NSStringFromSelector(#selector(keepAlive(_:))),
    ]
  }

  public required override init() { super.init() }
  public required init(param: Any) { super.init() }

  private static func describe(_ status: UNAuthorizationStatus) -> String {
    switch status {
    case .authorized, .provisional, .ephemeral: return "granted"
    case .notDetermined: return "undetermined"
    default: return "denied"
    }
  }

  /// "granted"、"denied" 或 "undetermined"。
  @objc func permissionState(_ callback: LynxCallbackBlock?) {
    UNUserNotificationCenter.current().getNotificationSettings { settings in
      callback?(NotifyModule.describe(settings.authorizationStatus))
    }
  }

  /// 还没决定时弹系统授权框；回之后的状态。
  @objc func requestPermission(_ callback: LynxCallbackBlock?) {
    let center = UNUserNotificationCenter.current()
    center.requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in
      center.getNotificationSettings { settings in callback?(NotifyModule.describe(settings.authorizationStatus)) }
    }
  }

  @objc func openSettings() {
    DispatchQueue.main.async {
      guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
      UIApplication.shared.open(url)
    }
  }

  /// 最近一次点开、还没取走的通知载荷，取一次就清掉（没有时回空串）。
  @objc func takeLaunchPayload(_ callback: LynxCallbackBlock?) {
    callback?(NotifyCenter.shared.takeLaunchPayload())
  }

  /// payload：notificationId、groupKey、title、body、sound、vibration、tap、data。回 "ok"、"denied" 或 "fail"。
  @objc func showMessage(_ payload: [String: Any]?, callback: LynxCallbackBlock?) {
    guard let payload = payload,
          let id = payload["notificationId"] as? String, !id.isEmpty,
          let groupKey = payload["groupKey"] as? String, !groupKey.isEmpty,
          let tap = payload["tap"] as? String, !tap.isEmpty else {
      callback?("fail")
      return
    }
    let sound = (payload["sound"] as? Bool) ?? false
    let vibration = (payload["vibration"] as? Bool) ?? false
    var info: [String: Any] = [NotifyCenter.tapKey: tap, NotifyCenter.kindKey: "im"]
    if let channel = (payload["data"] as? [String: Any])?["channel_id"] as? String { info["channel_id"] = channel }
    let content = UNMutableNotificationContent()
    content.title = (payload["title"] as? String) ?? ""
    content.body = (payload["body"] as? String) ?? ""
    content.threadIdentifier = groupKey
    content.sound = sound ? .default : nil
    content.userInfo = info
    let center = UNUserNotificationCenter.current()
    center.getNotificationSettings { settings in
      guard NotifyModule.describe(settings.authorizationStatus) == "granted" else { callback?("denied"); return }
      center.add(UNNotificationRequest(identifier: id, content: content, trigger: nil)) { error in
        if error == nil && vibration && !sound { AudioServicesPlaySystemSound(kSystemSoundID_Vibrate) }
        callback?(error == nil ? "ok" : "fail")
      }
    }
  }

  private func removeDelivered(where match: @escaping (UNNotificationContent) -> Bool) {
    let center = UNUserNotificationCenter.current()
    center.getDeliveredNotifications { delivered in
      let ids = delivered.filter { match($0.request.content) }.map { $0.request.identifier }
      if !ids.isEmpty { center.removeDeliveredNotifications(withIdentifiers: ids) }
    }
  }

  /// channelType 1 或 2；其他值两种都清。
  @objc func clearMessageChannel(_ channelId: String?, channelType: NSNumber?) {
    guard let channelId = channelId, !channelId.isEmpty else { return }
    let kind = channelType?.intValue ?? 0
    let threads: Set<String> = (kind == 1 || kind == 2)
      ? ["chat_\(kind)_\(channelId)", channelId]
      : ["chat_1_\(channelId)", "chat_2_\(channelId)", channelId]
    removeDelivered { content in
      threads.contains(content.threadIdentifier) || content.userInfo["channel_id"] as? String == channelId
    }
  }

  @objc func clearFriendRequests() {
    removeDelivered { $0.threadIdentifier == "friend_request" }
  }

  /// 退出登录、换账号时清掉全部消息通知（含远程推送留下的）。
  @objc func clearAllMessages() {
    let center = UNUserNotificationCenter.current()
    center.removeAllPendingNotificationRequests()
    center.removeAllDeliveredNotifications()
  }

  /// 前台收到别的会话新消息时的提示音／短震。
  @objc func playCue(_ sound: NSNumber?, vibration: NSNumber?) {
    if sound?.boolValue == true { AudioServicesPlaySystemSound(1007) }
    if vibration?.boolValue == true { AudioServicesPlaySystemSound(kSystemSoundID_Vibrate) }
  }

  /// true 时打开网络监听和后台延续，false 时停。
  @objc func keepAlive(_ on: NSNumber?) {
    NotifyCenter.shared.setKeepAlive(on?.boolValue == true)
  }
}
