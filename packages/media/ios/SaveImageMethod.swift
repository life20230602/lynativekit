// Sparkling method saveImage (default `host.saveImage`): writes an image the page already has to the photo library.
// Takes a base64 payload (data: prefix optional) and saves the original bytes (PHAsset); nothing else.

import Foundation
import LynativeKitCore
import Photos
import SparklingMethod

@objc(LNKSaveImageMethodParamModel)
public class SaveImageMethodParamModel: SPKMethodModel {
    /// A data URL or plain Base64 text. Named `payload`, not `dataURL`, so it does not clash with the stock model.
    @objc public var payload: String?

    @objc public override class func requiredKeyPaths() -> Set<String>? {
        return nil
    }

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] {
        return ["payload": "payload"]
    }
}

@objc(LNKSaveImageMethodResultModel)
public class SaveImageMethodResultModel: SPKMethodModel {
    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] {
        return [:]
    }
}

@objc(LNKSaveImageMethod)
public class SaveImageMethod: PipeMethod {
    public override var methodName: String { Self.methodName() }
    public override class func methodName() -> String { HostPlugins.names.method("saveImage") }

    @objc public override var paramsModelClass: AnyClass { SaveImageMethodParamModel.self }
    @objc public override var resultModelClass: AnyClass { SaveImageMethodResultModel.self }

    @objc public override func call(withParamModel paramModel: Any, completionHandler: CompletionHandlerProtocol) {
        guard let params = paramModel as? SaveImageMethodParamModel, let text = params.payload, !text.isEmpty else {
            completionHandler.handleCompletion(status: .invalidParameter(message: "payload is required"), result: nil)
            return
        }
        let base64 = text.range(of: ";base64,").map { String(text[$0.upperBound...]) } ?? text
        guard let data = Data(base64Encoded: base64, options: .ignoreUnknownCharacters), !data.isEmpty else {
            completionHandler.handleCompletion(status: .invalidParameter(message: "Invalid base64 payload"), result: nil)
            return
        }
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { authorization in
            guard authorization == .authorized || authorization == .limited else {
                DispatchQueue.main.async {
                    completionHandler.handleCompletion(status: .failed(message: "No album access."), result: nil)
                }
                return
            }
            PHPhotoLibrary.shared().performChanges({
                let request = PHAssetCreationRequest.forAsset()
                request.addResource(with: .photo, data: data, options: nil)
            }, completionHandler: { success, error in
                DispatchQueue.main.async {
                    if success {
                        completionHandler.handleCompletion(status: .succeeded(), result: nil)
                    } else {
                        completionHandler.handleCompletion(status: .failed(message: error?.localizedDescription ?? "Save to album failed."), result: nil)
                    }
                }
            })
        }
    }
}
