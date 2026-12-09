// Sparkling method decodeVoice (default `host.decodeVoice`): turns an Ogg/Opus audio file into WAV for playback.
// Only takes a downloaded file path inside the app sandbox, writes a .wav next to it and answers its path;
// decoding is in OggOpusDecoder.

import Foundation
import LynativeKitCore
import SparklingMethod

@objc(LNKDecodeVoiceMethodParamModel)
public class DecodeVoiceMethodParamModel: SPKMethodModel {
    @objc public var path: String?

    @objc public override class func requiredKeyPaths() -> Set<String>? { nil }

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { ["path": "path"] }
}

@objc(LNKDecodeVoiceMethodResultModel)
public class DecodeVoiceMethodResultModel: SPKMethodModel {
    @objc public var path: String?

    @objc public override class func jsonKeyPathsByPropertyKey() -> [AnyHashable: Any] { ["path": "path"] }

    public override func toDict() throws -> [String: Any]? { ["path": path ?? ""] }
}

@objc(LNKDecodeVoiceMethod)
public class DecodeVoiceMethod: PipeMethod {
    public override var methodName: String { Self.methodName() }
    public override class func methodName() -> String { HostPlugins.names.method("decodeVoice") }

    @objc public override var paramsModelClass: AnyClass { DecodeVoiceMethodParamModel.self }
    @objc public override var resultModelClass: AnyClass { DecodeVoiceMethodResultModel.self }

    @objc public override func call(withParamModel paramModel: Any, completionHandler: CompletionHandlerProtocol) {
        let raw = (paramModel as? DecodeVoiceMethodParamModel)?.path ?? ""
        let input = URL(fileURLWithPath: raw.hasPrefix("file://") ? String(raw.dropFirst(7)) : raw).standardizedFileURL
        let home = URL(fileURLWithPath: NSHomeDirectory()).standardizedFileURL.path + "/"
        guard input.path.hasPrefix(home), ["ogg", "opus"].contains(input.pathExtension.lowercased()),
              FileManager.default.fileExists(atPath: input.path) else {
            completionHandler.handleCompletion(status: .invalidParameter(message: "path"), result: nil)
            return
        }
        let output = input.deletingPathExtension().appendingPathExtension("wav")
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                try OggOpusDecoder.transcode(input: input, output: output)
                let model = DecodeVoiceMethodResultModel(); model.path = output.path
                DispatchQueue.main.async { completionHandler.handleCompletion(status: .succeeded(), result: model) }
            } catch {
                try? FileManager.default.removeItem(at: output)
                DispatchQueue.main.async { completionHandler.handleCompletion(status: .failed(message: "transcode"), result: nil) }
            }
        }
    }
}
