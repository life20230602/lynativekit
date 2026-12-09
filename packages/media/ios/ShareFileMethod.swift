// Sparkling method shareFile (default `host.shareFile`): writes text the page already has (e.g. an app log) to one
// UTF-8 .txt in tmp/share (name [A-Za-z0-9._-]{1,80}.txt) and shows UIActivityViewController.
// Completed answers success; cancelled answers failure message "cancelled".

import Foundation
import LynativeKitCore
import SparklingMethod
import UIKit

@objc(LNKShareFileMethodParamModel)
public class ShareFileMethodParamModel: SPKMethodModel {
    @objc public var name: String?
    @objc public var text: String?

    @objc public override class func requiredKeyPaths() -> Set<String>? { nil }

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { ["name": "name", "text": "text"] }
}

@objc(LNKShareFileMethodResultModel)
public class ShareFileMethodResultModel: SPKMethodModel {
    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { [:] }
}

@objc(LNKShareFileMethod)
public class ShareFileMethod: PipeMethod {
    public override var methodName: String { Self.methodName() }
    public override class func methodName() -> String { HostPlugins.names.method("shareFile") }

    @objc public override var paramsModelClass: AnyClass { ShareFileMethodParamModel.self }
    @objc public override var resultModelClass: AnyClass { ShareFileMethodResultModel.self }

    private static let maxChars = 8 * 1024 * 1024

    @objc public override func call(withParamModel paramModel: Any, completionHandler: CompletionHandlerProtocol) {
        guard let params = paramModel as? ShareFileMethodParamModel,
              let name = params.name, name.range(of: "^[A-Za-z0-9._-]{1,80}\\.txt$", options: .regularExpression) != nil,
              let text = params.text, !text.isEmpty, text.count <= Self.maxChars else {
            completionHandler.handleCompletion(status: .invalidParameter(message: "name and text are required"), result: nil)
            return
        }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("share", isDirectory: true)
        let file = directory.appendingPathComponent(name)
        do {
            try? FileManager.default.removeItem(at: directory)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try text.write(to: file, atomically: true, encoding: .utf8)
        } catch {
            completionHandler.handleCompletion(status: .failed(message: "write failed"), result: nil)
            return
        }
        DispatchQueue.main.async {
            guard let presenter = HostPlugins.topViewController() else {
                completionHandler.handleCompletion(status: .failed(message: "No presenter."), result: nil)
                return
            }
            let sheet = UIActivityViewController(activityItems: [file], applicationActivities: nil)
            sheet.popoverPresentationController?.sourceView = presenter.view
            sheet.popoverPresentationController?.sourceRect = CGRect(x: presenter.view.bounds.midX, y: presenter.view.bounds.midY, width: 0, height: 0)
            sheet.completionWithItemsHandler = { _, completed, _, error in
                if completed {
                    completionHandler.handleCompletion(status: .succeeded(), result: nil)
                } else {
                    completionHandler.handleCompletion(status: .failed(message: error?.localizedDescription ?? "cancelled"), result: nil)
                }
            }
            presenter.present(sheet, animated: true)
        }
    }

}
