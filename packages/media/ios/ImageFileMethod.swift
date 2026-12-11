// Sparkling methods writeImageFile (default `host.writeImageFile`) and clearImageFiles (default `host.clearImageFiles`).
// writeImageFile writes one picture the page already holds (for example an avatar it downloaded and decoded) into
// Caches/<ImageFiles.directoryName> so <image> can show it from a file:// address: JS cannot write binary files, and a
// base64 data: address is decoded again by every <image>. Only the bytes passed in are written; nothing is downloaded
// or uploaded. name is "<key>-<version>.<jpg|jpeg|png|gif|webp>" (key and version [A-Za-z0-9_]{1,64}); writing removes
// other files of the same key. The bytes must start with that picture type's signature and be at most
// ImageFiles.maxBytes; at most ImageFiles.maxFiles files are kept (oldest removed). Success answers data.path (file://).
// clearImageFiles removes the directory (for example on logout).

import Foundation
import LynativeKitCore
import SparklingMethod

@objc(LNKImageFiles)
public class ImageFiles: NSObject {
    /** Directory under Caches that writeImageFile writes to. */
    @objc public static var directoryName = "lynativekit-images"
    /** Largest picture accepted, in bytes. */
    @objc public static var maxBytes = 2 * 1024 * 1024
    /** Most files kept; the oldest are removed beyond this. */
    @objc public static var maxFiles = 300

    static let queue = DispatchQueue(label: "io.lynativekit.media.image-files", qos: .utility)

    static var directory: URL? {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?.appendingPathComponent(directoryName, isDirectory: true)
    }

    static func signatureMatches(_ bytes: Data, _ ext: String) -> Bool {
        let b = [UInt8](bytes.prefix(12))
        func at(_ i: Int, _ v: UInt8) -> Bool { b.count > i && b[i] == v }
        switch ext {
        case "jpg", "jpeg": return at(0, 0xff) && at(1, 0xd8) && at(2, 0xff)
        case "png": return at(0, 0x89) && at(1, 0x50) && at(2, 0x4e) && at(3, 0x47)
        case "gif": return at(0, 0x47) && at(1, 0x49) && at(2, 0x46)
        case "webp": return at(0, 0x52) && at(1, 0x49) && at(2, 0x46) && at(3, 0x46) && at(8, 0x57) && at(9, 0x45) && at(10, 0x42) && at(11, 0x50)
        default: return false
        }
    }

    static func write(name: String, base64: String) -> String {
        let limit = max(1, maxBytes)
        guard let regex = try? NSRegularExpression(pattern: "^([A-Za-z0-9_]{1,64})-([A-Za-z0-9_]{1,64})\\.(jpg|jpeg|png|gif|webp)$"),
              let match = regex.firstMatch(in: name, range: NSRange(name.startIndex..., in: name)),
              let keyRange = Range(match.range(at: 1), in: name), let extRange = Range(match.range(at: 3), in: name),
              base64.count <= limit * 4 / 3 + 8,
              let bytes = Data(base64Encoded: base64, options: .ignoreUnknownCharacters),
              !bytes.isEmpty, bytes.count <= limit, signatureMatches(bytes, String(name[extRange])),
              let directory else { return "" }
        let manager = FileManager.default
        let target = directory.appendingPathComponent(name)
        do {
            try manager.createDirectory(at: directory, withIntermediateDirectories: true)
            let existing = (try? manager.attributesOfItem(atPath: target.path)[.size] as? NSNumber)?.intValue
            if existing != bytes.count { try bytes.write(to: target, options: .atomic) }
            let prefix = String(name[keyRange]) + "-"
            let files = (try? manager.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.contentModificationDateKey])) ?? []
            for file in files where file.lastPathComponent.hasPrefix(prefix) && file.lastPathComponent != name {
                try? manager.removeItem(at: file)
            }
            let kept = files.filter { manager.fileExists(atPath: $0.path) && $0.lastPathComponent != name }
            let most = max(1, maxFiles)
            if kept.count + 1 > most {
                let dated = kept.map { ($0, (try? $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast) }
                for (file, _) in dated.sorted(by: { $0.1 < $1.1 }).prefix(kept.count + 1 - most) { try? manager.removeItem(at: file) }
            }
            return target.absoluteString
        } catch { return "" }
    }
}

@objc(LNKWriteImageFileMethodParamModel)
public class WriteImageFileMethodParamModel: SPKMethodModel {
    @objc public var name: String?
    @objc public var base64: String?

    @objc public override class func requiredKeyPaths() -> Set<String>? { nil }

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { ["name": "name", "base64": "base64"] }
}

@objc(LNKWriteImageFileMethodResultModel)
public class WriteImageFileMethodResultModel: SPKMethodModel {
    @objc public var path: String?

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { ["path": "path"] }

    public override func toDict() throws -> [String: Any]? { ["path": path ?? ""] }
}

@objc(LNKWriteImageFileMethod)
public class WriteImageFileMethod: PipeMethod {
    public override var methodName: String { Self.methodName() }
    public override class func methodName() -> String { HostPlugins.names.method("writeImageFile") }

    @objc public override var paramsModelClass: AnyClass { WriteImageFileMethodParamModel.self }
    @objc public override var resultModelClass: AnyClass { WriteImageFileMethodResultModel.self }

    @objc public override func call(withParamModel paramModel: Any, completionHandler: CompletionHandlerProtocol) {
        guard let params = paramModel as? WriteImageFileMethodParamModel, let name = params.name, let base64 = params.base64 else {
            completionHandler.handleCompletion(status: .invalidParameter(message: "name and base64 are required"), result: nil)
            return
        }
        ImageFiles.queue.async {
            let path = ImageFiles.write(name: name, base64: base64)
            if path.isEmpty {
                completionHandler.handleCompletion(status: .failed(message: "write failed"), result: nil)
            } else {
                let model = WriteImageFileMethodResultModel()
                model.path = path
                completionHandler.handleCompletion(status: .succeeded(), result: model)
            }
        }
    }
}

@objc(LNKClearImageFilesMethodParamModel)
public class ClearImageFilesMethodParamModel: SPKMethodModel {
    @objc public override class func requiredKeyPaths() -> Set<String>? { nil }

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { [:] }
}

@objc(LNKClearImageFilesMethodResultModel)
public class ClearImageFilesMethodResultModel: SPKMethodModel {
    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { [:] }
}

@objc(LNKClearImageFilesMethod)
public class ClearImageFilesMethod: PipeMethod {
    public override var methodName: String { Self.methodName() }
    public override class func methodName() -> String { HostPlugins.names.method("clearImageFiles") }

    @objc public override var paramsModelClass: AnyClass { ClearImageFilesMethodParamModel.self }
    @objc public override var resultModelClass: AnyClass { ClearImageFilesMethodResultModel.self }

    @objc public override func call(withParamModel paramModel: Any, completionHandler: CompletionHandlerProtocol) {
        ImageFiles.queue.async {
            if let directory = ImageFiles.directory { try? FileManager.default.removeItem(at: directory) }
            completionHandler.handleCompletion(status: .succeeded(), result: nil)
        }
    }
}
