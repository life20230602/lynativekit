// Sparkling method pickAlbum (default `host.pickAlbum`): system PHPicker multi-select with preprocessing.
// 1. PHPickerViewController, up to `count` images / videos, no full photo-library permission needed;
// 2. images are decoded with ImageIO downsampling (avoids OOM with several 48MP originals) and compressed (long edge
//    up to `PickAlbumMethod.imageMaxLongEdge`, long screenshots kept readable, never larger than the source); the
//    original (up to `PickAlbumMethod.maxFileBytes`) is kept at originTempFilePath, plus a small coverBase64;
// 3. videos get an orientation-corrected first-frame coverBase64, exact seconds, and an AVAssetExportSession
//    H.264 MP4 (network optimized).
// Limits and quality settings are the static properties of `PickAlbumMethod`; set them before the first call.

import AVFoundation
import Foundation
import LynativeKitCore
import ImageIO
import PhotosUI
import SparklingMethod
import UIKit
import UniformTypeIdentifiers

@objc(LNKPickAlbumMethodParamModel)
public class PickAlbumMethodParamModel: SPKMethodModel {
    /// Most items the picker allows.
    @objc public var maxCount: Int = 1
    /// 1 images, 2 videos (same values as the stock mediaTypes). Default: images only.
    @objc public var mediaTypes: [Int]?
    /// JPEG quality of re-encoded images, 0 to 1.
    @objc public var compressionQuality: CGFloat = 0.8
    /// When greater than 0, return only a JPEG within this long edge (for example an avatar), without the original.
    @objc public var thumbnailMaxPixelSize: Int = 0
    @objc public var needBase64Data: Bool = false
    @objc public var asFiles: Bool = false
    @objc public var deferVideoExport: Bool = false
    @objc public var prepareVideo: String?

    @objc public override class func requiredKeyPaths() -> Set<String>? {
        return nil
    }

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] {
        return [
            "maxCount": "maxCount",
            "mediaTypes": "mediaTypes",
            "compressionQuality": "compressionQuality",
            "thumbnailMaxPixelSize": "thumbnailMaxPixelSize",
            "needBase64Data": "needBase64Data",
            "asFiles": "asFiles",
            "deferVideoExport": "deferVideoExport",
            "prepareVideo": "prepareVideo",
        ]
    }
}

@objc(LNKPickAlbumMethodResultModel)
public class PickAlbumMethodResultModel: SPKMethodModel {
    @objc public var tempFiles: [[String: Any]]?

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] {
        return ["tempFiles": "tempFiles"]
    }

    /// Nested models do not cross the Lynx bridge, so the result is a plain dictionary.
    public override func toDict() throws -> [String: Any]? {
        return ["tempFiles": tempFiles ?? []]
    }
}

@objc(LNKPickAlbumMethod)
public class PickAlbumMethod: PipeMethod {
    private static var activePicker: PickAlbumPicker?

    /// Largest file returned, in bytes. Larger results are reported with `overLimit: "unread"`.
    @objc public static var maxFileBytes = 20 * 1024 * 1024
    /// Picked files of this size or larger are rejected before copying with `overLimit: "limit"`.
    @objc public static var maxSourceBytes = 500 * 1024 * 1024
    /// Processed images are scaled down to this long edge (pixels).
    @objc public static var imageMaxLongEdge = 1920
    /// Long images (long edge more than 2.6 times the short edge) fit this short edge by `longImageMaxLongEdge`.
    @objc public static var longImageMaxShortEdge = 1280
    @objc public static var longImageMaxLongEdge = 4096
    /// JPEG and PNG images up to this size that need no rotation or scaling are returned unchanged.
    @objc public static var imagePassthroughBytes = 260 * 1024
    /// MP4 videos up to this size are returned without exporting.
    @objc public static var videoPassthroughBytes = 3 * 1024 * 1024
    /// AVAssetExportSession preset for videos. nil picks by duration: 1280x720 up to 45 s, 960x540 up to 110 s,
    /// medium quality beyond; an export over `maxFileBytes` is retried with medium quality.
    @objc public static var videoExportPreset: String?

    public override var methodName: String { Self.methodName() }
    public override class func methodName() -> String { HostPlugins.names.method("pickAlbum") }

