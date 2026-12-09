import AudioToolbox
import Foundation
import Lynx
import LynativeKitCore
import Network
import UIKit
import UserNotifications

/// Notification center delegate, network watch and background continuity:
/// 1. A tapped notification's payload is kept until JS calls `takeLaunchPayload`; while the page runs, the notifyOpen
///    event (default `hostNotifyOpen`) tells JS to take it now. A local notification's payload is the `tap` string JS
///    passed to `show`, unchanged. A tapped remote notification becomes
///    `{"notification":{"id":…,"action":"default","data":{…}}}`, where `data` holds its userInfo fields except `aps`.
/// 2. Only while JS has `keepAlive` on: reports network loss, recovery and switches with `NWPathMonitor` (netChanged
///    event, default `hostNetChanged`), and asks for background execution time with
///    `UIApplication.beginBackgroundTask` when the app enters the background, ended on expiry or return.
///    No private API, silent audio or background modes.
/// 3. Remote notifications (APNs): `registerRemote` asks for a device token only when notifications are already
///    authorized. The host's AppDelegate forwards the token, registration failures and received remote notifications
///    here (`didRegister(deviceToken:)`, `didFailToRegister(error:)`, `didReceiveRemote(userInfo:completion:)`).
///    Tokens reach JS as the remoteToken event (default `hostRemoteToken`), failures as remoteTokenError
///    (default `hostRemoteTokenError`). Received remote notifications are queued (at most ``maxQueuedRemoteMessages``)
///    until JS calls `takeRemoteMessages`; the remoteMessage event (default `hostRemoteMessage`) tells a running page
///    to take them now. A notification received while the app was not running stays queued for the next page.
@objc(LNKNotifyCenter)
public final class NotifyCenter: NSObject, UNUserNotificationCenterDelegate {
  @objc public static let shared = NotifyCenter()

  /// userInfo key that holds the JS payload of a local notification.
  static let tapKey = "hostTap"
  /// Marks a notification posted by `show`, so `clearAll` leaves the host app's own notifications alone.
  static let shownKey = "hostShown"

  /// How a local notification is presented while the app is in the foreground. Default: not shown.
  public var foregroundPresentation: UNNotificationPresentationOptions = []

  /// How a remote notification is presented while the app is in the foreground. Default: badge only.
  public var remoteForegroundPresentation: UNNotificationPresentationOptions = [.badge]

  /// How many received remote notifications are kept for `takeRemoteMessages`; the oldest are dropped first.
  public var maxQueuedRemoteMessages = 32

  /// How long `didReceiveRemote` waits for JS before it calls the system completion handler, in seconds.
  public var remoteMessageGraceSeconds: TimeInterval = 2

  private let lock = NSLock()
  private var started = false
  private var launchPayload: String?
  private var keepAliveOn = false
  private var backgroundTaskId: UIBackgroundTaskIdentifier = .invalid
  private var pathMonitor: NWPathMonitor?
  private let monitorQueue = DispatchQueue(label: "io.lynativekit.notify.network")
  private var lastInterfaceSignature = ""
  private var wasSatisfied: Bool?
  private var deviceToken: String?
  private var remoteQueue: [[String: Any]] = []

  /// Call from `application(_:didFinishLaunchingWithOptions:)` before it returns, so a tap that launched the app is
  /// delivered here too.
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

  // MARK: remote notifications

  /// The latest device token of this process as lowercase hex, "" when none yet. Kept in memory only.
  func remoteToken() -> String {
    lock.lock()
    defer { lock.unlock() }
    return deviceToken ?? ""
  }

  /// Call from `application(_:didRegisterForRemoteNotificationsWithDeviceToken:)`.
  @objc public func didRegister(deviceToken data: Data) {
    let token = data.map { String(format: "%02x", $0) }.joined()
    guard !token.isEmpty else { return }
    lock.lock()
    deviceToken = token
    lock.unlock()
    DispatchQueue.main.async {
      HostPlugins.emit("remoteToken", payload: ["token": token])
    }
  }

  /// Call from `application(_:didFailToRegisterForRemoteNotificationsWithError:)`.
  @objc public func didFailToRegister(error: Error) {
    let message = String(error.localizedDescription.prefix(200))
    DispatchQueue.main.async {
      HostPlugins.emit("remoteTokenError", payload: ["message": message])
    }
  }

