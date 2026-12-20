import Foundation
import CoreImage
import AVFoundation

/// How a clip's pixel values are encoded, which decides how a look reads them.
enum SourceEncoding: String {
    case hlg, appleLog, sdr

    var label: String {
        switch self {
        case .hlg: return "HDR HLG"
        case .appleLog: return "Apple Log"
        case .sdr: return "SDR"
        }
    }

    static func of(_ track: AVAssetTrack) async -> SourceEncoding {
        let descs = (try? await track.load(.formatDescriptions)) ?? []
        guard let d = descs.first,
              let tf = CMFormatDescriptionGetExtension(d, extensionKey: kCMFormatDescriptionExtension_TransferFunction) as? String
        else { return .sdr }
        if tf == (kCVImageBufferTransferFunction_ITU_R_2100_HLG as String) { return .hlg }
        if tf.lowercased().contains("log") { return .appleLog }
        return .sdr
    }
}

/// The three SI looks, plus Natural (a clean Log to HDR conversion). Each is a function on
/// scene-linear BT.2020 light where 0.18 is mid grey; the same maths runs in the Android app's
/// shader, and is written out as .cube files for editors.
enum Look: String, CaseIterable, Identifiable {
    case natural, crisp, film, polaroid
    var id: String { rawValue }

    var name: String {
        switch self {
        case .natural: return "Natural"
        case .crisp: return "Crisp"
        case .film: return "Film"
        case .polaroid: return "Polaroid '80s"
        }
    }
    var blurb: String {
        switch self {
        case .natural: return "Clean, as shot"
        case .crisp: return "Clear, punchy and colourful"
        case .film: return "Soft highlight roll-off and filmic colour, in the spirit of ARRI's K1S1 look"
        case .polaroid: return "Faded blacks, warm highlights and cool shadows of 1980s instant film"
        }
    }

    // MARK: The looks

    func apply(_ c: SIMD3<Double>) -> SIMD3<Double> {
        var x = c
        switch self {
        case .natural:
            break
        case .crisp:
            x = contrast(x, 1.12)
            x = vibrance(x, 0.30)
            x = saturate(x, 1.08)
        case .film:
            x = contrast(x, 1.04)
            x = shoulder(x, knee: 2.0, range: 2.6)
            let s = stops(luma(x))
            // Warm mids, slightly teal deep shadows.
            let shadow = clamp01((-1.5 - s) / 3.0)
            let mid = clamp01(1 - abs(s) / 3.0)
            x *= SIMD3(1 + 0.025 * mid - 0.02 * shadow, 1 + 0.008 * shadow, 1 - 0.025 * mid + 0.035 * shadow)
            // Highlights lose saturation the way film does.
            let hl = clamp01((s - 1.0) / 2.5)
            x = saturate(x, 0.94 - 0.30 * hl)
            x += SIMD3(repeating: 0.0012)   // gentle toe
        case .polaroid:
            x = contrast(x, 0.82)
            x = shoulder(x, knee: 0.8, range: 1.4)
            let s = stops(luma(x))
            let hl = clamp01((s + 0.5) / 2.5)
            let sh = clamp01((-0.5 - s) / 3.0)
            x *= SIMD3(1 + 0.07 * hl - 0.05 * sh, 1 + 0.035 * hl + 0.02 * sh, 1 - 0.13 * hl + 0.07 * sh)
            x = saturate(x, 0.80)
            let y = luma(x)
            x.x += 0.18 * max(0, x.x - y)   // reds still pop
            x = x * 0.90 + SIMD3(repeating: 0.016)   // faded blacks, dull whites
        }
        return simd_max(x, SIMD3(repeating: 0))
    }

    // MARK: Encoded values in and out

    /// Maps one encoded RGB value (0-1) of a clip to the encoded output value.
    func map(_ e: SIMD3<Double>, from src: SourceEncoding, hdrOut: Bool) -> SIMD3<Double> {
        let lin: SIMD3<Double>
        switch src {
        case .hlg: lin = e.map(hlgToLinear) * (0.18 / hlgGrey)
        case .appleLog: lin = e.map(appleLogToLinear)
        case .sdr: lin = e.map { pow(max($0, 0), 2.4) }
        }
        let out = apply(lin)
        if hdrOut { return out.map { linearToHLG($0 * hlgGrey / 0.18) } }
        return out.map { pow(min(max($0, 0), 1), 1 / 2.4) }
    }

    /// RGBA float cube data for CIColorCube.
    func cubeData(size n: Int = 33, from src: SourceEncoding, hdrOut: Bool) -> Data {
        var floats = [Float](repeating: 0, count: n * n * n * 4)
        var i = 0
        for b in 0..<n { for g in 0..<n { for r in 0..<n {
            let e = SIMD3(Double(r), Double(g), Double(b)) / Double(n - 1)
            let o = map(e, from: src, hdrOut: hdrOut)
            floats[i] = Float(o.x); floats[i + 1] = Float(o.y); floats[i + 2] = Float(o.z); floats[i + 3] = 1
            i += 4
        } } }
        return floats.withUnsafeBufferPointer { Data(buffer: $0) }
    }

    /// A .cube file (Resolve, Premiere, Final Cut, LumaFusion) for this look.
    func cubeFile(size n: Int = 33, from src: SourceEncoding) -> String {
        var s = "TITLE \"SI Camera \(name) (\(src.label) in, HDR HLG out)\"\nLUT_3D_SIZE \(n)\nDOMAIN_MIN 0 0 0\nDOMAIN_MAX 1 1 1\n"
        for b in 0..<n { for g in 0..<n { for r in 0..<n {
            let o = map(SIMD3(Double(r), Double(g), Double(b)) / Double(n - 1), from: src, hdrOut: true)
            s += String(format: "%.6f %.6f %.6f\n", o.x, o.y, o.z)
        } } }
        return s
    }

