import AVFoundation
import Foundation
import LynativeKitCore
import UIKit
import WebKit

/// Call media on iOS, same approach as Android: one WKWebView (WebRTC) runs the Agora web SDK `agora-rtc-sdk-ng`
/// (read with ``HostPlugins/readBundleFile(_:)`` at ``CallPlugin/sdkPath``: a sealed hot-update version first, then
/// the app bundle). No native RTC SDK is linked.
/// - The control page is loaded with loadHTMLString under the virtual origin `https://rtc-host.invalid/` (a secure
///   context, so getUserMedia works); the SDK is injected as a WKUserScript at document start, nothing local goes
///   over the network; the only traffic is the RTC provider's own signalling and media.
/// - WKUIDelegate grants WebRTC capture only to that origin's main frame and only once the system microphone /
///   camera permission is granted; WebKit's own prompt is never shown.
/// - The single WKWebView is parked in a 1×1 hidden container for voice and laid over the `<agora-video>` slots
///   (``LNKCallViewUI``) for video: local preview, or remote full slot + local picture-in-picture.
/// - Every initialize creates a new engineId, answered and carried in every rtc event so JS drops stale events.
/// - Earpiece / speaker via AVAudioSession (playAndRecord + voiceChat, overrideOutputAudioPort), restored on leave.
/// The control page script (window.__hostRtc, HostRtcBridge onPageReady / onResult / onEvent) is byte-identical to
/// Android; iOS only adds a document-start shim wiring HostRtcBridge to a WKScriptMessageHandler.
/// All state is read and written on the main thread.
enum RtcWebHost {
  typealias Done = (Bool, Int, String) -> Void

  static let originHost = "rtc-host.invalid"
  private static let baseURL = URL(string: "https://rtc-host.invalid/")!
  private static let bridgeName = "hostRtcBridge"
  /// When the control page has not reported ready within this time (for example the WebContent process failed to
  /// start), pending calls fail instead of waiting forever.
  private static let readyTimeout: TimeInterval = 10

  private struct Pending {
    let run: () -> Void
    let fail: () -> Void
  }

  private final class Session {
    let id: Int
    let webView: WKWebView
    let gate: WebGate
    var pageReady = false
    var callJoined = false
    var disposed = false
    var pending: [Pending] = []
    var callbacks: [Int: Done] = [:]

    init(id: Int, webView: WKWebView, gate: WebGate) {
      self.id = id
      self.webView = webView
      self.gate = gate
    }
  }

  private struct SavedAudio {
    let category: AVAudioSession.Category
    let mode: AVAudioSession.Mode
    let options: AVAudioSession.CategoryOptions
  }

  private static var nextSessionId = 1
  private static var nextReqId = 1
  private static var current: Session?
  private static var currentAppId: String?
  private static var videoEnabled = false
  private static var speakerEnabled = false
  private static var savedAudio: SavedAudio?
  private static var routeObserver: NSObjectProtocol?
  private static var parking: UIView?

  // MARK: - Call contract (called by CallModule)

  static func initialize(appId: String, done: @escaping (Bool, Int, String, Int?) -> Void) {
    onMain {
      if let existing = current, !existing.disposed, currentAppId == appId {
        invoke(existing, "initialize", ["appId": appId]) { ok, code, msg in done(ok, code, msg, existing.id) }
        return
      }
      releaseInternal()
      let session = createSession()
      current = session
      currentAppId = appId
      videoEnabled = false
      speakerEnabled = false
      LNKCallSlots.onChange = { RtcWebHost.syncSurfaces() }
      syncSurfaces()
      invoke(session, "initialize", ["appId": appId]) { ok, code, msg in
        if !ok && current === session { releaseInternal() }
        done(ok, code, msg, session.id)
      }
    }
  }

  static func configureVideo(_ video: Bool, done: @escaping Done) {
    onMain {
      guard let session = current, !session.disposed else { return done(false, -3, "engine") }
      videoEnabled = video
      speakerEnabled = video
      invoke(session, "configureVideo", ["video": video]) { ok, code, msg in
        syncSurfaces()
        done(ok, code, msg)
      }
    }
  }

  static func join(token: String, channel: String, uid: UInt32, account: String?, done: @escaping Done) {
    onMain {
      guard let session = current, !session.disposed else { return done(false, -3, "engine") }
      var payload: [String: Any] = ["token": token, "channel": channel, "video": videoEnabled]
      if let account, !account.isEmpty { payload["account"] = account } else { payload["uid"] = NSNumber(value: uid) }
      enterCommunicationAudio(speaker: speakerEnabled)
      session.callJoined = true
      invoke(session, "join", payload) { ok, code, msg in
        if !ok && current === session {
          session.callJoined = false
          restoreAudio()
        } else if ok {
          applySpeaker(speakerEnabled)
          syncSurfaces()
        }
        done(ok, code, msg)
      }
    }
  }

  static func leave(done: @escaping Done) {
    onMain {
      releaseInternal()
      done(true, 0, "")
    }
  }

  static func enableMicrophone(_ enabled: Bool, done: @escaping Done) {
    onMain {
      guard let session = current else { return done(false, -3, "engine") }
      invoke(session, "enableMicrophone", ["enabled": enabled], done)
    }
  }

