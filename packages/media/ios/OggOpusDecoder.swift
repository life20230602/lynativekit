// Ogg-wrapped Opus voice cannot be played by AVAudioPlayer directly.
// This only splits the Ogg pages into Opus packets, decodes them with the system AVAudioConverter (Opus since iOS 11)
// into 16-bit PCM and writes a WAV. No third-party library, no network.

import AVFoundation
import Foundation

enum OggOpusDecoder {
  struct Failure: Error { let reason: String }

  /// Reassembles Ogg packets: a lacing value below 255 ends a packet, 255 continues it (also across pages).
  static func packets(_ data: Data) throws -> [Data] {
    let bytes = [UInt8](data)
    var packets: [Data] = [], partial: [UInt8] = [], position = 0
    while position < bytes.count {
      guard position + 27 <= bytes.count, bytes[position] == 0x4F, bytes[position + 1] == 0x67,
            bytes[position + 2] == 0x67, bytes[position + 3] == 0x53 else { throw Failure(reason: "page") }
      let segments = Int(bytes[position + 26]), table = position + 27
      guard table + segments <= bytes.count else { throw Failure(reason: "segments") }
      var body = table + segments
      for index in 0..<segments {
        let length = Int(bytes[table + index])
        guard body + length <= bytes.count else { throw Failure(reason: "body") }
        partial.append(contentsOf: bytes[body..<(body + length)]); body += length
        if length < 255 { packets.append(Data(partial)); partial.removeAll(keepingCapacity: true) }
      }
      position = body
    }
    return packets
  }

  /// Samples per channel at 48 kHz from the Opus TOC byte (RFC 6716 section 3.1).
  static func frames(_ packet: Data) -> Int {
    guard let toc = packet.first else { return 0 }
    let config = Int(toc >> 3)
    let tenths: Int // frame duration in 0.1 ms
    if config < 12 { tenths = [100, 200, 400, 600][config % 4] }
    else if config < 16 { tenths = [100, 200][config % 2] }
    else { tenths = [25, 50, 100, 200][config % 4] }
    let count: Int
    switch toc & 3 {
    case 0: count = 1
    case 3: count = packet.count > 1 ? Int(packet[packet.startIndex + 1] & 0x3F) : 0
    default: count = 2
    }
    return tenths * 48 / 10 * count
  }

  /// Decodes `input` (Ogg Opus) into a 16-bit PCM WAV at `output`; returns the duration in seconds.
  @discardableResult
  static func transcode(input: URL, output: URL) throws -> Double {
    let all = try packets(Data(contentsOf: input))
    guard all.count >= 2, all[0].count >= 19, all[0].starts(with: Array("OpusHead".utf8)) else { throw Failure(reason: "head") }
    let head = [UInt8](all[0])
    let channels = Int(head[9]), preSkip = Int(head[10]) | Int(head[11]) << 8
    guard channels == 1 || channels == 2 else { throw Failure(reason: "channels") }
    var description = AudioStreamBasicDescription(mSampleRate: 48_000, mFormatID: kAudioFormatOpus, mFormatFlags: 0,
      mBytesPerPacket: 0, mFramesPerPacket: 960, mBytesPerFrame: 0, mChannelsPerFrame: UInt32(channels), mBitsPerChannel: 0, mReserved: 0)
    guard let source = AVAudioFormat(streamDescription: &description),
          let target = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000, channels: AVAudioChannelCount(channels), interleaved: true),
          let converter = AVAudioConverter(from: source, to: target) else { throw Failure(reason: "converter") }
    try? FileManager.default.removeItem(at: output)
    let file = try AVAudioFile(forWriting: output, settings: target.settings, commonFormat: .pcmFormatInt16, interleaved: true)
    var skip = preSkip, written = 0
    for packet in all.dropFirst(2) where !packet.isEmpty {
      let expected = frames(packet)
      guard expected > 0 else { continue }
      let compressed = AVAudioCompressedBuffer(format: source, packetCapacity: 1, maximumPacketSize: packet.count)
      packet.withUnsafeBytes { compressed.data.copyMemory(from: $0.baseAddress!, byteCount: packet.count) }
      compressed.packetDescriptions?.pointee = AudioStreamPacketDescription(mStartOffset: 0, mVariableFramesInPacket: 0,
        mDataByteSize: UInt32(packet.count))
      compressed.packetCount = 1; compressed.byteLength = UInt32(packet.count)
      guard let pcm = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: AVAudioFrameCount(max(expected, 5760))) else { throw Failure(reason: "buffer") }
      var supplied = false, failure: NSError?
      let status = converter.convert(to: pcm, error: &failure) { _, state in
        if supplied { state.pointee = .noDataNow; return nil }
        supplied = true; state.pointee = .haveData; return compressed
      }
      guard status != .error else { throw failure ?? Failure(reason: "decode") }
      var length = Int(pcm.frameLength)
      if skip > 0, length > 0, let samples = pcm.int16ChannelData?[0] {
        // Opus pre-skip: the decoder's first samples are priming, not audio.
        let drop = min(skip, length); skip -= drop; length -= drop
        if length > 0 { samples.update(from: samples + drop * channels, count: length * channels) }
        pcm.frameLength = AVAudioFrameCount(length)
      }
      if length > 0 { try file.write(from: pcm); written += length }
    }
    guard written > 0 else { throw Failure(reason: "empty") }
    return Double(written) / 48_000
  }
}
