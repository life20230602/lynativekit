// Sparkling method shareImage (default `host.shareImage`): shows the system share sheet for an image the page already
// has (data URL or plain base64). Completed answers success; cancelled answers failure message "cancelled".

import Foundation
import LynativeKitCore
import SparklingMethod
import UIKit

@objc(LNKShareImageMethodParamModel)
public class ShareImageMethodParamModel: SPKMethodModel {
    @objc public var payload: String?

    @objc public override class func requiredKeyPaths() -> Set<String>? { nil }

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { ["payload": "payload"] }
}

@objc(LNKShareImageMethodResultModel)
public class ShareImageMethodResultModel: SPKMethodModel {
    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { [:] }
}

@objc(LNKShareImageMethod)
public class ShareImageMethod: PipeMethod {
    public override var methodName: String { Self.methodName() }
    public override class func methodName() -> String { HostPlugins.names.method("shareImage") }

    @objc public override var paramsModelClass: AnyClass { ShareImageMethodParamModel.self }
    @objc public override var resultModelClass: AnyClass { ShareImageMethodResultModel.self }

    @objc public override func call(withParamModel paramModel: Any, completionHandler: CompletionHandlerProtocol) {
        guard let params = paramModel as? ShareImageMethodParamModel, let text = params.payload, !text.isEmpty else {
            completionHandler.handleCompletion(status: .invalidParameter(message: "payload is required"), result: nil)
            return
        }
        let base64 = text.range(of: ";base64,").map { String(text[$0.upperBound...]) } ?? text
        guard let data = Data(base64Encoded: base64, options: .ignoreUnknownCharacters), let image = UIImage(data: data) else {
            completionHandler.handleCompletion(status: .invalidParameter(message: "Invalid image payload"), result: nil)
            return
        }
        DispatchQueue.main.async {
            guard let presenter = HostPlugins.topViewController() else {
                completionHandler.handleCompletion(status: .failed(message: "No presenter."), result: nil)
                return
            }
            let sheet = UIActivityViewController(activityItems: [image], applicationActivities: nil)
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