  /// Call from `application(_:didReceiveRemoteNotification:fetchCompletionHandler:)`. Queues the notification's
  /// fields (userInfo except `aps`, see ``NotifyCenter/remoteData(_:)``) for `takeRemoteMessages`, tells a running
  /// page, and calls `completion` after ``remoteMessageGraceSeconds`` so JS can act while the app is awake
  /// (`.newData` when a page is attached, `.noData` otherwise).
  @objc public func didReceiveRemote(
    userInfo: [AnyHashable: Any],
    completion: @escaping (UIBackgroundFetchResult) -> Void
  ) {
    let message: [String: Any] = ["data": Self.remoteData(userInfo)]
    lock.lock()
    remoteQueue.append(message)
    let overflow = remoteQueue.count - max(1, maxQueuedRemoteMessages)
    if overflow > 0 { remoteQueue.removeFirst(overflow) }
    lock.unlock()
    DispatchQueue.main.async {
      let attached = HostPlugins.lynxView != nil
      if attached { HostPlugins.emit("remoteMessage", payload: [:]) }
      DispatchQueue.main.asyncAfter(deadline: .now() + max(0, self.remoteMessageGraceSeconds)) {
        completion(attached ? .newData : .noData)
      }
    }
  }

  /// Every queued remote notification as a JSON array of `{"data":{…}}`, oldest first; taking them clears the queue.
  func takeRemoteMessages() -> String {
    lock.lock()
    let taken = remoteQueue
    remoteQueue.removeAll()
    lock.unlock()
    guard let raw = try? JSONSerialization.data(withJSONObject: taken), let text = String(data: raw, encoding: .utf8) else {
      return "[]"
    }
    return text
  }

  /// A remote notification's userInfo fields except `aps`. Strings stay as they are; other values are JSON-encoded
  /// (a number `5` becomes "5", an object becomes its JSON text); values JSON cannot encode are dropped.
  static func remoteData(_ info: [AnyHashable: Any]) -> [String: String] {
    var data: [String: String] = [:]
    for (k, v) in info {
      guard let key = k as? String, key != "aps", key != tapKey, !(v is NSNull) else { continue }
      if let text = v as? String {
        data[key] = text
      } else if let raw = try? JSONSerialization.data(withJSONObject: v, options: [.fragmentsAllowed]),
                let text = String(data: raw, encoding: .utf8) {
        data[key] = text
      }
    }
    return data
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
    // The first report only records the state.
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
      completionHandler(remoteForegroundPresentation)
    } else {
      completionHandler(foregroundPresentation)
    }
  }

  public func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    didReceive response: UNNotificationResponse,
    withCompletionHandler completionHandler: @escaping () -> Void
  ) {
    defer { completionHandler() }
    guard response.actionIdentifier == UNNotificationDefaultActionIdentifier else { return }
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
    // JS reads the payload with takeLaunchPayload; the event only tells a listening page to take it now.
    DispatchQueue.main.async {
      HostPlugins.emit("notifyOpen", payload: ["payload": tap])
    }
  }

  /// A local notification's payload is what JS passed; a remote one becomes `{"notification":{id,action,data}}`.
  private static func tapPayload(_ request: UNNotificationRequest) -> String? {
    let info = request.content.userInfo
    if let tap = info[tapKey] as? String, !tap.isEmpty { return tap }
    guard request.trigger is UNPushNotificationTrigger else { return nil }
    let data = remoteData(info)
    let envelope: [String: Any] = ["notification": ["id": request.identifier, "action": "default", "data": data]]
    guard let raw = try? JSONSerialization.data(withJSONObject: envelope) else { return nil }
    return String(data: raw, encoding: .utf8)
  }
}

/// Local notifications, foreground cue and keep-alive (default module name `HostNotify`). Methods, parameters and
/// callbacks match Android.
@objc(LNKNotifyModule)
public class NotifyModule: NSObject, LynxModule {
  @objc public static var name: String { HostPlugins.names.module("notify") }

