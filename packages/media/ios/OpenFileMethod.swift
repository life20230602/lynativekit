// Sparkling method openFile (default `host.openFile`): hands a file already downloaded into the sandbox to another app
// ("Open in…"). Only existing files under Documents, Library/Caches or tmp (after resolving symlinks) are accepted,
// anything else answers "bad-path". A name ending in .b64 is a Base64 text copy (same contract as Android
// HostMedia.openFile) and is decoded; other files are copied. The copy goes to tmp/open/<random>/<sanitized name>
// ([A-Za-z0-9._-]), and the previous copy is deleted first. UIDocumentInteractionController presentOpenInMenu,
// falling back to presentOptionsMenu.
// Result: code 1 with data.result = "ok"; failures "no-app" / "bad-path" / "fail" (data.__status_message__).
// Nothing is uploaded or changed.

import Foundation
import LynativeKitCore
import SparklingMethod
import UIKit

@objc(LNKOpenFileMethodParamModel)
public class OpenFileMethodParamModel: SPKMethodModel {
    @objc public var path: String?
    @objc public var mime: String?
    @objc public var name: String?

    @objc public override class func requiredKeyPaths() -> Set<String>? { nil }

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { ["path": "path", "mime": "mime", "name": "name"] }
}

@objc(LNKOpenFileMethodResultModel)
public class OpenFileMethodResultModel: SPKMethodModel {
    @objc public var result: String?

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { ["result": "result"] }

    public override func toDict() throws -> [String: Any]? { ["result": result ?? ""] }
}

@objc(LNKOpenFileMethod)
public class OpenFileMethod: PipeMethod {
    public override var methodName: String { Self.methodName() }
    public override class func methodName() -> String { HostPlugins.names.method("openFile") }

    @objc public override var paramsModelClass: AnyClass { OpenFileMethodParamModel.self }
    @objc public override var resultModelClass: AnyClass { OpenFileMethodResultModel.self }

    private static let maxBytes: UInt64 = 512 * 1024 * 1024
    /// Held strongly while the menu is up; otherwise it is released before the user picks anything.
    private static var presenting: (controller: UIDocumentInteractionController, delegate: OpenDelegate)?

    @objc public override func call(withParamModel paramModel: Any, completionHandler: CompletionHandlerProtocol) {
        let params = paramModel as? OpenFileMethodParamModel
        guard let source = Self.sandboxFile(params?.path) else {
            completionHandler.handleCompletion(status: .failed(message: "bad-path"), result: nil)
            return
        }
        DispatchQueue.global(qos: .userInitiated).async {
            let target = try? Self.prepare(source, displayName: params?.name)
            DispatchQueue.main.async {
                guard let target = target, let presenter = HostPlugins.topViewController() else {
                    completionHandler.handleCompletion(status: .failed(message: "fail"), result: nil)
                    return
                }
                let controller = UIDocumentInteractionController(url: target)
                let delegate = OpenDelegate()
                controller.delegate = delegate
                Self.presenting = (controller, delegate)
                // A late dismiss of an earlier menu must not clear this controller: each one clears only itself.
                delegate.onDismiss = { [weak controller] in
                    if let controller = controller, Self.presenting?.controller === controller { Self.presenting = nil }
                }
                let rect = CGRect(x: presenter.view.bounds.midX, y: presenter.view.bounds.midY, width: 0, height: 0)
                let shown = controller.presentOpenInMenu(from: rect, in: presenter.view, animated: true)
                    || controller.presentOptionsMenu(from: rect, in: presenter.view, animated: true)
                if shown {
                    let model = OpenFileMethodResultModel(); model.result = "ok"
                    completionHandler.handleCompletion(status: .succeeded(), result: model)
                } else {
                    if Self.presenting?.controller === controller { Self.presenting = nil }
                    completionHandler.handleCompletion(status: .failed(message: "no-app"), result: nil)
                }
            }
        }
    }