  static func setSpeakerphone(_ enabled: Bool, done: @escaping Done) {
    onMain {
      guard let session = current, !session.disposed else { return done(false, -3, "engine") }
      speakerEnabled = enabled
      applySpeaker(enabled)
      emit(session.id, "audioRoute", ["routing": enabled ? 3 : 1])
      done(true, 0, "")
    }
  }

  static func enableCamera(_ enabled: Bool, done: @escaping Done) {
    onMain {
      guard let session = current else { return done(false, -3, "engine") }
      invoke(session, "enableCamera", ["enabled": enabled]) { ok, code, msg in
        syncSurfaces()
        done(ok, code, msg)
      }
    }
  }

  static func switchCamera(done: @escaping Done) {
    onMain {
      guard let session = current else { return done(false, -3, "engine") }
      invoke(session, "switchCamera", [:], done)
    }
  }

  static func renewToken(_ token: String, done: @escaping Done) {
    onMain {
      guard let session = current else { return done(false, -3, "engine") }
      invoke(session, "renewToken", ["token": token], done)
    }
  }

  // MARK: - Session

  private static func createSession() -> Session {
    let id = nextSessionId
    nextSessionId += 1
    let gate = WebGate(sessionId: id)

    let controller = WKUserContentController()
    controller.add(gate.messages, name: bridgeName)
    controller.addUserScript(WKUserScript(source: bridgeShim, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    if let sdk = loadSdk() {
      // The control page loads no external script: the SDK is injected before the page script. Without the SDK the
      // page's fallback answers every call with AgoraRTC_missing.
      controller.addUserScript(WKUserScript(source: sdk, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    }

    let config = WKWebViewConfiguration()
    config.userContentController = controller
    config.websiteDataStore = .nonPersistent()
    config.allowsInlineMediaPlayback = true
    config.mediaTypesRequiringUserActionForPlayback = []
    config.allowsAirPlayForMediaPlayback = false
    config.allowsPictureInPictureMediaPlayback = false

    let webView = WKWebView(frame: CGRect(x: 0, y: 0, width: 1, height: 1), configuration: config)
    webView.isOpaque = false
    webView.backgroundColor = .clear
    webView.scrollView.backgroundColor = .clear
    webView.scrollView.isScrollEnabled = false
    webView.scrollView.contentInsetAdjustmentBehavior = .never
    webView.isUserInteractionEnabled = false
    webView.accessibilityElementsHidden = true
    webView.uiDelegate = gate
    webView.navigationDelegate = gate

    let session = Session(id: id, webView: webView, gate: gate)
    webView.loadHTMLString(pageHTML, baseURL: baseURL)
    DispatchQueue.main.asyncAfter(deadline: .now() + readyTimeout) { [weak session] in
      guard let session, current === session, !session.disposed, !session.pageReady else { return }
      NSLog("[RtcWebHost] control page not ready after %.0fs", readyTimeout)
      failPending(session, code: -4, message: "page_not_ready")
    }
    return session
  }

  /// The web SDK file, read through the host's bundle file readers (sealed hot-update version first, then the app bundle).
  private static func loadSdk() -> String? {
    let sdkPath = CallPlugin.sdkPath
    if let data = HostPlugins.readBundleFile(sdkPath), let text = String(data: data, encoding: .utf8) { return text }
    NSLog("[RtcWebHost] Missing %@ in the bundle file readers and the app bundle", sdkPath)
    return nil
  }

  private static func invoke(_ session: Session, _ method: String, _ args: [String: Any], _ done: @escaping Done) {
    if session.disposed { return done(false, -3, "disposed") }
    let run: () -> Void = {
      if session.disposed { return done(false, -3, "disposed") }
      guard let methodJson = json(method), let argsJson = json(args) else { return done(false, -2, "args") }
      let reqId = nextReqId
      nextReqId += 1
      session.callbacks[reqId] = done
      let script = "window.__hostRtc ? window.__hostRtc.invoke(\(reqId), \(methodJson), \(argsJson)) : false;"
      session.webView.evaluateJavaScript(script) { result, _ in
        // The control page script is not running (no __hostRtc): fail now instead of leaving the callback hanging.
        if (result as? Bool) != true {
          session.callbacks.removeValue(forKey: reqId)?(false, -4, "sdk_not_loaded")
        }
      }
    }
    if session.pageReady {
      run()
    } else {
      session.pending.append(Pending(run: run, fail: { done(false, -4, "page_not_ready") }))
    }
  }

  private static func evaluateWhenReady(_ session: Session, _ script: String) {
    let run: () -> Void = {
      if !session.disposed { session.webView.evaluateJavaScript(script, completionHandler: nil) }
    }
    if session.pageReady { run() } else { session.pending.append(Pending(run: run, fail: {})) }
  }

  private static func failPending(_ session: Session, code: Int, message: String) {
    let pending = session.pending
    session.pending = []
    let callbacks = session.callbacks
    session.callbacks = [:]
    for item in pending { item.fail() }
    for (_, callback) in callbacks { callback(false, code, message) }
  }

  private static func releaseInternal() {
    guard let session = current else { return }
    current = nil
    currentAppId = nil
    videoEnabled = false
    speakerEnabled = false
    session.disposed = true
    session.callJoined = false
    failPending(session, code: -5, message: "released")

    let webView = session.webView
    var cleaned = false
    let destroy: () -> Void = {
      if cleaned { return }
      cleaned = true
      // Stop capture first (these two methods exist since iOS 15), then tear down the bridge and the page; the last
      // strong reference goes with this closure and the WKWebView with it.
      webView.setMicrophoneCaptureState(.none, completionHandler: nil)
      webView.setCameraCaptureState(.none, completionHandler: nil)
      webView.configuration.userContentController.removeScriptMessageHandler(forName: bridgeName)
      webView.configuration.userContentController.removeAllUserScripts()
      webView.uiDelegate = nil
      webView.navigationDelegate = nil
      webView.stopLoading()
      webView.loadHTMLString("", baseURL: nil)
      webView.removeFromSuperview()
      withExtendedLifetime(session) {}
      removeParkingIfIdle()
      // A newer call that has already joined owns the audio session: leave it alone.
      if current?.callJoined != true { restoreAudio() }
    }
    if session.pageReady {
      webView.evaluateJavaScript("window.__hostRtc && window.__hostRtc.dispose();") { _, _ in
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.22, execute: destroy)
      }
      DispatchQueue.main.asyncAfter(deadline: .now() + 0.8, execute: destroy)
    } else {
      destroy()
    }
  }

  // MARK: - Bridge messages (main thread, from MessageSink / WebGate)

  fileprivate static func receive(sessionId: Int, body: Any) {
    guard let session = current, session.id == sessionId, !session.disposed,
          let message = body as? [String: Any], let kind = message["kind"] as? String else { return }
    switch kind {
    case "ready":
      if session.pageReady { return }
      session.pageReady = true
      let tasks = session.pending
      session.pending = []
      for task in tasks { task.run() }
    case "result":
      guard let reqId = (message["reqId"] as? NSNumber)?.intValue else { return }
      let ok = (message["ok"] as? NSNumber)?.boolValue ?? false
      let code = (message["code"] as? NSNumber)?.intValue ?? 0
      let text = message["message"] as? String ?? ""
      session.callbacks.removeValue(forKey: reqId)?(ok, code, text)
    case "event":
      guard let raw = message["json"] as? String, let data = raw.data(using: .utf8),
            let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
            let type = object["type"] as? String, !type.isEmpty else { return }
      var fields: [String: Any] = [:]
      if let channel = object["channel"] { fields["channel"] = channel as? String ?? "" }
      if let uid = object["uid"] as? NSNumber { fields["uid"] = uid.doubleValue }
      for key in ["reason", "state", "code", "routing"] {
        if let value = object[key] as? NSNumber { fields[key] = value.intValue }
      }
      if let muted = object["muted"] as? NSNumber { fields["muted"] = muted.boolValue }
      emit(session.id, type, fields)
    default:
      break
    }
  }

  /// The system killed the WebContent process: pending calls fail; a joined call is reported as a connection failure
  /// (state 5) so JS can hang up and call leave.
  fileprivate static func contentProcessGone(sessionId: Int) {
    guard let session = current, session.id == sessionId, !session.disposed else { return }
    NSLog("[RtcWebHost] web content process terminated")
    session.pageReady = false
    failPending(session, code: -6, message: "web_process_gone")
    if session.callJoined { emit(session.id, "connectionState", ["state": 5, "reason": 0]) }
  }

  fileprivate static func isLive(sessionId: Int) -> Bool {
    guard let session = current else { return false }
    return session.id == sessionId && !session.disposed
  }

  private static func emit(_ sessionId: Int, _ type: String, _ fields: [String: Any] = [:]) {
    var payload = fields
    payload["type"] = type
    payload["engineId"] = String(sessionId)
    HostPlugins.emit("rtc", payload: payload)
  }

  // MARK: - Surfaces

  /// Same rules as Android syncSurfacesOnMain: the newest attached remote slot (uid > 0) hosts the WKWebView with the
  /// remote video full size and the local preview as picture-in-picture at the local slot's position; with no remote
  /// slot the local slot hosts it; with neither it waits in the 1×1 parking view so voice keeps running in a window.
  static func syncSurfaces() {
    guard let session = current, !session.disposed else {
      removeParkingIfIdle()
      return
    }
    let attached = LNKCallSlots.bound().filter { $0.slotView.window != nil }
    let remote = attached.last(where: { !$0.isLocalSlot && $0.remoteUid > 0 })
    let local = attached.last(where: { $0.isLocalSlot })
    let target: UIView? = remote?.slotView ?? local?.slotView ?? ensureParking()

    let webView = session.webView
    if let target {
      // insertSubview moves the view without removeFromSuperview, so the WKWebView never leaves the window while moving
      // within it.
      if webView.superview !== target { target.insertSubview(webView, at: 0) }
      webView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
      if webView.frame != target.bounds { webView.frame = target.bounds }
    }

    var layout: [String: Any] = ["mode": "parked"]
    if let remote {
      let host = remote.slotView
      let rw = host.bounds.width, rh = host.bounds.height
      if let local, rw > 0, rh > 0, local.slotView.bounds.width > 0, local.slotView.bounds.height > 0 {
        let rect = local.slotView.convert(local.slotView.bounds, to: host)
        layout = [
          "mode": "dual",
          "remoteUid": NSNumber(value: remote.remoteUid),
          "leftPct": Double((rect.minX - host.bounds.minX) * 100 / rw),
          "topPct": Double((rect.minY - host.bounds.minY) * 100 / rh),
          "widthPct": Double(rect.width * 100 / rw),
          "heightPct": Double(rect.height * 100 / rh),
        ]
      } else {
        layout = ["mode": "remote", "remoteUid": NSNumber(value: remote.remoteUid)]
      }
    } else if local != nil {
      layout = ["mode": "local"]
    }
    guard let payload = json(layout) else { return }
    evaluateWhenReady(session, "window.__hostRtc && window.__hostRtc.syncLayout(\(payload));")
  }

  private static func hostWindow() -> UIWindow? {
    if let window = HostPlugins.lynxView?.window { return window }
    let windows = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.flatMap { $0.windows }
    return windows.first(where: { $0.isKeyWindow }) ?? windows.first
  }

  private static func ensureParking() -> UIView? {
    guard let window = hostWindow() else { return nil }
    if let existing = parking, existing.window === window { return existing }
    parking?.removeFromSuperview()
    let container = UIView(frame: CGRect(x: 0, y: 0, width: 1, height: 1))
    container.alpha = 0.01
    container.clipsToBounds = true
    container.isUserInteractionEnabled = false
    container.accessibilityElementsHidden = true
    window.addSubview(container)
    parking = container
    return container
  }

  private static func removeParkingIfIdle() {
    guard current == nil, let container = parking, container.subviews.isEmpty else { return }
    container.removeFromSuperview()
    parking = nil
  }

  // MARK: - Audio

  private static func enterCommunicationAudio(speaker: Bool) {
    let audio = AVAudioSession.sharedInstance()
    if savedAudio == nil {
      savedAudio = SavedAudio(category: audio.category, mode: audio.mode, options: audio.categoryOptions)
    }
    do {
      try audio.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetooth])
      try audio.setActive(true)
    } catch {
      NSLog("[RtcWebHost] audio session: %@", error.localizedDescription)
    }
    if routeObserver == nil {
      // WebKit may reset the category when capture starts, and a category change drops the output override: apply the
      // current earpiece / speaker choice again.
      routeObserver = NotificationCenter.default.addObserver(
        forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main
      ) { note in
        let raw = (note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? NSNumber)?.uintValue ?? 0
        guard AVAudioSession.RouteChangeReason(rawValue: raw) == .categoryChange, current?.callJoined == true else { return }
        applySpeaker(speakerEnabled)
      }
    }
    applySpeaker(speaker)
  }

  private static func applySpeaker(_ enabled: Bool) {
    let audio = AVAudioSession.sharedInstance()
    guard audio.category == .playAndRecord else { return }
    let wanted: AVAudioSession.PortOverride = enabled ? .speaker : .none
    do { try audio.overrideOutputAudioPort(wanted) } catch {
      NSLog("[RtcWebHost] speaker override: %@", error.localizedDescription)
    }
  }

  private static func restoreAudio() {
    if let observer = routeObserver {
      NotificationCenter.default.removeObserver(observer)
      routeObserver = nil
    }
    guard let saved = savedAudio else { return }
    savedAudio = nil
    let audio = AVAudioSession.sharedInstance()
    try? audio.overrideOutputAudioPort(.none)
    try? audio.setCategory(saved.category, mode: saved.mode, options: saved.options)
    if current == nil { try? audio.setActive(false, options: .notifyOthersOnDeactivation) }
  }

  // MARK: - Helpers

  private static func json(_ value: Any) -> String? {
    guard let data = try? JSONSerialization.data(withJSONObject: value, options: [.fragmentsAllowed]) else { return nil }
    return String(data: data, encoding: .utf8)
  }

  private static func onMain(_ body: @escaping () -> Void) {
    Thread.isMainThread ? body() : DispatchQueue.main.async(execute: body)
  }

  // MARK: - WebKit delegates

  /// WKWebView holds uiDelegate / navigationDelegate weakly, so Session holds this object strongly. The script message
  /// handler is held strongly by WKUserContentController, so it lives in a separate MessageSink that does not point back
  /// to Session, avoiding a retain cycle.
  private final class WebGate: NSObject, WKUIDelegate, WKNavigationDelegate {
    let sessionId: Int
    let messages: MessageSink

    init(sessionId: Int) {
      self.sessionId = sessionId
      self.messages = MessageSink(sessionId: sessionId)
      super.init()
    }

    /// Grants WebRTC capture only to the virtual origin's main frame, and only when the system permission is already
    /// granted (JS requests microphone / camera permission before starting a call).
    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                 initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                 decisionHandler: @escaping (WKPermissionDecision) -> Void) {
      guard RtcWebHost.isLive(sessionId: sessionId), frame.isMainFrame,
            origin.protocol == "https", origin.host == RtcWebHost.originHost else { return decisionHandler(.deny) }
      let mic = AVCaptureDevice.authorizationStatus(for: .audio) == .authorized
      let camera = AVCaptureDevice.authorizationStatus(for: .video) == .authorized
      let allowed: Bool
      switch type {
      case .microphone: allowed = mic
      case .camera: allowed = camera
      case .cameraAndMicrophone: allowed = mic && camera
      @unknown default: allowed = false
      }
      decisionHandler(allowed ? .grant : .deny)
    }

    /// The control page stays on the virtual origin and never navigates anywhere else.
    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
      let url = navigationAction.request.url
      let blank = url == nil || url?.absoluteString == "about:blank"
      let local = url?.scheme == "https" && url?.host == RtcWebHost.originHost && navigationAction.targetFrame?.isMainFrame == true
      decisionHandler(blank || local ? .allow : .cancel)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
      RtcWebHost.contentProcessGone(sessionId: sessionId)
    }
  }

  private final class MessageSink: NSObject, WKScriptMessageHandler {
    let sessionId: Int

    init(sessionId: Int) {
      self.sessionId = sessionId
      super.init()
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
      guard message.frameInfo.isMainFrame, message.frameInfo.securityOrigin.host == RtcWebHost.originHost else { return }
      RtcWebHost.receive(sessionId: sessionId, body: message.body)
    }
  }

  // MARK: - Page

  /// On Android HostRtcBridge is injected with addJavascriptInterface; iOS defines an object of the same name at
  /// document start that forwards to a WKScriptMessageHandler.
  private static let bridgeShim = #"""
