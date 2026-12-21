import Foundation
import CoreImage
import CoreImage.CIFilterBuiltins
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
        case .film: return "Soft, buttery texture and contrast, long highlight roll-off and creamy skin, in the spirit of ARRI's K1S1 look"
        case .polaroid: return "An old instant print: warm amber colour, teal-tinted faded blacks, cyan skies and orange reds"
        }
    }

    // MARK: The looks

    func apply(_ c: SIMD3<Double>) -> SIMD3<Double> {
        var x = c
        switch self {
        case .natural:
            break
        case .crisp:
            x = contrast(x, 1.14)
            x = vibrance(x, 0.16)
            x = saturate(x, 1.03)
        case .film:
            // Gentle contrast and a long, early shoulder: the "buttery" ARRI roll-off.
            x = contrast(x, 0.96)
            x = shoulder(x, knee: 1.2, range: 3.0)
            let s = stops(luma(x))
            // Warm mids, slightly teal deep shadows.
            let shadow = clamp01((-1.5 - s) / 3.0)
            let mid = clamp01(1 - abs(s) / 3.0)
            x *= SIMD3(1 + 0.035 * mid - 0.02 * shadow, 1 + 0.01 * mid + 0.012 * shadow, 1 - 0.045 * mid + 0.045 * shadow)
            // Warm tones (red > green > blue) lean golden, so skin reads creamy, not pink.
            let skin = max(0, min(x.x - x.y, x.y - x.z))
            x.y += 0.07 * skin
            // Greens lean olive.
            x.x += 0.12 * max(0, x.y - max(x.x, x.z))
            // Only the brightest highlights lose a little colour.
            let hl = clamp01((s - 1.5) / 3.0)
            x = saturate(x, 1.0 - 0.22 * hl)
            x += SIMD3(repeating: 0.0025)   // soft toe
        case .polaroid:
            x = contrast(x, 0.85)
            x = shoulder(x, knee: 1.0, range: 1.6)
            // Instant-film dyes: blue skies go cyan, greens go olive, reds go orange.
            let o = x
            x.y += 0.35 * max(0, o.z - max(o.x, o.y))
            x.x += 0.25 * max(0, o.y - max(o.x, o.z))
            x.y += 0.10 * max(0, o.x - max(o.y, o.z))
            let s = stops(luma(x))
            let hl = clamp01((s + 1.0) / 3.0)
            let sh = clamp01((-0.5 - s) / 3.0)
            // Warm amber body, creamy highlights, teal-green shadows.
            x *= SIMD3(1.10 + 0.06 * hl - 0.14 * sh, 1.02 + 0.05 * hl + 0.03 * sh, 0.80 - 0.10 * hl + 0.16 * sh)
            x = saturate(x, 0.78)
            x = x * 0.88 + SIMD3(0.014, 0.022, 0.024)   // faded, teal-tinted print blacks
        }
        return simd_max(x, SIMD3(repeating: 0))
    }

    // MARK: Encoded values in and out

    /// Maps one encoded RGB value (0-1) of a clip to the encoded output value.
    func map(_ e: SIMD3<Double>, from src: SourceEncoding, hdrOut: Bool, sky: Bool = false) -> SIMD3<Double> {
        let lin: SIMD3<Double>
        switch src {
        case .hlg: lin = e.map(hlgToLinear) * (0.18 / hlgGrey)
        case .appleLog: lin = e.map(appleLogToLinear)
        case .sdr: lin = e.map { pow(max($0, 0), 2.4) }
        }
        let out = apply(sky ? skyFilter(lin) : lin)
        if hdrOut { return out.map { linearToHLG($0 * hlgGrey / 0.18) } }
        return out.map { pow(min(max($0, 0), 1), 1 / 2.4) }
    }

    /// RGBA float cube data for CIColorCube.
    func cubeData(size n: Int = 33, from src: SourceEncoding, hdrOut: Bool, sky: Bool = false) -> Data {
        var floats = [Float](repeating: 0, count: n * n * n * 4)
        var i = 0
        for b in 0..<n { for g in 0..<n { for r in 0..<n {
            let e = SIMD3(Double(r), Double(g), Double(b)) / Double(n - 1)
            let o = map(e, from: src, hdrOut: hdrOut, sky: sky)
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
                // Rewritten each launch so files always match the current looks.
                try? look.cubeFile(from: src).write(to: url, atomically: true, encoding: .utf8)
            }
        }
    }
}

/// Sky filter at full strength: about a stop of ND (a bit more on bright highlights) and a
/// deeper blue. It's applied as a graduated filter: full over the top of the frame, fading
/// out by just below the top third (see skyAmount), like a soft grad ND plus a polariser.
func skyFilter(_ c: SIMD3<Double>) -> SIMD3<Double> {
    var x = c
    let s = stops(luma(x))
    let blue = clamp01((x.z - max(x.x, x.y * 0.92)) / max(x.z, 1e-6) * 3)
    let pull = 1.0 + 0.5 * smooth(0.5, 3.5, s)
    x *= pow(2, -pull)
    x *= SIMD3(0.92, 0.97, 1.08)   // a hint of deep sky blue (same in LookEffect.kt)
    let m = blue * smooth(-1.0, 1.0, s)
    x = x * (1 - m) + saturate(x, 1.3) * m
    return simd_max(x, SIMD3(repeating: 0))
}

