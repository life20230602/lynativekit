import AudioToolbox
import AVFoundation
import Foundation

/// Alert tones before a call connects: incoming ringtone with repeating vibration, outgoing ringback (same modes as
/// Android CallAlert).
enum CallAlert {
  private static var currentMode = "off"
  private static var player: AVAudioPlayer?
  private static var vibrateTimer: Timer?

  static func setMode(_ rawMode: String?) {
    let mode: String
    switch rawMode?.lowercased() {
    case "incoming": mode = "incoming"
    case "outgoing": mode = "outgoing"
    default: mode = "off"
    }
    DispatchQueue.main.async {
      if mode == currentMode { return }
      stopInternal()
      currentMode = mode
      if mode == "incoming" {
        startIncoming()
      } else if mode == "outgoing" {
        startOutgoing()
      }
    }
  }

  static func stop() {
    DispatchQueue.main.async {
      currentMode = "off"
      stopInternal()
    }
  }

  private static func stopInternal() {
    vibrateTimer?.invalidate()
    vibrateTimer = nil
    player?.stop()
    player = nil
  }

  private static func startIncoming() {
    AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
    vibrateTimer = Timer.scheduledTimer(withTimeInterval: 1.7, repeats: true) { _ in
      AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
    }
    playSynthesizedLoop(incoming: true)
  }

  private static func startOutgoing() {
    playSynthesizedLoop(incoming: false)
  }

  private static func playSynthesizedLoop(incoming: Bool) {
    let session = AVAudioSession.sharedInstance()
    if incoming {
      try? session.setCategory(.ambient, options: [.mixWithOthers])
    } else {
      try? session.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetooth])
    }
    try? session.setActive(true)
    let wav = buildToneWav(incoming: incoming)
    guard let p = try? AVAudioPlayer(data: wav, fileTypeHint: AVFileType.wav.rawValue) else { return }
    p.numberOfLoops = -1
    p.volume = incoming ? 0.85 : 0.45
    p.prepareToPlay()
    p.play()
    player = p
  }

  private static func buildToneWav(incoming: Bool) -> Data {
    let sampleRate = 16000
    let durationSec = incoming ? 3 : 4
    let totalSamples = sampleRate * durationSec
    let dataBytes = totalSamples * 2
    var data = Data(capacity: 44 + dataBytes)
    func appendASCII(_ s: String) { data.append(contentsOf: s.utf8) }
    func appendLE32(_ v: UInt32) { var x = v.littleEndian; withUnsafeBytes(of: &x) { data.append(contentsOf: $0) } }
    func appendLE16(_ v: UInt16) { var x = v.littleEndian; withUnsafeBytes(of: &x) { data.append(contentsOf: $0) } }

    appendASCII("RIFF")
    appendLE32(UInt32(36 + dataBytes))
    appendASCII("WAVE")
    appendASCII("fmt ")
    appendLE32(16)
    appendLE16(1)
    appendLE16(1)
    appendLE32(UInt32(sampleRate))
    appendLE32(UInt32(sampleRate * 2))
    appendLE16(2)
    appendLE16(16)
    appendASCII("data")
    appendLE32(UInt32(dataBytes))

    for i in 0..<totalSamples {
      let t = Double(i) / Double(sampleRate)
      var sample = 0.0
      if incoming {
        if t < 0.40 {
          let env = min(1.0, min(t / 0.02, (0.40 - t) / 0.04))
          sample = env * (0.55 * sin(2.0 * .pi * 523.25 * t) + 0.45 * sin(2.0 * .pi * 659.25 * t))
        } else if t >= 0.50 && t < 0.95 {
          let local = t - 0.50
          let env = min(1.0, min(local / 0.02, (0.45 - local) / 0.05))
          sample = env * (0.55 * sin(2.0 * .pi * 659.25 * t) + 0.45 * sin(2.0 * .pi * 783.99 * t))
        }
      } else if t < 1.0 {
        let env = min(1.0, min(t / 0.025, (1.0 - t) / 0.04))
        sample = env * 0.5 * (sin(2.0 * .pi * 440.0 * t) + sin(2.0 * .pi * 480.0 * t))
      }
      let pcm = Int16(max(-32767.0, min(32767.0, sample * 12000.0)))
      var le = pcm.littleEndian
      withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
    }
    return data
  }
}