(function () {
  'use strict';
  var handlers = window.webkit && window.webkit.messageHandlers;
  var sink = handlers && handlers.hostRtcBridge;
  if (!sink) return;
  function post(payload) { try { sink.postMessage(payload); } catch (_) {} }
  window.HostRtcBridge = {
    onPageReady: function () { post({ kind: 'ready' }); },
    onResult: function (reqId, ok, code, message) {
      post({ kind: 'result', reqId: reqId | 0, ok: !!ok, code: code | 0, message: String(message || '') });
    },
    onEvent: function (json) { post({ kind: 'event', json: String(json || '') }); }
  };
})();
"""#

  /// Same as Android RtcWebHost.RTC_PAGE_HTML without `<script src="/agora-rtc-sdk-ng.min.js">` (iOS injects the SDK
  /// as a WKUserScript).
  private static let pageHTML = #"""
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<style>
  html, body {
    margin: 0;
    padding: 0;
    width: 100%;
    height: 100%;
    overflow: hidden;
    background: transparent;
    user-select: none;
    -webkit-user-select: none;
  }
  #stage {
    position: relative;
    width: 100%;
    height: 100%;
    overflow: hidden;
    background: transparent;
  }
  #remote-player, #local-player {
    position: absolute;
    overflow: hidden;
    background: #172b4d;
    opacity: 0;
    pointer-events: none;
  }
  #remote-player {
    left: 0;
    top: 0;
    width: 100%;
    height: 100%;
    z-index: 1;
  }
  #local-player {
    left: 0;
    top: 0;
    width: 100%;
    height: 100%;
    z-index: 2;
    border-radius: 16px;
  }
  #remote-player video, #local-player video {
    width: 100% !important;
    height: 100% !important;
    object-fit: cover !important;
  }