  @objc public static var methodLookup: [String: String] {
    [
      "permissionState": NSStringFromSelector(#selector(permissionState(_:))),
      "requestPermission": NSStringFromSelector(#selector(requestPermission(_:))),
      "openSettings": NSStringFromSelector(#selector(openSettings)),
      "takeLaunchPayload": NSStringFromSelector(#selector(takeLaunchPayload(_:))),
      "show": NSStringFromSelector(#selector(show(_:callback:))),
      "clear": NSStringFromSelector(#selector(clear(_:))),
      "clearAll": NSStringFromSelector(#selector(clearAll)),
      "playCue": NSStringFromSelector(#selector(playCue(_:vibration:))),
      "keepAlive": NSStringFromSelector(#selector(keepAlive(_:))),
      "registerRemote": NSStringFromSelector(#selector(registerRemote(_:))),
      "remoteToken": NSStringFromSelector(#selector(remoteToken(_:))),
      "takeRemoteMessages": NSStringFromSelector(#selector(takeRemoteMessages(_:))),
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

  /// "granted", "denied" or "undetermined".
  @objc func permissionState(_ callback: LynxCallbackBlock?) {
    UNUserNotificationCenter.current().getNotificationSettings { settings in
      callback?(NotifyModule.describe(settings.authorizationStatus))
    }
  }

  /// Shows the system prompt when undecided; answers the state afterwards.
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

  /// The latest tapped notification's payload not yet taken ('' when none); taking it clears it.
  @objc func takeLaunchPayload(_ callback: LynxCallbackBlock?) {
    callback?(NotifyCenter.shared.takeLaunchPayload())
  }

  /// payload: groupKey (required), title, body, silent, tap, id. Answers "ok", "denied" or "fail".
  /// `groupKey` becomes the thread identifier; `id` (default: a new UUID) is the request identifier, so posting
  /// again with the same `id` replaces that notification. `channel` is Android only and ignored here.
  @objc func show(_ payload: [String: Any]?, callback: LynxCallbackBlock?) {
    guard let payload = payload,
          let groupKey = payload["groupKey"] as? String, !groupKey.isEmpty else {
      callback?("fail")
      return
    }
    let id = (payload["id"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? UUID().uuidString
    let silent = (payload["silent"] as? Bool) ?? false
    var info: [String: Any] = [NotifyCenter.shownKey: true]
    if let tap = payload["tap"] as? String, !tap.isEmpty { info[NotifyCenter.tapKey] = tap }
    let content = UNMutableNotificationContent()
    content.title = (payload["title"] as? String) ?? ""
    content.body = (payload["body"] as? String) ?? ""
    content.threadIdentifier = groupKey
    content.sound = silent ? nil : .default
    content.userInfo = info
    let center = UNUserNotificationCenter.current()
    center.getNotificationSettings { settings in
      guard NotifyModule.describe(settings.authorizationStatus) == "granted" else { callback?("denied"); return }
      center.add(UNNotificationRequest(identifier: id, content: content, trigger: nil)) { error in
        callback?(error == nil ? "ok" : "fail")
      }
    }
  }

  /// Removes the delivered and pending notifications whose thread identifier is `groupKey`.
  @objc func clear(_ groupKey: String?) {
    guard let groupKey = groupKey, !groupKey.isEmpty else { return }
    let center = UNUserNotificationCenter.current()
    center.getDeliveredNotifications { delivered in
      let ids = delivered.filter { $0.request.content.threadIdentifier == groupKey }.map { $0.request.identifier }
      if !ids.isEmpty { center.removeDeliveredNotifications(withIdentifiers: ids) }
    }
    center.getPendingNotificationRequests { pending in
      let ids = pending.filter { $0.content.threadIdentifier == groupKey }.map { $0.identifier }
      if !ids.isEmpty { center.removePendingNotificationRequests(withIdentifiers: ids) }
    }
  }

  /// Removes every delivered notification posted by `show` and every delivered remote notification. Notifications
  /// the host app schedules itself (pending or delivered) are left alone, as on Android.
  @objc func clearAll() {
    let center = UNUserNotificationCenter.current()
    center.getDeliveredNotifications { delivered in
      let ids = delivered.filter {
        $0.request.trigger is UNPushNotificationTrigger || $0.request.content.userInfo[NotifyCenter.shownKey] != nil
      }.map { $0.request.identifier }
      if !ids.isEmpty { center.removeDeliveredNotifications(withIdentifiers: ids) }
    }
  }

  /// A short foreground cue: system sound 1007 and/or a vibration.
  @objc func playCue(_ sound: NSNumber?, vibration: NSNumber?) {
    if sound?.boolValue == true { AudioServicesPlaySystemSound(1007) }
    if vibration?.boolValue == true { AudioServicesPlaySystemSound(kSystemSoundID_Vibrate) }
  }

  /// Asks APNs for a device token when notifications are already authorized; never prompts. Answers "ok" (the token
  /// follows as the remoteToken event, or a failure as remoteTokenError) or "denied".
  @objc func registerRemote(_ callback: LynxCallbackBlock?) {
    UNUserNotificationCenter.current().getNotificationSettings { settings in
      guard NotifyModule.describe(settings.authorizationStatus) == "granted" else { callback?("denied"); return }
      DispatchQueue.main.async {
        UIApplication.shared.registerForRemoteNotifications()
        callback?("ok")
      }
    }
  }

  /// The latest device token of this process (lowercase hex), "" when none yet.
  @objc func remoteToken(_ callback: LynxCallbackBlock?) {
    callback?(NotifyCenter.shared.remoteToken())
  }

  /// Every received remote notification not yet taken, as a JSON array of `{"data":{…}}`; taking them clears them.
  @objc func takeRemoteMessages(_ callback: LynxCallbackBlock?) {
    callback?(NotifyCenter.shared.takeRemoteMessages())
  }

  /// true starts the network watch and background continuity; false stops them.
  @objc func keepAlive(_ on: NSNumber?) {
    NotifyCenter.shared.setKeepAlive(on?.boolValue == true)
  }
}