    /// An existing regular file under the sandbox Documents, Library/Caches or tmp (judged after resolving symlinks).
    private static func sandboxFile(_ raw: String?) -> URL? {
        guard var path = raw, !path.isEmpty, path.count <= 4096, !path.contains("\0") else { return nil }
        if path.hasPrefix("file://") { path = String(path.dropFirst(7)) }
        guard path.hasPrefix("/") else { return nil }
        let file = URL(fileURLWithPath: path).resolvingSymlinksInPath().standardizedFileURL
        let manager = FileManager.default
        let roots = [manager.urls(for: .documentDirectory, in: .userDomainMask).first,
                     manager.urls(for: .cachesDirectory, in: .userDomainMask).first,
                     manager.temporaryDirectory].compactMap { $0?.resolvingSymlinksInPath().standardizedFileURL.path }
        guard roots.contains(where: { file.path.hasPrefix($0.hasSuffix("/") ? $0 : $0 + "/") }) else { return nil }
        var directory: ObjCBool = false
        guard manager.fileExists(atPath: file.path, isDirectory: &directory), !directory.boolValue,
              let size = (try? manager.attributesOfItem(atPath: file.path))?[.size] as? UInt64, size > 0, size <= maxBytes else { return nil }
        return file
    }

    private static let openName = "^[A-Za-z0-9][A-Za-z0-9._-]{0,119}$"

    /// The display name made safe with the openName rule: other characters become "_", the stored copy's extension is
    /// kept; a name with nothing left falls back to the stored one.
    static func safeOpenName(_ displayName: String?, stored: String) -> String {
        let storedExt = (stored as NSString).pathExtension
        let ext = !storedExt.isEmpty && storedExt.count <= 12 ? "." + storedExt : ""
        var raw = String((displayName ?? "").trimmingCharacters(in: .whitespacesAndNewlines).prefix(200))
        if !ext.isEmpty && raw.lowercased().hasSuffix(ext.lowercased()) { raw = String(raw.dropLast(ext.count)) }
        var base = raw.replacingOccurrences(of: "[^A-Za-z0-9._-]", with: "_", options: .regularExpression)
            .replacingOccurrences(of: "_+", with: "_", options: .regularExpression)
            .trimmingCharacters(in: CharacterSet(charactersIn: "_.-"))
        base = String(base.prefix(max(0, 120 - ext.count)))
        let candidate = base + ext
        let hasAlnum = base.unicodeScalars.contains { CharacterSet.alphanumerics.contains($0) && $0.isASCII }
        return hasAlnum && candidate.range(of: openName, options: .regularExpression) != nil ? candidate : stored
    }

    /// Base64 copies are decoded and other files copied to tmp/open/<random>/<safe name>; earlier copies are deleted first.
    private static func prepare(_ source: URL, displayName: String?) throws -> URL {
        let manager = FileManager.default
        let encoded = source.pathExtension == "b64"
        let stored = encoded ? source.deletingPathExtension().lastPathComponent : source.lastPathComponent
        guard stored.range(of: openName, options: .regularExpression) != nil else { throw CocoaError(.fileReadInvalidFileName) }
        let root = manager.temporaryDirectory.appendingPathComponent("open", isDirectory: true)
        let rootPath = root.resolvingSymlinksInPath().standardizedFileURL.path + "/"
        guard !source.path.hasPrefix(rootPath) else { throw CocoaError(.fileReadInvalidFileName) }
        // Keep only this one decoded copy: every copy handed out before is deleted.
        try? manager.removeItem(at: root)
        let directory = root.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try manager.createDirectory(at: directory, withIntermediateDirectories: true)
        let target = directory.appendingPathComponent(safeOpenName(displayName, stored: stored))
        do {
            if encoded {
                let text = try Data(contentsOf: source)
                guard let data = Data(base64Encoded: text, options: .ignoreUnknownCharacters), !data.isEmpty else { throw CocoaError(.fileReadCorruptFile) }
                try data.write(to: target, options: .atomic)
            } else {
                try manager.copyItem(at: source, to: target)
            }
        } catch {
            try? manager.removeItem(at: directory)
            throw error
        }
        return target
    }

}

private final class OpenDelegate: NSObject, UIDocumentInteractionControllerDelegate {
    var onDismiss: (() -> Void)?

    func documentInteractionControllerDidDismissOpenInMenu(_ controller: UIDocumentInteractionController) { onDismiss?() }
    func documentInteractionControllerDidDismissOptionsMenu(_ controller: UIDocumentInteractionController) { onDismiss?() }
    func documentInteractionController(_ controller: UIDocumentInteractionController, didEndSendingToApplication application: String?) { onDismiss?() }
}
