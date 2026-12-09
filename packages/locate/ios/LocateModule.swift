import CoreLocation
import Foundation
import Lynx
import LynativeKitCore
import UIKit

/// Location module (default module name `HostLocate`): one foreground position fix from CoreLocation. No third-party location SDK,
/// no network, no background location (when-in-use only). Same JS contract as Android `LocateModule.kt`.
/// Info.plist needs `NSLocationWhenInUseUsageDescription`.
@objc(LNKLocateModule)
public class LocateModule: NSObject, LynxModule {
  @objc public static var name: String { HostPlugins.names.module("locate") }

  @objc public static var methodLookup: [String: String] {
    [
      "permissionState": NSStringFromSelector(#selector(permissionState(_:))),
      "requestPermission": NSStringFromSelector(#selector(requestPermission(_:))),
      "current": NSStringFromSelector(#selector(current(_:callback:))),
      "openSettings": NSStringFromSelector(#selector(openSettings(_:))),
    ]
  }

  public required override init() { super.init() }
  public required init(param: Any) { super.init() }

  /// "granted", "notDetermined", "denied" or "restricted".
  @objc func permissionState(_ callback: LynxCallbackBlock?) {
    DispatchQueue.main.async { callback?(Locator.shared.state()) }
  }

  /// Shows the when-in-use prompt when nothing was decided yet; calls back with the state afterwards.
  @objc func requestPermission(_ callback: LynxCallbackBlock?) {
    DispatchQueue.main.async { Locator.shared.requestPermission { callback?($0) } }
  }

  /// A JSON string `{"lat","lng","accuracy","time"}` (WGS-84, metres, epoch ms), or "denied", "timeout" or "fail".
  @objc func current(_ timeoutMs: NSNumber?, callback: LynxCallbackBlock?) {
    let ms = timeoutMs?.doubleValue ?? 15000
    let seconds = ms.isFinite && ms > 0 ? min(max(ms, 1000), 60000) / 1000 : 15
    DispatchQueue.main.async { Locator.shared.requestFix(timeout: seconds) { callback?($0) } }
  }

  /// Opens this app's page in the Settings app. Calls back "ok" or "fail".
  @objc func openSettings(_ callback: LynxCallbackBlock?) {
    DispatchQueue.main.async {
      guard let url = URL(string: UIApplication.openSettingsURLString) else { callback?("fail"); return }
      UIApplication.shared.open(url) { opened in callback?(opened ? "ok" : "fail") }
    }
  }
}

/// One CLLocationManager for the app, used on the main thread only.
private final class Locator: NSObject, CLLocationManagerDelegate {
  static let shared = Locator()

  private let manager = CLLocationManager()
  private var authorizationWaiters: [(String) -> Void] = []
  private var fixWaiters: [(String) -> Void] = []
  private var fixTimeout: DispatchWorkItem?

  private override init() {
    super.init()
    manager.delegate = self
    manager.desiredAccuracy = kCLLocationAccuracyBest
  }

  func state() -> String {
    switch manager.authorizationStatus {
    case .notDetermined: return "notDetermined"
    case .authorizedAlways, .authorizedWhenInUse: return "granted"
    case .denied: return "denied"
    case .restricted: return "restricted"
    @unknown default: return "unavailable"
    }
  }

  func requestPermission(_ reply: @escaping (String) -> Void) {
    guard manager.authorizationStatus == .notDetermined else { reply(state()); return }
    authorizationWaiters.append(reply)
    manager.requestWhenInUseAuthorization()
  }

  func requestFix(timeout: TimeInterval, reply: @escaping (String) -> Void) {
    guard state() == "granted" else { reply("denied"); return }
    fixWaiters.append(reply)
    guard fixWaiters.count == 1 else { return }
    let work = DispatchWorkItem { [weak self] in self?.finish("timeout") }
    fixTimeout = work
    DispatchQueue.main.asyncAfter(deadline: .now() + timeout, execute: work)
    manager.requestLocation()
  }

  private func finish(_ value: String) {
    fixTimeout?.cancel()
    fixTimeout = nil
    let waiters = fixWaiters
    fixWaiters.removeAll()
    waiters.forEach { $0(value) }
  }

  private static func json(_ location: CLLocation) -> String {
    let payload: [String: Any] = [
      "lat": location.coordinate.latitude,
      "lng": location.coordinate.longitude,
      "accuracy": location.horizontalAccuracy,
      "time": Int64(location.timestamp.timeIntervalSince1970 * 1000),
    ]
    guard let data = try? JSONSerialization.data(withJSONObject: payload), let text = String(data: data, encoding: .utf8) else { return "fail" }
    return text
  }

  func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
    // The callback also fires once on creation; only answer after a decision.
    guard manager.authorizationStatus != .notDetermined else { return }
    let waiters = authorizationWaiters
    authorizationWaiters.removeAll()
    let value = state()
    waiters.forEach { $0(value) }
  }

  func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
    guard !fixWaiters.isEmpty, let best = locations.last, best.horizontalAccuracy >= 0 else { return }
    finish(Self.json(best))
  }

  func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
    // kCLErrorLocationUnknown is transient; let the timeout decide.
    if (error as? CLError)?.code == .locationUnknown { return }
    guard !fixWaiters.isEmpty else { return }
    finish((error as? CLError)?.code == .denied ? "denied" : "fail")
  }
}