    /// Writes every look as .cube files into Documents/LUTs, so they show in the Files app.
    static func writeCubeFiles() {
        let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("LUTs")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        for look in Look.allCases where look != .natural {
            for src in [SourceEncoding.hlg, .appleLog] {
                let url = dir.appendingPathComponent("SI \(look.name.replacingOccurrences(of: "'", with: "")) - \(src.label) to HLG.cube")
                if !FileManager.default.fileExists(atPath: url.path) {
                    try? look.cubeFile(from: src).write(to: url, atomically: true, encoding: .utf8)
                }
            }
        }
    }
}

// MARK: Transfer functions (BT.2100 HLG, Apple Log white paper)

private let hlgA = 0.17883277, hlgB = 0.28466892, hlgC = 0.55991073
/// HLG scene light for 18% grey (38% signal).
let hlgGrey = 0.38 * 0.38 / 3

func hlgToLinear(_ e: Double) -> Double {
    let v = min(max(e, 0), 1)
    return v <= 0.5 ? v * v / 3 : (exp((v - hlgC) / hlgA) + hlgB) / 12
}

func linearToHLG(_ l: Double) -> Double {
    let v = max(l, 0)
    let e = v <= 1.0 / 12 ? sqrt(3 * v) : hlgA * log(12 * v - hlgB) + hlgC
    return min(max(e, 0), 1)
}

private let alR0 = -0.05641088, alRt = 0.01, alC = 47.28711236, alB = 0.00964052, alG = 0.08550479, alBeta = 0.69336945

func appleLogToLinear(_ p: Double) -> Double {
    let pt = alC * (alRt - alR0) * (alRt - alR0)
    if p >= pt { return pow(2, (p - alBeta) / alG) - alB }
    return max(sqrt(max(p, 0) / alC) + alR0, 0)
}

// MARK: Small colour helpers

private func luma(_ x: SIMD3<Double>) -> Double { 0.2627 * x.x + 0.6780 * x.y + 0.0593 * x.z }
private func stops(_ y: Double) -> Double { log2(max(y, 1e-6) / 0.18) }
private func clamp01(_ v: Double) -> Double { min(max(v, 0), 1) }

/// Contrast around mid grey, done in stops so it behaves like a film curve.
private func contrast(_ x: SIMD3<Double>, _ k: Double) -> SIMD3<Double> {
    let y = luma(x)
    guard y > 1e-6 else { return x }
    let y2 = 0.18 * pow(2, stops(y) * k)
    return x * (y2 / y)
}

/// Rolls highlights off above `knee` stops over grey so they never clip hard.
private func shoulder(_ x: SIMD3<Double>, knee: Double, range: Double) -> SIMD3<Double> {
    let y = luma(x)
    let s = stops(y)
    guard s > knee else { return x }
    let d = s - knee
    let s2 = knee + d / (1 + d / range)
    return x * (pow(2, s2) * 0.18 / y)
}

private func saturate(_ x: SIMD3<Double>, _ k: Double) -> SIMD3<Double> {
    let y = luma(x)
    return SIMD3(repeating: y) + (x - SIMD3(repeating: y)) * k
}

/// Boosts colour most where it's weakest, so skin doesn't go orange.
private func vibrance(_ x: SIMD3<Double>, _ k: Double) -> SIMD3<Double> {
    let mx = max(x.x, max(x.y, x.z)), mn = min(x.x, min(x.y, x.z))
    let sat = mx > 1e-6 ? (mx - mn) / mx : 0
    return saturate(x, 1 + k * (1 - sat))
}

private extension SIMD3 where Scalar == Double {
    func map(_ f: (Double) -> Double) -> SIMD3<Double> { SIMD3(f(x), f(y), f(z)) }
}

/// Builds the CoreImage filter and colour settings to show or bake a look into a clip.
struct LookRenderer {
    let look: Look
    let source: SourceEncoding
    /// No colour management: the cube maps the clip's encoded values straight to HLG values.
    static let context = CIContext(options: [.workingColorSpace: NSNull(), .outputColorSpace: NSNull(),
                                             .workingFormat: CIFormat.RGBAh])
    var hdrOut: Bool { source != .sdr }

    var isIdentity: Bool { look == .natural && source != .appleLog }

    func videoComposition(for asset: AVAsset) async throws -> AVVideoComposition? {
        guard !isIdentity else { return nil }
        let cube = look.cubeData(from: source, hdrOut: hdrOut)
        let comp = try await AVVideoComposition.videoComposition(with: asset) { request in
            let f = CIFilter(name: "CIColorCube")!
            f.setValue(33, forKey: "inputCubeDimension")
            f.setValue(cube, forKey: "inputCubeData")
            f.setValue(request.sourceImage, forKey: kCIInputImageKey)
            let out = f.outputImage?.cropped(to: request.sourceImage.extent) ?? request.sourceImage
            request.finish(with: out, context: LookRenderer.context)
        }
        let m = comp.mutableCopy() as! AVMutableVideoComposition
        if hdrOut {
            m.colorPrimaries = AVVideoColorPrimaries_ITU_R_2020
            m.colorTransferFunction = AVVideoTransferFunction_ITU_R_2100_HLG
            m.colorYCbCrMatrix = AVVideoYCbCrMatrix_ITU_R_2020
        }
        return m
    }
}