    @objc public override var paramsModelClass: AnyClass { PickAlbumMethodParamModel.self }
    @objc public override var resultModelClass: AnyClass { PickAlbumMethodResultModel.self }

    @objc public override func call(withParamModel paramModel: Any, completionHandler: CompletionHandlerProtocol) {
        guard let params = paramModel as? PickAlbumMethodParamModel else {
            completionHandler.handleCompletion(status: .invalidParameter(message: "Invalid parameter model type"), result: nil)
            return
        }
        if let selection = params.prepareVideo {
            PickAlbumPicker.prepareSelectedVideo(selection) { entry in
                DispatchQueue.main.async {
                    guard let entry = entry else {
                        completionHandler.handleCompletion(status: .invalidResult(message: "Selected video is unavailable"), result: nil)
                        return
                    }
                    let result = PickAlbumMethodResultModel()
                    result.tempFiles = [entry]
                    completionHandler.handleCompletion(status: .succeeded(), result: result)
                }
            }
            return
        }
        DispatchQueue.main.async {
            guard let presenter = HostPlugins.topViewController() else {
                completionHandler.handleCompletion(status: .failed(message: "No view controller available to present picker"), result: nil)
                return
            }
            let picker = PickAlbumPicker(params: params) { status, result in
                PickAlbumMethod.activePicker = nil
                completionHandler.handleCompletion(status: status, result: result)
            }
            PickAlbumMethod.activePicker = picker
            presenter.present(picker.makeController(), animated: true, completion: nil)
        }
    }

}

private final class PickAlbumPicker: NSObject, PHPickerViewControllerDelegate {
    private static var maxSendBytes: Int { PickAlbumMethod.maxFileBytes }
    private static var maxFileLimitBytes: Int { PickAlbumMethod.maxSourceBytes }
    private static var videoPassthroughBytes: Int { PickAlbumMethod.videoPassthroughBytes }
    private static var smallImagePassthroughBytes: Int { PickAlbumMethod.imagePassthroughBytes }
    private static let tempPrefix = "lnk_pick_"
    private static let workerQueue = DispatchQueue(label: "io.lynativekit.media.album", qos: .userInitiated, attributes: .concurrent)

    private let params: PickAlbumMethodParamModel
    private let finish: (MethodStatus, SPKMethodModel?) -> Void

    init(params: PickAlbumMethodParamModel, finish: @escaping (MethodStatus, SPKMethodModel?) -> Void) {
        self.params = params
        self.finish = finish
    }