private func smooth(_ a: Double, _ b: Double, _ v: Double) -> Double {
    let t = clamp01((v - a) / (b - a)); return t * t * (3 - 2 * t)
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
    var sky: Bool = false
    /// No colour management: the cube maps the clip's encoded values straight to HLG values.
    static let context = CIContext(options: [.workingColorSpace: NSNull(), .outputColorSpace: NSNull(),
                                             .workingFormat: CIFormat.RGBAh])
    var hdrOut: Bool { source != .sdr }

    var isIdentity: Bool { look == .natural && !sky && source != .appleLog }

    /// Film texture: takes the edge off phone sharpening (a soft Gaussian mixed back in at 75%,
    /// not a blur) and adds a faint glow round highlights. Same recipe as the Android shader.
    static func filmTexture(_ img: CIImage) -> CIImage {
        let e = img.extent
        let s = Float(min(e.width, e.height) / 1080)
        let clamped = img.clampedToExtent()
        let blur = clamped.applyingGaussianBlur(sigma: Double(1.7 * s)).cropped(to: e)
        let mix = CIFilter.dissolveTransition()
        mix.inputImage = img; mix.targetImage = blur; mix.time = 0.75
        guard let soft = mix.outputImage else { return img }
        // Glow key: luma ramped from 0.70 to 1.0 of the signal.
        let key = CIFilter.colorMatrix()
        let l = CIVector(x: 0.2627 / 0.3, y: 0.6780 / 0.3, z: 0.0593 / 0.3, w: 0)
        key.inputImage = clamped; key.rVector = l; key.gVector = l; key.bVector = l
        key.aVector = CIVector(x: 0, y: 0, z: 0, w: 1); key.biasVector = CIVector(x: -0.7 / 0.3, y: -0.7 / 0.3, z: -0.7 / 0.3, w: 0)
        let clampKey = CIFilter.colorClamp()
        clampKey.inputImage = key.outputImage
        clampKey.minComponents = CIVector(x: 0, y: 0, z: 0, w: 1); clampKey.maxComponents = CIVector(x: 1, y: 1, z: 1, w: 1)
        let bright = CIFilter.multiplyCompositing()
        bright.inputImage = clampKey.outputImage; bright.backgroundImage = clamped
        guard let b = bright.outputImage else { return soft }
        let glow = CIFilter.colorMatrix()
        glow.inputImage = b.applyingGaussianBlur(sigma: Double(6 * s))
        glow.rVector = CIVector(x: 0.10, y: 0, z: 0, w: 0); glow.gVector = CIVector(x: 0, y: 0.10, z: 0, w: 0)
        glow.bVector = CIVector(x: 0, y: 0, z: 0.10, w: 0); glow.aVector = CIVector(x: 0, y: 0, z: 0, w: 0)
        let add = CIFilter.additionCompositing()
        add.inputImage = glow.outputImage; add.backgroundImage = soft
        return add.outputImage?.cropped(to: e) ?? soft
    }

    func videoComposition(for asset: AVAsset) async throws -> AVVideoComposition? {
        guard !isIdentity else { return nil }
        let cube = look.cubeData(from: source, hdrOut: hdrOut)
        let skyCube = sky ? look.cubeData(from: source, hdrOut: hdrOut, sky: true) : nil
        let comp = try await AVVideoComposition.videoComposition(with: asset) { request in
            let e = request.sourceImage.extent
            let src = look == .film ? LookRenderer.filmTexture(request.sourceImage) : request.sourceImage
            func graded(_ data: Data) -> CIImage {
                let f = CIFilter(name: "CIColorCube")!
                f.setValue(33, forKey: "inputCubeDimension")
                f.setValue(data, forKey: "inputCubeData")
                f.setValue(src, forKey: kCIInputImageKey)
                return f.outputImage?.cropped(to: e) ?? src
            }
            var out = graded(cube)
            if let skyCube {
                // Graduated sky: 75% strength (25% see-through) at the top, easing off to none near the bottom
                // (frames here are already upright; Core Image's y runs bottom to top).
                let ramp = CIFilter.smoothLinearGradient()
                ramp.point0 = CGPoint(x: e.midX, y: e.maxY - 0.88 * e.height)
                ramp.point1 = CGPoint(x: e.midX, y: e.maxY)
                ramp.color0 = CIColor(red: 0, green: 0, blue: 0)
                ramp.color1 = CIColor(red: 0.75, green: 0.75, blue: 0.75)
                let blend = CIFilter.blendWithMask()
                blend.inputImage = graded(skyCube)
                blend.backgroundImage = out
                blend.maskImage = ramp.outputImage?.cropped(to: e)
                out = blend.outputImage?.cropped(to: e) ?? out
            }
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