</style>
</head>
<body>
<div id="stage">
  <div id="remote-player"></div>
  <div id="local-player"></div>
</div>
<script>
(function () {
  'use strict';
  var bridge = window.HostRtcBridge;
  function sendEvent(payload) {
    try { bridge && bridge.onEvent(JSON.stringify(payload)); } catch (_) {}
  }
  function sendResult(reqId, ok, code, message) {
    try { bridge && bridge.onResult(reqId, !!ok, code | 0, String(message || '')); } catch (_) {}
  }

  if (typeof window.AgoraRTC === 'undefined') {
    window.__hostRtc = {
      invoke: function (reqId) { sendResult(reqId, false, -4, 'AgoraRTC_missing'); },
      syncLayout: function () {},
      dispose: function () {}
    };
    try { bridge && bridge.onPageReady(); } catch (_) {}
    return;
  }

  var AgoraRTC = window.AgoraRTC;
  try {
    AgoraRTC.setLogLevel(2);
    if (typeof AgoraRTC.disableLogUpload === 'function') AgoraRTC.disableLogUpload();
  } catch (_) {}

  var remoteEl = document.getElementById('remote-player');
  var localEl = document.getElementById('local-player');

  var client = null;
  var currentAppId = '';
  var videoMode = false;
  var micEnabled = true;
  var cameraEnabled = true;
  var facingMode = 'user';
  var currentCameraDeviceId = '';
  var localAudioTrack = null;
  var localVideoTrack = null;
  var audioPublished = false;
  var videoPublished = false;
  var joined = false;
  var disposing = false;
  var epoch = 0;

  var rawToNumUid = new Map();
  var numToRawUid = new Map();
  var remoteVideoTracks = new Map();
  var remoteAudioTracks = new Map();
  var layoutState = { mode: 'parked', remoteUid: 0, leftPct: 0, topPct: 0, widthPct: 100, heightPct: 100 };
  var playingRemoteUid = 0;

  function registerUid(raw) {
    var key = String(raw);
    if (rawToNumUid.has(key)) return rawToNumUid.get(key);
    var num = 0;
    if (typeof raw === 'number' && isFinite(raw) && raw > 0) {
      num = (raw >>> 0) || 1;
    } else if (/^[0-9]{1,20}$/.test(key)) {
      for (var i = 0; i < key.length; i++) {
        num = (num * 10 + (key.charCodeAt(i) - 48)) % 4294967296;
      }
      if (num === 0) num = 1;
    } else {
      var h = 2166136261;
      for (var j = 0; j < key.length; j++) {
        h ^= key.charCodeAt(j);
        h = Math.imul(h, 16777619);
      }
      num = (h >>> 0) || 1;
    }
    while (numToRawUid.has(num) && String(numToRawUid.get(num)) !== key) {
      num = ((num + 1) >>> 0) || 1;
    }
    rawToNumUid.set(key, num);
    numToRawUid.set(num, raw);
    return num;
  }

  function resumeVideos() {
    var videos = document.querySelectorAll('video');
    for (var i = 0; i < videos.length; i++) {
      var v = videos[i];
      if (v && v.paused) {
        try { v.play().catch(function () {}); } catch (_) {}
      }
    }
  }

  function applyLayout() {
    var mode = layoutState.mode;
    if (mode === 'dual') {
      remoteEl.style.opacity = '1';
      remoteEl.style.zIndex = '1';
      localEl.style.left = layoutState.leftPct + '%';
      localEl.style.top = layoutState.topPct + '%';
      localEl.style.width = layoutState.widthPct + '%';
      localEl.style.height = layoutState.heightPct + '%';
      localEl.style.borderRadius = '16px';
      localEl.style.opacity = (videoMode && cameraEnabled && localVideoTrack) ? '1' : '0';
      localEl.style.zIndex = '2';
    } else if (mode === 'remote') {
      remoteEl.style.opacity = '1';
      remoteEl.style.zIndex = '1';
      localEl.style.opacity = '0';
      localEl.style.zIndex = '0';
    } else if (mode === 'local') {
      remoteEl.style.opacity = '0';
      remoteEl.style.zIndex = '0';
      localEl.style.left = '0%';
      localEl.style.top = '0%';
      localEl.style.width = '100%';
      localEl.style.height = '100%';
      localEl.style.borderRadius = '16px';
      localEl.style.opacity = (videoMode && cameraEnabled && localVideoTrack) ? '1' : '0';
      localEl.style.zIndex = '2';
    } else {
      remoteEl.style.opacity = '0';
      localEl.style.opacity = '0';
    }

    var targetUid = (mode === 'dual' || mode === 'remote') ? (layoutState.remoteUid >>> 0) : 0;
    if (targetUid > 0 && remoteVideoTracks.has(targetUid)) {
      var rTrack = remoteVideoTracks.get(targetUid);
      if (playingRemoteUid !== targetUid || !rTrack.isPlaying) {
        playingRemoteUid = targetUid;
        try { rTrack.play(remoteEl, { fit: 'cover' }); } catch (_) {}
      }
    }
    if (videoMode && cameraEnabled && localVideoTrack && (mode === 'local' || mode === 'dual')) {
      if (!localVideoTrack.isPlaying) {
        try { localVideoTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' }); } catch (_) {}
      }
    }
    resumeVideos();
  }

  function closeTracks() {
    if (localVideoTrack) {
      try { localVideoTrack.stop(); } catch (_) {}
      try { localVideoTrack.close(); } catch (_) {}
      localVideoTrack = null;
    }
    if (localAudioTrack) {
      try { localAudioTrack.stop(); } catch (_) {}
      try { localAudioTrack.close(); } catch (_) {}
      localAudioTrack = null;
    }
    remoteVideoTracks.clear();
    remoteAudioTracks.clear();
    playingRemoteUid = 0;
    audioPublished = false;
    videoPublished = false;
  }

  async function teardownClient() {
    var prev = client;
    client = null;
    joined = false;
    closeTracks();
    if (prev) {
      try { prev.removeAllListeners(); } catch (_) {}
      try { await prev.leave(); } catch (_) {}
    }
  }

  function attachClientListeners(c, myEpoch) {
    c.on('user-joined', function (user) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(user.uid);
      sendEvent({ type: 'userJoined', uid: uid });
    });

    c.on('user-left', function (user, reason) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(user.uid);
      remoteVideoTracks.delete(uid);
      remoteAudioTracks.delete(uid);
      if (playingRemoteUid === uid) playingRemoteUid = 0;
      var reasonCode = reason === 'ServerTimeOut' ? 1 : reason === 'BecomeAudience' ? 2 : 0;
      sendEvent({ type: 'userOffline', uid: uid, reason: reasonCode });
    });

    c.on('user-published', async function (user, mediaType) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(user.uid);
      try {
        await c.subscribe(user, mediaType);
      } catch (_) {
        return;
      }
      if (disposing || myEpoch !== epoch) return;
      if (mediaType === 'audio' && user.audioTrack) {
        remoteAudioTracks.set(uid, user.audioTrack);
        try { user.audioTrack.play(); } catch (_) {}
        sendEvent({ type: 'userMuteAudio', uid: uid, muted: false });
      } else if (mediaType === 'video' && user.videoTrack) {
        remoteVideoTracks.set(uid, user.videoTrack);
        playingRemoteUid = uid;
        try { user.videoTrack.play(remoteEl, { fit: 'cover' }); } catch (_) {}
        applyLayout();
        sendEvent({ type: 'remoteVideoState', uid: uid, state: 2, reason: 6 });
      }
    });

    c.on('user-unpublished', function (user, mediaType) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(user.uid);
      if (mediaType === 'audio') {
        remoteAudioTracks.delete(uid);
        sendEvent({ type: 'userMuteAudio', uid: uid, muted: true });
      } else if (mediaType === 'video') {
        remoteVideoTracks.delete(uid);
        if (playingRemoteUid === uid) playingRemoteUid = 0;
        sendEvent({ type: 'remoteVideoState', uid: uid, state: 0, reason: 5 });
      }
    });

    c.on('user-info-updated', function (rawUid, msg) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(rawUid);
      if (msg === 'mute-audio') {
        sendEvent({ type: 'userMuteAudio', uid: uid, muted: true });
      } else if (msg === 'unmute-audio') {
        sendEvent({ type: 'userMuteAudio', uid: uid, muted: false });
      } else if (msg === 'mute-video' || msg === 'disable-local-video') {
        sendEvent({ type: 'remoteVideoState', uid: uid, state: 0, reason: 5 });
      } else if (msg === 'unmute-video' || msg === 'enable-local-video') {
        if (remoteVideoTracks.has(uid)) {
          sendEvent({ type: 'remoteVideoState', uid: uid, state: 2, reason: 6 });
        }
      }
    });

    c.on('connection-state-change', function (curState, revState, reason) {
      if (disposing || myEpoch !== epoch) return;
      if (curState === 'DISCONNECTED' && (!reason || reason === 'LEAVE')) return;
      var fatalReasons = {
        UID_BANNED: 1,
        IP_BANNED: 1,
        CHANNEL_BANNED: 1,
        SERVER_ERROR: 1,
        JOIN_FAILED: 1,
        CERT_INVALID: 1
      };
      var stateCode = curState === 'CONNECTING' ? 2
        : curState === 'CONNECTED' ? 3
        : curState === 'RECONNECTING' ? 4
        : (curState === 'DISCONNECTED' && reason && fatalReasons[reason]) ? 5 : 1;
      sendEvent({ type: 'connectionState', state: stateCode, reason: 0 });
      if (curState === 'DISCONNECTED' && revState === 'RECONNECTING' && reason !== 'LEAVE') {
        sendEvent({ type: 'connectionLost' });
      }
    });

    c.on('token-privilege-will-expire', function () {
      if (!disposing && myEpoch === epoch) sendEvent({ type: 'tokenWillExpire' });
    });

    c.on('token-privilege-did-expire', function () {
      if (!disposing && myEpoch === epoch) sendEvent({ type: 'requestToken' });
    });
  }

  async function ensureVideoTrack() {
    if (localVideoTrack) return localVideoTrack;
    try {
      localVideoTrack = await AgoraRTC.createCameraVideoTrack({
        encoderConfig: { width: 640, height: 480, frameRate: 15 },
        facingMode: facingMode
      });
    } catch (_) {
      localVideoTrack = await AgoraRTC.createCameraVideoTrack({
        encoderConfig: { width: 640, height: 480, frameRate: 15 }
      });
    }
    try {
      var trackMedia = localVideoTrack.getMediaStreamTrack && localVideoTrack.getMediaStreamTrack();
      var settings = trackMedia && trackMedia.getSettings ? trackMedia.getSettings() : null;
      if (settings && settings.deviceId) currentCameraDeviceId = settings.deviceId;
    } catch (_) {}
    return localVideoTrack;
  }

  var queue = Promise.resolve();

  function enqueue(reqId, fn) {
    queue = queue.then(async function () {
      if (disposing) {
        sendResult(reqId, false, -5, 'disposed');
        return;
      }
      try {
        await fn();
        sendResult(reqId, true, 0, '');
      } catch (err) {
        var msg = (err && (err.message || err.code)) ? String(err.message || err.code) : 'rtc_error';
        sendResult(reqId, false, -1, msg);
      }
    });
  }

  var handlers = {
    initialize: async function (args) {
      var appId = String(args.appId || '').trim();
      if (!appId) throw new Error('appId');
      if (client && currentAppId === appId) return;
      epoch += 1;
      var myEpoch = epoch;
      await teardownClient();
      rawToNumUid.clear();
      numToRawUid.clear();
      currentAppId = appId;
      videoMode = false;
      micEnabled = true;
      cameraEnabled = true;
      facingMode = 'user';
      client = AgoraRTC.createClient({ mode: 'rtc', codec: 'vp8' });
      attachClientListeners(client, myEpoch);
    },

    configureVideo: async function (args) {
      if (!client) throw new Error('engine');
      var enable = !!args.video;
      videoMode = enable;
      cameraEnabled = enable;
      if (enable) {
        try {
          var vTrack = await ensureVideoTrack();
          vTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' });
          applyLayout();
          sendEvent({ type: 'localVideoState', state: 1, reason: 0 });
        } catch (_) {
          // Devices without a camera (simulators) still join, as the native startPreview did.
          sendEvent({ type: 'localVideoState', state: 3, reason: 4 });
        }
      } else {
        if (localVideoTrack) {
          if (joined && videoPublished && client) {
            try { await client.unpublish([localVideoTrack]); } catch (_) {}
            videoPublished = false;
          }
          try { localVideoTrack.stop(); } catch (_) {}
          try { localVideoTrack.close(); } catch (_) {}
          localVideoTrack = null;
        }
        applyLayout();
      }
    },

    join: async function (args) {
      if (!client || !currentAppId) throw new Error('engine');
      var myEpoch = epoch;
      var channel = String(args.channel || '');
      if (!channel) throw new Error('channel');
      var token = args.token ? String(args.token) : null;
      var joinUid = (typeof args.account === 'string' && args.account.length > 0)
        ? args.account
        : (typeof args.uid === 'number' ? (args.uid >>> 0) : null);

      if (!localAudioTrack) {
        localAudioTrack = await AgoraRTC.createMicrophoneAudioTrack();
      }
      if (videoMode && cameraEnabled && !localVideoTrack) {
        try { await ensureVideoTrack(); } catch (_) {}
      }
      if (disposing || myEpoch !== epoch) throw new Error('cancelled');

      var assignedUid = await client.join(currentAppId, channel, token, joinUid);
      if (disposing || myEpoch !== epoch) throw new Error('cancelled');
      joined = true;
      var numericSelfUid = registerUid(assignedUid);

      var toPublish = [];
      if (localAudioTrack) {
        await localAudioTrack.setMuted(!micEnabled);
        toPublish.push(localAudioTrack);
        audioPublished = true;
      }
      if (videoMode && cameraEnabled && localVideoTrack) {
        await localVideoTrack.setMuted(false);
        localVideoTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' });
        toPublish.push(localVideoTrack);
        videoPublished = true;
      }
      if (toPublish.length > 0) {
        await client.publish(toPublish);
      }
      applyLayout();
      sendEvent({ type: 'joinSuccess', channel: channel, uid: numericSelfUid });
    },

    enableMicrophone: async function (args) {
      if (!client) throw new Error('engine');
      micEnabled = !!args.enabled;
      if (localAudioTrack) {
        await localAudioTrack.setMuted(!micEnabled);
      }
    },

    enableCamera: async function (args) {
      if (!client) throw new Error('engine');
      var enable = !!args.enabled;
      cameraEnabled = enable;
      if (!videoMode) return;
      if (enable) {
        var vTrack = await ensureVideoTrack();
        if (joined && !videoPublished) {
          await vTrack.setMuted(false);
          await client.publish([vTrack]);
          videoPublished = true;
        } else {
          await vTrack.setMuted(false);
        }
        vTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' });
        applyLayout();
        sendEvent({ type: 'localVideoState', state: 2, reason: 0 });
      } else {
        if (localVideoTrack) {
          await localVideoTrack.setMuted(true);
        }
        applyLayout();
        sendEvent({ type: 'localVideoState', state: 0, reason: 3 });
      }
    },

    switchCamera: async function () {
      if (!client) throw new Error('engine');
      facingMode = facingMode === 'user' ? 'environment' : 'user';
      if (!localVideoTrack) return;
      var switched = false;
      try {
        var cameras = await AgoraRTC.getCameras(true);
        if (cameras && cameras.length >= 2) {
          var idx = -1;
          for (var i = 0; i < cameras.length; i++) {
            if (cameras[i].deviceId === currentCameraDeviceId) { idx = i; break; }
          }
          var nextCam = cameras[(idx + 1) % cameras.length];
          if (nextCam && nextCam.deviceId) {
            await localVideoTrack.setDevice(nextCam.deviceId);
            currentCameraDeviceId = nextCam.deviceId;
            switched = true;
          }
        }
      } catch (_) {}
      if (!switched) {
        try {
          await localVideoTrack.setDevice({ facingMode: facingMode });
        } catch (_) {}
      }
      try {
        localVideoTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' });
      } catch (_) {}
      applyLayout();
    },

    renewToken: async function (args) {
      if (!client) throw new Error('engine');
      await client.renewToken(String(args.token || ''));
    }
  };

  window.__hostRtc = {
    invoke: function (reqId, method, args) {
      var fn = handlers[method];
      if (typeof fn !== 'function') {
        sendResult(reqId, false, -2, 'unknown_method');
        return true;
      }
      enqueue(reqId, function () { return fn(args || {}); });
      return true;
    },
    syncLayout: function (next) {
      if (!next || typeof next !== 'object') return;
      layoutState = {
        mode: String(next.mode || 'parked'),
        remoteUid: Number(next.remoteUid || 0) >>> 0,
        leftPct: Number(next.leftPct || 0),
        topPct: Number(next.topPct || 0),
        widthPct: Number(next.widthPct || 100),
        heightPct: Number(next.heightPct || 100)
      };
      applyLayout();
    },
    dispose: function () {
      disposing = true;
      epoch += 1;
      teardownClient();
    }
  };

  try { bridge && bridge.onPageReady(); } catch (_) {}
})();
</script>
</body>
</html>
"""#
}
