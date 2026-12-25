import AVFoundation
import CoreMedia

/// What the recording is encoded as. Ordered from most data to least.
enum VideoCodec: String, CaseIterable, Identifiable, Codable {
    case proResRAW, proRes422HQ, proRes422, hevc, h264
    var id: String { rawValue }

    var label: String {
        switch self {
        case .proResRAW: return "ProRes RAW"
        case .proRes422HQ: return "ProRes 422 HQ"
        case .proRes422: return "ProRes 422"
        case .hevc: return "HEVC (H.265)"
        case .h264: return "H.264"
        }
    }
    var short: String {
        switch self {
        case .proResRAW: return "PRORES RAW"
        case .proRes422HQ: return "PRORES HQ"
        case .proRes422: return "PRORES"
        case .hevc: return "HEVC"
        case .h264: return "H.264"
        }
    }
    var avType: AVVideoCodecType {
        switch self {
        case .proResRAW:
            if #available(iOS 26.0, *) { return .proResRAW }
            return AVVideoCodecType(rawValue: "aprn")
        case .proRes422HQ: return .proRes422HQ
        case .proRes422: return .proRes422
        case .hevc: return .hevc
        case .h264: return .h264
        }
    }
    var isProRes: Bool { self == .proRes422HQ || self == .proRes422 || self == .proResRAW }
    /// Codecs that take a bitrate we choose (ProRes is fixed-quality, intra-frame).
    var takesBitrate: Bool { self == .hevc || self == .h264 }
}

/// The colour/gamma the sensor data is recorded in.
enum ColorMode: String, CaseIterable, Identifiable, Codable {
    case appleLog2, appleLog, hdrHLG, p3, sRGB
    var id: String { rawValue }

    var label: String {
        switch self {
        case .appleLog2: return "Apple Log 2"
        case .appleLog: return "Apple Log"
        case .hdrHLG: return "HDR (HLG / Dolby Vision)"
        case .p3: return "SDR, wide colour (P3)"
        case .sRGB: return "SDR (Rec. 709)"
        }
    }
    var short: String {
        switch self {
        case .appleLog2: return "LOG 2"
        case .appleLog: return "LOG"
        case .hdrHLG: return "HDR"
        case .p3: return "P3"
        case .sRGB: return "SDR"
        }
    }
    var isLog: Bool { self == .appleLog || self == .appleLog2 }

    /// AVCaptureColorSpace for this mode. Apple Log 2 (iPhone 17 Pro) is matched by raw value,
    /// so the app builds with SDKs that don't name it yet: it is the space after Apple Log.
    func matches(_ space: AVCaptureColorSpace) -> Bool {
        switch self {
        case .appleLog2: return space.rawValue > AVCaptureColorSpace.appleLog.rawValue
        case .appleLog: return space == .appleLog
        case .hdrHLG: return space == .HLG_BT2020
        case .p3: return space == .P3_D65
        case .sRGB: return space == .sRGB
        }
    }
    static func from(_ space: AVCaptureColorSpace) -> ColorMode? {
        allCases.first { $0.matches(space) }
    }
}

enum Stabilization: String, CaseIterable, Identifiable, Codable {
    case off, standard, cinematic
    var id: String { rawValue }
    var label: String {
        switch self {
        case .off: return "Off (full sensor width)"
        case .standard: return "Standard"
        case .cinematic: return "Cinematic (smoothest, crops more)"
        }
    }
}

enum AudioQuality: String, CaseIterable, Identifiable, Codable {
    case pcm24, aac320
    var id: String { rawValue }
    var label: String {
        switch self {
        case .pcm24: return "Uncompressed 24-bit 48 kHz"
        case .aac320: return "AAC 320 kbps"
        }
    }
}

/// One format the camera offers, reduced to what matters for picking the best one.
struct FormatInfo {
    let format: AVCaptureDevice.Format
    let width: Int
    let height: Int
    let maxFPS: Double
    let pixelFormat: FourCharCode
    let colorModes: [ColorMode]

    init(_ f: AVCaptureDevice.Format) {
        format = f
        let d = CMVideoFormatDescriptionGetDimensions(f.formatDescription)
        width = Int(d.width); height = Int(d.height)
        maxFPS = f.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 30
        pixelFormat = CMFormatDescriptionGetMediaSubType(f.formatDescription)
        colorModes = f.supportedColorSpaces.compactMap(ColorMode.from)
    }

    var pixels: Int { width * height }
    var isRAW: Bool { pixelFormat == kCVPixelFormatType_96VersatileBayerPacked12 }
    var is422_10bit: Bool { pixelFormat == kCVPixelFormatType_422YpCbCr10BiPlanarVideoRange }
    var is420_10bit: Bool {
        pixelFormat == kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
            || pixelFormat == kCVPixelFormatType_420YpCbCr10BiPlanarFullRange
    }
    var isTenBit: Bool { is422_10bit || is420_10bit || isRAW }
    var aspect: Double { Double(width) / Double(max(height, 1)) }
    var isWidescreen: Bool { abs(aspect - 16.0 / 9.0) < 0.03 }
    var isFourThree: Bool { abs(aspect - 4.0 / 3.0) < 0.05 || abs(aspect - 1.3968) < 0.03 }

    func supports(fps: Double) -> Bool {
        format.videoSupportedFrameRateRanges.contains { $0.minFrameRate <= fps + 0.01 && $0.maxFrameRate >= fps - 0.01 }
    }
}