    func makeController() -> PHPickerViewController {
        var configuration = PHPickerConfiguration()
        configuration.selectionLimit = max(1, params.maxCount)
        configuration.selection = .ordered
        configuration.preferredAssetRepresentationMode = .current
        let types = params.mediaTypes ?? [1]
        var filters: [PHPickerFilter] = []
        if types.contains(1) { filters.append(.images) }
        if types.contains(2) { filters.append(.videos) }
        configuration.filter = .any(of: filters.isEmpty ? [.images] : filters)
        let controller = PHPickerViewController(configuration: configuration)
        controller.delegate = self
        return controller
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true, completion: nil)
        if results.isEmpty {
            finish(.operationCancelled(message: "The user has cancelled the operation."), nil)
            return
        }
        Self.cleanupStaleTempFiles()
        let providers = results.map { $0.itemProvider }
        let finishCallback = self.finish
        Self.workerQueue.async {
            var files = [[String: Any]?](repeating: nil, count: providers.count)
            let group = DispatchGroup()
            let lock = NSLock()
            // At most two decodes or exports at a time, so many large photos or videos do not exhaust memory.
            let semaphore = DispatchSemaphore(value: 2)

            for (index, provider) in providers.enumerated() {
                group.enter()
                Self.workerQueue.async {
                    semaphore.wait()
                    self.load(provider) { file in
                        semaphore.signal()
                        lock.lock()
                        files[index] = file
                        lock.unlock()
                        group.leave()
                    }
                }
            }

            group.wait()
            let ready = files.compactMap { $0 }
            DispatchQueue.main.async {
                if ready.isEmpty {
                    finishCallback(.invalidResult(message: "Failed to read the selected media."), nil)
                    return
                }
                let model = PickAlbumMethodResultModel()
                model.tempFiles = ready
                finishCallback(.succeeded(), model)
            }
        }
    }

    // FileManager preserves an asset's modification date when copying. Start the
    // temporary-file lifetime at selection, including for an old photo or video.
    private static func copySelection(at url: URL, to target: URL) throws {
        let files = FileManager.default
        try files.copyItem(at: url, to: target)
        do {
            try files.setAttributes([.modificationDate: Date()], ofItemAtPath: target.path)
        } catch {
            try? files.removeItem(at: target)
            throw error
        }
    }

    private static func cleanupStaleTempFiles() {
        let tmpDir = URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
        let cutoff = Date().addingTimeInterval(-30 * 60)
        guard let items = try? FileManager.default.contentsOfDirectory(
            at: tmpDir,
            includingPropertiesForKeys: [.contentModificationDateKey],
            options: [.skipsHiddenFiles]
        ) else { return }
        for item in items where item.lastPathComponent.hasPrefix(tempPrefix) {
            if let modified = (try? item.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate,
               modified < cutoff {
                try? FileManager.default.removeItem(at: item)
            }
        }
    }

    private func load(_ provider: NSItemProvider, done: @escaping ([String: Any]?) -> Void) {
        if params.asFiles {
            loadOriginalFile(provider, done: done)
            return
        }
        if params.thumbnailMaxPixelSize > 0 {
            loadImage(provider, done: done)
        } else if provider.hasItemConformingToTypeIdentifier(UTType.movie.identifier) {
            loadVideo(provider, done: done)
        } else if provider.hasItemConformingToTypeIdentifier(UTType.image.identifier) || provider.canLoadObject(ofClass: UIImage.self) {
            loadImage(provider, done: done)
        } else {
            done(nil)
        }
    }

    // asFiles: the selected representation as it is, with its original container and metadata.
    private func loadOriginalFile(_ provider: NSItemProvider, done: @escaping ([String: Any]?) -> Void) {
        let isVideo = provider.hasItemConformingToTypeIdentifier(UTType.movie.identifier)
        let type = isVideo ? UTType.movie : .image
        provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { url, _ in
            guard let url = url, let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize else {
                done(nil)
                return
            }
            let ext = url.pathExtension
            let suggested = provider.suggestedName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let name = suggested.isEmpty ? url.lastPathComponent
                : (suggested as NSString).pathExtension.isEmpty && !ext.isEmpty ? "\(suggested).\(ext)" : suggested
            let mime = UTType(filenameExtension: ext)?.preferredMIMEType ?? "application/octet-stream"
            let kind = isVideo ? 2 : 1
            if size <= 0 || size > Self.maxSendBytes {
                let reason = size <= 0 ? "empty" : size >= Self.maxFileLimitBytes ? "limit" : "unread"
                done(Self.overLimitEntry(mediaType: kind, name: name, mimeType: mime, size: size, reason: reason))
                return
            }
            let target = URL(fileURLWithPath: NSTemporaryDirectory())
                .appendingPathComponent("\(Self.tempPrefix)file_\(UUID().uuidString)").appendingPathExtension(ext)
            do {
                try Self.copySelection(at: url, to: target)
                done(["mediaType": kind, "tempFileAbsolutePath": target.path, "name": name, "mimeType": mime, "size": size])
            } catch {
                done(nil)
            }
        }
    }

    private static func overLimitEntry(mediaType: Int, name: String, mimeType: String, size: Int, reason: String) -> [String: Any] {
        return [
            "mediaType": mediaType,
            "name": name,
            "fileName": name,
            "mimeType": mimeType,
            "size": max(0, size),
            "overLimit": reason,
        ]
    }

    private func loadVideo(_ provider: NSItemProvider, done: @escaping ([String: Any]?) -> Void) {
        let suggested = provider.suggestedName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        provider.loadFileRepresentation(forTypeIdentifier: UTType.movie.identifier) { [weak self] url, _ in
            guard let self = self, let url = url else { done(nil); return }
            let suffix = url.pathExtension.isEmpty ? "mov" : url.pathExtension
            let baseName = suggested.isEmpty ? url.lastPathComponent : (suggested.contains(".") ? suggested : "\(suggested).\(suffix)")
            let rawSize = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0

            if rawSize >= Self.maxFileLimitBytes {
                done(Self.overLimitEntry(mediaType: 2, name: baseName, mimeType: "video/mp4", size: rawSize, reason: "limit"))
                return
            }
            if rawSize <= 0 {
                done(Self.overLimitEntry(mediaType: 2, name: baseName, mimeType: "video/mp4", size: 0, reason: "empty"))
                return
            }

            let rawTarget = URL(fileURLWithPath: NSTemporaryDirectory())
                .appendingPathComponent("\(Self.tempPrefix)raw_\(UUID().uuidString).\(suffix)")
            do {
                try Self.copySelection(at: url, to: rawTarget)
            } catch {
                done(nil)
                return
            }

            let asset = AVURLAsset(url: rawTarget)
            let rawDuration = CMTimeGetSeconds(asset.duration)
            let seconds = (rawDuration.isFinite && rawDuration > 0) ? max(1, Int(round(rawDuration))) : 0
            let coverBase64 = Self.extractVideoCoverBase64(asset: asset)

            if self.params.deferVideoExport {
                var entry: [String: Any] = [
                    "mediaType": 2, "tempFileAbsolutePath": rawTarget.path,
                    "name": baseName, "mimeType": UTType(filenameExtension: suffix)?.preferredMIMEType ?? "video/quicktime",
                    "size": rawSize, "videoSelection": rawTarget.lastPathComponent,
                ]
                if seconds > 0 { entry["seconds"] = seconds }
                if let coverBase64 = coverBase64 { entry["coverBase64"] = coverBase64 }
                done(entry)
                return
            }
            Self.prepareVideoFile(rawTarget, asset: asset, rawSize: rawSize, baseName: baseName, seconds: seconds,
                                  coverBase64: coverBase64, keepRaw: false, done: done)
        }
    }

    // Only a temporary video created by this picker can be prepared. The selection is kept, so it stays playable and
    // can be prepared again.
    static func prepareSelectedVideo(_ selection: String, done: @escaping ([String: Any]?) -> Void) {
        let parts = selection.split(separator: ".", omittingEmptySubsequences: false)
        let prefix = "\(tempPrefix)raw_"
        guard parts.count == 2, parts[0].hasPrefix(prefix),
              UUID(uuidString: String(parts[0].dropFirst(prefix.count))) != nil,
              (1...10).contains(parts[1].count), parts[1].allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber) }) else {
            done(nil)
            return
        }
        workerQueue.async {
            let url = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent(selection)
            guard let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                  size > 0, size < Self.maxFileLimitBytes else { done(nil); return }
            let asset = AVURLAsset(url: url)
            let duration = CMTimeGetSeconds(asset.duration)
            let seconds = duration.isFinite && duration > 0 ? max(1, Int(round(duration))) : 0
            Self.prepareVideoFile(url, asset: asset, rawSize: size, baseName: selection, seconds: seconds,
                                  coverBase64: nil, keepRaw: true, done: done)
        }
    }

    private static func prepareVideoFile(_ rawTarget: URL, asset: AVURLAsset, rawSize: Int, baseName: String,
                                         seconds: Int, coverBase64: String?, keepRaw: Bool,
                                         done: @escaping ([String: Any]?) -> Void) {
        let suffix = rawTarget.pathExtension
        let finishWithVideoFile: (URL, String) -> Void = { finalURL, mime in
            let finalSize = (try? finalURL.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            if finalSize > Self.maxSendBytes {
                if finalURL != rawTarget || !keepRaw { try? FileManager.default.removeItem(at: finalURL) }
                done(Self.overLimitEntry(mediaType: 2, name: baseName, mimeType: mime, size: finalSize, reason: "unread"))
                return
            }
            let outName: String
            if mime == "video/mp4" && !baseName.lowercased().hasSuffix(".mp4") {
                let stem = (baseName as NSString).deletingPathExtension
                outName = stem.isEmpty ? "video.mp4" : "\(stem).mp4"
            } else {
                outName = baseName
            }
            var entry: [String: Any] = [
                "mediaType": 2,
                "tempFilePath": finalURL.path,
                "tempFileAbsolutePath": finalURL.path,
                "name": outName,
                "fileName": outName,
                "mimeType": mime,
                "size": finalSize,
            ]
            if seconds > 0 { entry["seconds"] = seconds }
            if let coverBase64 = coverBase64 { entry["coverBase64"] = coverBase64 }
            done(entry)
        }

        if rawSize <= Self.videoPassthroughBytes && suffix.lowercased() == "mp4" {
            finishWithVideoFile(rawTarget, "video/mp4")
            return
        }

        let primaryPreset: String
        if let preset = PickAlbumMethod.videoExportPreset, !preset.isEmpty {
            primaryPreset = preset
        } else if seconds > 110 {
            primaryPreset = AVAssetExportPresetMediumQuality
        } else if seconds > 45 {
            primaryPreset = AVAssetExportPreset960x540
        } else {
            primaryPreset = AVAssetExportPreset1280x720
        }

        Self.exportVideoMp4(asset: asset, preset: primaryPreset) { exportedURL in
            if let exportedURL = exportedURL,
               let exportedSize = (try? exportedURL.resourceValues(forKeys: [.fileSizeKey]).fileSize),
               exportedSize > 0 {
                if exportedSize <= Self.maxSendBytes {
                    if exportedSize < rawSize || rawSize > Self.maxSendBytes || suffix.lowercased() != "mp4" {
                        if !keepRaw { try? FileManager.default.removeItem(at: rawTarget) }
                        finishWithVideoFile(exportedURL, "video/mp4")
                    } else {
                        try? FileManager.default.removeItem(at: exportedURL)
                        let rawMime = UTType(filenameExtension: suffix)?.preferredMIMEType ?? "video/mp4"
                        finishWithVideoFile(rawTarget, rawMime)
                    }
                    return
                }
                try? FileManager.default.removeItem(at: exportedURL)
                if primaryPreset != AVAssetExportPresetMediumQuality {
                    Self.exportVideoMp4(asset: asset, preset: AVAssetExportPresetMediumQuality) { fallbackURL in
                        if !keepRaw { try? FileManager.default.removeItem(at: rawTarget) }
                        if let fallbackURL = fallbackURL {
                            finishWithVideoFile(fallbackURL, "video/mp4")
                        } else {
                            done(Self.overLimitEntry(mediaType: 2, name: baseName, mimeType: "video/mp4", size: rawSize, reason: "unread"))
                        }
                    }
                    return
                }
            }
            let rawMime = UTType(filenameExtension: suffix)?.preferredMIMEType ?? "video/quicktime"
            finishWithVideoFile(rawTarget, rawMime)
        }
    }

    private static func exportVideoMp4(asset: AVURLAsset, preset: String, completion: @escaping (URL?) -> Void) {
        let chosenPreset = AVAssetExportSession.exportPresets(compatibleWith: asset).contains(preset)
            ? preset : AVAssetExportPresetMediumQuality
        guard let session = AVAssetExportSession(asset: asset, presetName: chosenPreset) else {
            completion(nil)
            return
        }
        let target = URL(fileURLWithPath: NSTemporaryDirectory())
            .appendingPathComponent("\(Self.tempPrefix)vid_\(UUID().uuidString).mp4")
        try? FileManager.default.removeItem(at: target)
        session.outputURL = target
        session.outputFileType = .mp4
        session.shouldOptimizeForNetworkUse = true
        session.exportAsynchronously {
            if session.status == .completed {
                completion(target)
            } else {
                try? FileManager.default.removeItem(at: target)
                completion(nil)
            }
        }
    }

    private static func extractVideoCoverBase64(asset: AVURLAsset) -> String? {
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 720, height: 720)
        let time = CMTime(seconds: 0.0, preferredTimescale: 600)
        guard let cgImage = try? generator.copyCGImage(at: time, actualTime: nil) else { return nil }
        let uiImage = UIImage(cgImage: cgImage)
        return smallCoverBase64(from: uiImage, shortTarget: 480, quality: 0.78)
    }

    private func loadImage(_ provider: NSItemProvider, done: @escaping ([String: Any]?) -> Void) {
        let quality = params.compressionQuality > 0 ? min(1, params.compressionQuality) : 0.78
        if params.thumbnailMaxPixelSize > 0 {
            let pixels = min(PickAlbumMethod.imageMaxLongEdge, params.thumbnailMaxPixelSize)
            func finish(_ image: UIImage?) {
                guard let data = image?.jpegData(compressionQuality: quality), !data.isEmpty else { done(nil); return }
                done(["mediaType": 1, "mimeType": "image/jpeg", "base64Data": data.base64EncodedString()])
            }
            provider.loadFileRepresentation(forTypeIdentifier: UTType.image.identifier) { url, _ in
                if let url, let image = Self.thumbnail(from: url, maxPixels: pixels) {
                    finish(image)
                } else {
                    provider.loadObject(ofClass: UIImage.self) { object, _ in
                        finish((object as? UIImage).map { Self.scaleDownUIImage($0, maxLongSide: CGFloat(pixels)) })
                    }
                }
            }
            return
        }
        let needBase64 = params.needBase64Data
        let suggested = provider.suggestedName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""

        if provider.hasItemConformingToTypeIdentifier(UTType.image.identifier) {
            provider.loadFileRepresentation(forTypeIdentifier: UTType.image.identifier) { [weak self] url, _ in
                guard let self = self else { done(nil); return }
                guard let url = url else {
                    self.loadImageFallbackObject(provider, quality: quality, needBase64: needBase64, suggestedName: suggested, done: done)
                    return
                }
                let ext = url.pathExtension.lowercased()
                let baseName = suggested.isEmpty ? url.lastPathComponent : (suggested.contains(".") ? suggested : "\(suggested).\(ext.isEmpty ? "jpg" : ext)")
                let rawSize = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0

                if rawSize >= Self.maxFileLimitBytes {
                    done(Self.overLimitEntry(mediaType: 1, name: baseName, mimeType: "image/jpeg", size: rawSize, reason: "limit"))
                    return
                }
                if rawSize <= 0 {
                    done(Self.overLimitEntry(mediaType: 1, name: baseName, mimeType: "image/jpeg", size: 0, reason: "empty"))
                    return
                }

                // GIFs keep the original multi-frame file instead of becoming a still JPEG.
                if ext == "gif" || provider.hasItemConformingToTypeIdentifier(UTType.gif.identifier) {
                    if rawSize > Self.maxSendBytes {
                        done(Self.overLimitEntry(mediaType: 1, name: baseName, mimeType: "image/gif", size: rawSize, reason: "unread"))
                        return
                    }
                    let gifTarget = URL(fileURLWithPath: NSTemporaryDirectory())
                        .appendingPathComponent("\(Self.tempPrefix)gif_\(UUID().uuidString).gif")
                    do {
                        try Self.copySelection(at: url, to: gifTarget)
                    } catch {
                        done(nil)
                        return
                    }
                    let coverB64 = Self.coverBase64FromImageSource(url: gifTarget)
                    var entry: [String: Any] = [
                        "mediaType": 1,
                        "tempFilePath": gifTarget.path,
                        "tempFileAbsolutePath": gifTarget.path,
                        "originTempFilePath": gifTarget.path,
                        "originSize": rawSize,
                        "name": baseName,
                        "fileName": baseName,
                        "mimeType": "image/gif",
                        "size": rawSize,
                    ]
                    if let coverB64 = coverB64 { entry["coverBase64"] = coverB64 }
                    if needBase64, let rawData = try? Data(contentsOf: gifTarget) {
                        entry["base64Data"] = rawData.base64EncodedString()
                    }
                    done(entry)
                    return
                }

                var originTarget: URL?
                if rawSize <= Self.maxSendBytes {
                    let orig = URL(fileURLWithPath: NSTemporaryDirectory())
                        .appendingPathComponent("\(Self.tempPrefix)orig_\(UUID().uuidString).\(ext.isEmpty ? "jpg" : ext)")
                    if (try? Self.copySelection(at: url, to: orig)) != nil {
                        originTarget = orig
                    }
                }

                let sourceURL = originTarget ?? url
                guard let imageSource = CGImageSourceCreateWithURL(sourceURL as CFURL, [kCGImageSourceShouldCache: false] as CFDictionary) else {
                    self.loadImageFallbackObject(provider, quality: quality, needBase64: needBase64, suggestedName: baseName, done: done)
                    return
                }

                let props = (CGImageSourceCopyPropertiesAtIndex(imageSource, 0, nil) as? [CFString: Any]) ?? [:]
                let rawW = (props[kCGImagePropertyPixelWidth] as? CGFloat) ?? 0
                let rawH = (props[kCGImagePropertyPixelHeight] as? CGFloat) ?? 0
                let orientation = (props[kCGImagePropertyOrientation] as? Int) ?? 1
                let hasAlpha = (props[kCGImagePropertyHasAlpha] as? Bool) ?? false
                let swapped = orientation >= 5 && orientation <= 8
                let dispW = swapped ? rawH : rawW
                let dispH = swapped ? rawW : rawH
                let longSide = max(dispW, dispH)
                let shortSide = max(1, min(dispW, dispH))
                let isLongStrip = longSide > shortSide * 2.6
                let maxLongEdge = CGFloat(max(1, PickAlbumMethod.imageMaxLongEdge))
                let maxPixel: Int
                if longSide <= 0 {
                    maxPixel = Int(maxLongEdge)
                } else if isLongStrip {
                    let scale = min(1.0, min(CGFloat(PickAlbumMethod.longImageMaxShortEdge) / shortSide,
                                             CGFloat(PickAlbumMethod.longImageMaxLongEdge) / longSide))
                    maxPixel = max(1, Int(round(longSide * scale)))
                } else {
                    maxPixel = max(1, Int(min(maxLongEdge, longSide)))
                }

                let thumbOpts: [CFString: Any] = [
                    kCGImageSourceCreateThumbnailFromImageAlways: true,
                    kCGImageSourceCreateThumbnailWithTransform: true,
                    kCGImageSourceShouldCacheImmediately: true,
                    kCGImageSourceThumbnailMaxPixelSize: maxPixel,
                ]
                guard let cgThumb = CGImageSourceCreateThumbnailAtIndex(imageSource, 0, thumbOpts as CFDictionary) else {
                    self.loadImageFallbackObject(provider, quality: quality, needBase64: needBase64, suggestedName: baseName, done: done)
                    return
                }

                let uiImage = UIImage(cgImage: cgThumb)
                let coverB64 = Self.smallCoverBase64(from: uiImage, shortTarget: 480, quality: 0.78)
                let standardMime = ext == "jpg" || ext == "jpeg" ? "image/jpeg" : (ext == "png" ? "image/png" : nil)
                let canPassthroughSmall = orientation == 1 && standardMime != nil && Int(longSide) <= maxPixel && rawSize <= Self.smallImagePassthroughBytes && originTarget != nil

                var finalURL: URL?
                var finalMime = "image/jpeg"
                var finalData: Data?

                if canPassthroughSmall, let orig = originTarget {
                    finalURL = orig
                    finalMime = standardMime!
                } else {
                    let keepPng = ext == "png" && hasAlpha
                    let encoded = keepPng ? uiImage.pngData() : uiImage.jpegData(compressionQuality: quality)
                    if let data = encoded, data.count > 0, data.count <= Self.maxSendBytes {
                        if orientation == 1, let sMime = standardMime, let orig = originTarget, rawSize <= data.count {
                            finalURL = orig
                            finalMime = sMime
                        } else {
                            let outExt = keepPng ? "png" : "jpg"
                            let cmpTarget = URL(fileURLWithPath: NSTemporaryDirectory())
                                .appendingPathComponent("\(Self.tempPrefix)cmp_\(UUID().uuidString).\(outExt)")
                            if (try? data.write(to: cmpTarget, options: .atomic)) != nil {
                                finalURL = cmpTarget
                                finalMime = keepPng ? "image/png" : "image/jpeg"
                                if needBase64 { finalData = data }
                            }
                        }
                    }
                }

                if finalURL == nil {
                    if let orig = originTarget, let sMime = standardMime {
                        finalURL = orig
                        finalMime = sMime
                    } else {
                        done(Self.overLimitEntry(mediaType: 1, name: baseName, mimeType: "image/jpeg", size: rawSize, reason: "unread"))
                        return
                    }
                }

                guard let chosenURL = finalURL else { done(nil); return }
                let chosenSize = (try? chosenURL.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? finalData?.count ?? 0
                var entry: [String: Any] = [
                    "mediaType": 1,
                    "tempFilePath": chosenURL.path,
                    "tempFileAbsolutePath": chosenURL.path,
                    "originSize": rawSize,
                    "originWidth": Int(dispW),
                    "originHeight": Int(dispH),
                    "name": baseName,
                    "fileName": baseName,
                    "mimeType": finalMime,
                    "size": chosenSize,
                ]
                if let orig = originTarget {
                    entry["originTempFilePath"] = orig.path
                }
                if let coverB64 = coverB64 {
                    entry["coverBase64"] = coverB64
                }
                if needBase64 {
                    if let data = finalData ?? (try? Data(contentsOf: chosenURL)) {
                        entry["base64Data"] = data.base64EncodedString()
                    }
                }
                done(entry)
            }
            return
        }

        loadImageFallbackObject(provider, quality: quality, needBase64: needBase64, suggestedName: suggested, done: done)
    }

    private func loadImageFallbackObject(
        _ provider: NSItemProvider,
        quality: CGFloat,
        needBase64: Bool,
        suggestedName: String,
        done: @escaping ([String: Any]?) -> Void
    ) {
        provider.loadObject(ofClass: UIImage.self) { object, _ in
            guard let image = object as? UIImage else {
                done(nil)
                return
            }
            let scaled = Self.scaleDownUIImage(image, maxLongSide: CGFloat(max(1, PickAlbumMethod.imageMaxLongEdge)))
            guard let data = scaled.jpegData(compressionQuality: quality), data.count <= Self.maxSendBytes else {
                done(nil)
                return
            }
            let target = URL(fileURLWithPath: NSTemporaryDirectory())
                .appendingPathComponent("\(Self.tempPrefix)cmp_\(UUID().uuidString).jpg")
            do {
                try data.write(to: target, options: .atomic)
            } catch {
                done(nil)
                return
            }
            let outName = suggestedName.isEmpty ? target.lastPathComponent : suggestedName
            var file: [String: Any] = [
                "mediaType": 1,
                "tempFilePath": target.path,
                "tempFileAbsolutePath": target.path,
                "name": outName,
                "fileName": outName,
                "mimeType": "image/jpeg",
                "size": data.count,
            ]
            if let coverB64 = Self.smallCoverBase64(from: scaled, shortTarget: 480, quality: 0.78) {
                file["coverBase64"] = coverB64
            }
            if needBase64 {
                file["base64Data"] = data.base64EncodedString()
            }
            done(file)
        }
    }

    private static func coverBase64FromImageSource(url: URL) -> String? {
        guard let image = thumbnail(from: url, maxPixels: 720) else { return nil }
        return smallCoverBase64(from: image, shortTarget: 480, quality: 0.78)
    }

    private static func thumbnail(from url: URL, maxPixels: Int) -> UIImage? {
        guard let src = CGImageSourceCreateWithURL(url as CFURL, [kCGImageSourceShouldCache: false] as CFDictionary) else { return nil }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixels,
        ]
        guard let cg = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else { return nil }
        return UIImage(cgImage: cg)
    }

    private static func scaleDownUIImage(_ image: UIImage, maxLongSide: CGFloat) -> UIImage {
        let w = image.size.width * image.scale
        let h = image.size.height * image.scale
        let longSide = max(w, h)
        if longSide <= maxLongSide || w <= 0 || h <= 0 { return image }
        let ratio = maxLongSide / longSide
        let newSize = CGSize(width: max(1, round(w * ratio)), height: max(1, round(h * ratio)))
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1.0
        return UIGraphicsImageRenderer(size: newSize, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: newSize))
        }
    }

    private static func smallCoverBase64(from image: UIImage, shortTarget: CGFloat, quality: CGFloat) -> String? {
        let w = image.size.width * image.scale
        let h = image.size.height * image.scale
        guard w > 0, h > 0 else { return nil }
        let shortSide = min(w, h)
        let longSide = max(w, h)
        let ratio = min(1.0, min(shortTarget / shortSide, 1080.0 / longSide))
        let targetSize = CGSize(width: max(1, round(w * ratio)), height: max(1, round(h * ratio)))
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1.0
        format.opaque = true
        let rendered = UIGraphicsImageRenderer(size: targetSize, format: format).image { ctx in
            UIColor.white.setFill()
            ctx.fill(CGRect(origin: .zero, size: targetSize))
            image.draw(in: CGRect(origin: .zero, size: targetSize))
        }
        guard let data = rendered.jpegData(compressionQuality: quality), !data.isEmpty else { return nil }
        return data.base64EncodedString()
    }
}
