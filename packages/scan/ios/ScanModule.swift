import AVFoundation
import CoreImage
import Foundation
import Lynx
import LynativeKitCore
import PhotosUI
import UIKit
import Vision

/// Scan module (default module name `HostScan`) and the `<qr-camera active torch>` viewfinder element (``LNKScanCameraUI``):
/// camera permission, torch, system settings, and QR codes in album pictures through Vision; live results reach JS as the scanCode event (default `hostScanCode`, `{text}`).
/// `cameraPermission` answers `explain` when undecided and never prompts; `requestCamera` prompts.
@objc(LNKScanModule)
public class ScanModule: NSObject, LynxModule {
  @objc public static var name: String { HostPlugins.names.module("scan") }

  /// Connects the camera element to the scanCode event. Call once when registering (``ScanModule/install()``).
  @objc public static func install() {
    LNKScanCameraUI.onCodeDetected = { text in
      HostPlugins.emit("scanCode", payload: ["text": text])
    }
  }

  @objc public static var methodLookup: [String: String] {
    [
      "cameraPermission": NSStringFromSelector(#selector(cameraPermission(_:))),
      "requestCamera": NSStringFromSelector(#selector(requestCamera(_:))),
      "canFlash": NSStringFromSelector(#selector(canFlash(_:))),
      "setFlash": NSStringFromSelector(#selector(setFlash(_:callback:))),
      "openSettings": NSStringFromSelector(#selector(openSettings(_:))),
      "pickQrFromAlbum": NSStringFromSelector(#selector(pickQrFromAlbum(_:))),
    ]
  }

  private static var activeAlbumPicker: AlbumCodePicker?

  public required override init() { super.init() }
  public required init(param: Any) { super.init() }

  @objc func cameraPermission(_ callback: LynxCallbackBlock?) {
    switch AVCaptureDevice.authorizationStatus(for: .video) {
    case .authorized:
      callback?("granted")
    case .notDetermined:
      callback?("explain")
    case .denied, .restricted:
      callback?("permanently-denied")
    @unknown default:
      callback?("denied")
    }
  }

  @objc func requestCamera(_ callback: LynxCallbackBlock?) {
    let status = AVCaptureDevice.authorizationStatus(for: .video)
    if status == .authorized {
      callback?("granted")
      return
    }
    if status == .notDetermined {
      AVCaptureDevice.requestAccess(for: .video) { granted in
        DispatchQueue.main.async {
          callback?(granted ? "granted" : "permanently-denied")
        }
      }
      return
    }
    callback?("permanently-denied")
  }

  @objc func canFlash(_ callback: LynxCallbackBlock?) {
    callback?(LNKScanCameraUI.canFlash())
  }

  @objc func setFlash(_ enabled: Bool, callback: LynxCallbackBlock?) {
    DispatchQueue.main.async {
      callback?(LNKScanCameraUI.setFlash(enabled))
    }
  }

  @objc func openSettings(_ callback: LynxCallbackBlock?) {
    DispatchQueue.main.async {
      guard let url = URL(string: UIApplication.openSettingsURLString),
            UIApplication.shared.canOpenURL(url) else {
        callback?(false)
        return
      }
      UIApplication.shared.open(url, options: [:]) { ok in
        callback?(ok)
      }
    }
  }

  @objc func pickQrFromAlbum(_ callback: LynxCallbackBlock?) {
    DispatchQueue.main.async {
      guard let presenter = HostPlugins.topViewController() else {
        callback?(["status": "error"])
        return
      }
      let helper = AlbumCodePicker { status, text in
        Self.activeAlbumPicker = nil
        var payload: [String: Any] = ["status": status]
        if let text { payload["text"] = text }
        callback?(payload)
      }
      Self.activeAlbumPicker = helper
      var config = PHPickerConfiguration()
      config.selectionLimit = 1
      config.filter = .images
      let picker = PHPickerViewController(configuration: config)
      picker.delegate = helper
      presenter.present(picker, animated: true)
    }
  }
}

private final class AlbumCodePicker: NSObject, PHPickerViewControllerDelegate {
  private let finish: (String, String?) -> Void

  init(finish: @escaping (String, String?) -> Void) {
    self.finish = finish
  }

  func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
    picker.dismiss(animated: true)
    guard let first = results.first else {
      finish("cancelled", nil)
      return
    }
    let provider = first.itemProvider
    guard provider.canLoadObject(ofClass: UIImage.self) else {
      finish("error", nil)
      return
    }
    provider.loadObject(ofClass: UIImage.self) { object, error in
      guard error == nil, let image = object as? UIImage else {
        DispatchQueue.main.async { self.finish("error", nil) }
        return
      }
      DispatchQueue.global(qos: .userInitiated).async {
        let decoded = Self.decodeQr(from: image)
        DispatchQueue.main.async {
          if let decoded, !decoded.isEmpty {
            self.finish("ok", decoded)
          } else {
            self.finish("empty", "")
          }
        }
      }
    }
  }

  private static func decodeQr(from image: UIImage) -> String? {
    let orientation = cgOrientation(from: image.imageOrientation)
    if let cgImage = image.cgImage {
      let request = VNDetectBarcodesRequest()
      request.symbologies = [.qr]
      let handler = VNImageRequestHandler(cgImage: cgImage, orientation: orientation, options: [:])
      if (try? handler.perform([request])) != nil,
         let results = request.results {
        for obs in results {
          if let payload = obs.payloadStringValue, !payload.isEmpty {
            return payload
          }
        }
      }
    }
    if let ciImage = CIImage(image: image) ?? image.cgImage.map({ CIImage(cgImage: $0) }),
       let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]) {
      for case let feature as CIQRCodeFeature in detector.features(in: ciImage) {
        if let msg = feature.messageString, !msg.isEmpty {
          return msg
        }
      }
    }
    return nil
  }

  private static func cgOrientation(from orientation: UIImage.Orientation) -> CGImagePropertyOrientation {
    switch orientation {
    case .up: return .up
    case .down: return .down
    case .left: return .left
    case .right: return .right
    case .upMirrored: return .upMirrored
    case .downMirrored: return .downMirrored
    case .leftMirrored: return .leftMirrored
    case .rightMirrored: return .rightMirrored
    @unknown default: return .up
    }
  }
}