/// The user's choices. `nil` means "the best this phone can do".
struct CaptureChoice: Codable, Equatable {
    var lensID: String? = nil
    var resolution: Resolution? = nil
    var fps: Double? = nil
    var codec: VideoCodec? = nil
    var color: ColorMode? = nil
    var allowRAW = false
    var openGate = false
    var preferLog = false
    var stabilization: Stabilization = .standard
    var audio: AudioQuality = .pcm24
    var saveToPhotos = true

    struct Resolution: Codable, Hashable {
        let width: Int
        let height: Int
        var label: String {
            switch width {
            case 7680...: return "8K (\(width)×\(height))"
            case 5760...: return "6K (\(width)×\(height))"
            case 4000...: return "Open gate \(width)×\(height)"
            case 3840...: return "4K (\(width)×\(height))"
            case 2700...: return "\(width)×\(height)"
            case 1920...: return "1080p (\(width)×\(height))"
            case 1280...: return "720p (\(width)×\(height))"
            default: return "\(width)×\(height)"
            }
        }
        var short: String {
            switch width {
            case 7680...: return "8K"
            case 5760...: return "6K"
            case 4000...: return "\(width)×\(height)"
            case 3840...: return "4K"
            case 1920...: return "1080p"
            case 1280...: return "720p"
            default: return "\(height)p"
            }
        }
    }

    static func load() -> CaptureChoice {
        guard let data = UserDefaults.standard.data(forKey: "captureChoice"),
              let c = try? JSONDecoder().decode(CaptureChoice.self, from: data) else { return CaptureChoice() }
        return c
    }
    func save() {
        if let data = try? JSONEncoder().encode(self) { UserDefaults.standard.set(data, forKey: "captureChoice") }
    }
}

/// What is actually set on the camera right now, for the HUD and the settings sheet.
struct ActiveSetup: Equatable {
    var lensName = "—"
    var width = 0
    var height = 0
    var fps: Double = 0
    var codec: VideoCodec = .hevc
    var color: ColorMode = .sRGB
    var tenBit = false
    var bitrateMbps: Double = 0
    var stabilization = "Off"
    var audio = "—"
    /// Rough recording size, used to show minutes left on the storage.
    var megabytesPerMinute: Double = 0

    var resolution: CaptureChoice.Resolution { .init(width: width, height: height) }
    var summary: String {
        guard width > 0 else { return "NO CAMERA" }
        let f = fps.rounded() == fps ? String(Int(fps)) : String(format: "%.2f", fps)
        return "\(resolution.short) · \(f) · \(codec.short) · \(color.short)\(tenBit && !color.isLog && color != .hdrHLG ? " · 10-BIT" : "")"
    }
}

/// Bits per pixel per frame for the bitrate we ask the H.264/HEVC encoder for. Apple's own
/// camera uses roughly 0.1; 0.3 keeps fine detail and grain through motion.
func targetBitrate(width: Int, height: Int, fps: Double, codec: VideoCodec) -> Int {
    let bpp = codec == .h264 ? 0.4 : 0.3
    let bits = Double(width * height) * fps * bpp
    let cap = codec == .h264 ? 240_000_000.0 : 400_000_000.0
    return Int(min(max(bits, 20_000_000), cap))
}

/// Approximate ProRes data rates (Apple's ProRes white paper) scaled from 1080p30.
func proResMbps(width: Int, height: Int, fps: Double, codec: VideoCodec) -> Double {
    let base: Double
    switch codec {
    case .proRes422HQ: base = 220
    case .proRes422: base = 147
    case .proResRAW: base = 300
    default: base = 0
    }
    return base * Double(width * height) / (1920.0 * 1080.0) * fps / 30.0
}

/// How exposure is driven. The on-screen vertical slider controls a different thing in each.
enum ExposureMode: String, CaseIterable, Identifiable, Codable {
    case auto, nativeISO, shutter180
    var id: String { rawValue }
    var label: String {
        switch self {
        case .auto: return "Auto (slider = brightness)"
        case .nativeISO: return "Native ISO (slider = shutter)"
        case .shutter180: return "180° shutter (slider = ISO)"
        }
    }
    var short: String {
        switch self {
        case .auto: return "AUTO"
        case .nativeISO: return "NATIVE ISO"
        case .shutter180: return "180°"
        }
    }
}

enum WhiteBalance: String, CaseIterable, Identifiable, Codable {
    case auto, locked, daylight, cloudy, shade, tungsten, fluorescent, custom
    var id: String { rawValue }
    var label: String {
        switch self {
        case .auto: return "Auto"
        case .locked: return "Lock current"
        case .daylight: return "Daylight 5600K"
        case .cloudy: return "Cloudy 6500K"
        case .shade: return "Shade 7500K"
        case .tungsten: return "Tungsten 3200K"
        case .fluorescent: return "Fluorescent 4000K"
        case .custom: return "Custom Kelvin"
        }
    }
    var kelvin: Float? {
        switch self {
        case .daylight: return 5600
        case .cloudy: return 6500
        case .shade: return 7500
        case .tungsten: return 3200
        case .fluorescent: return 4000
        default: return nil
        }
    }
}

/// A recording the app made, for review and trimming.
struct ClipRef: Codable, Identifiable, Equatable {
    var id = UUID()
    var photosID: String?
    var path: String?
    var date = Date()
    var summary: String

    static func load() -> [ClipRef] {
        guard let d = UserDefaults.standard.data(forKey: "clips"),
              let c = try? JSONDecoder().decode([ClipRef].self, from: d) else { return [] }
        return c
    }
    static func save(_ clips: [ClipRef]) {
        if let d = try? JSONEncoder().encode(Array(clips.prefix(30))) { UserDefaults.standard.set(d, forKey: "clips") }
    }
}
