import SwiftUI
import CoreMotion
import AVFoundation

/// Which framing guides are on. Kept thin and translucent so they don't fight the picture.
struct OverlaySettings {
    @AppStorage("ovCenter") var center = true
    @AppStorage("ovSafe") var safe = false
    @AppStorage("ovThirds") var thirds = true
    @AppStorage("ovLevel") var level = true
}

/// Reads the phone's tilt for the level guide.
final class LevelMonitor: ObservableObject {
    @Published var roll: Double = 0     // degrees, 0 = level
    private let motion = CMMotionManager()

    func start() {
        guard motion.isDeviceMotionAvailable, !motion.isDeviceMotionActive else { return }
        motion.deviceMotionUpdateInterval = 1.0 / 30
        motion.startDeviceMotionUpdates(to: .main) { [weak self] m, _ in
            guard let g = m?.gravity else { return }
            // Angle of the screen's horizontal axis against the horizon, whichever way the phone is held.
            let a = atan2(g.x, -g.y) * 180 / .pi
            var r = a.truncatingRemainder(dividingBy: 90)
            if r > 45 { r -= 90 } else if r < -45 { r += 90 }
            self?.roll = r
        }
    }
    func stop() { motion.stopDeviceMotionUpdates() }
}

struct FramingOverlay: View {
    let videoRect: CGRect
    let center: Bool
    let safe: Bool
    let thirds: Bool
    let level: Bool
    let roll: Double

    var body: some View {
        Canvas { ctx, _ in
            let r = videoRect
            let line = GraphicsContext.Shading.color(.white.opacity(0.32))
            let thin = StrokeStyle(lineWidth: 0.75)
            if thirds {
                var p = Path()
                for i in 1...2 {
                    let x = r.minX + r.width * CGFloat(i) / 3
                    let y = r.minY + r.height * CGFloat(i) / 3
                    p.move(to: CGPoint(x: x, y: r.minY)); p.addLine(to: CGPoint(x: x, y: r.maxY))
                    p.move(to: CGPoint(x: r.minX, y: y)); p.addLine(to: CGPoint(x: r.maxX, y: y))
                }
                ctx.stroke(p, with: line, style: thin)
            }
            if safe {
                // Action safe 93%, title safe 90% (SMPTE ST 2046-1 for HD/UHD).
                for (k, dash) in [(0.93, [CGFloat]()), (0.90, [4, 4])] {
                    let w = r.width * k, h = r.height * k
                    let rect = CGRect(x: r.midX - w / 2, y: r.midY - h / 2, width: w, height: h)
                    ctx.stroke(Path(rect), with: .color(.white.opacity(0.28)), style: StrokeStyle(lineWidth: 0.75, dash: dash))
                }
            }
            if center {
                var p = Path()
                let s: CGFloat = 9
                p.move(to: CGPoint(x: r.midX - s, y: r.midY)); p.addLine(to: CGPoint(x: r.midX + s, y: r.midY))
                p.move(to: CGPoint(x: r.midX, y: r.midY - s)); p.addLine(to: CGPoint(x: r.midX, y: r.midY + s))
                ctx.stroke(p, with: .color(.white.opacity(0.55)), style: StrokeStyle(lineWidth: 1))
            }
            if level {
                let isLevel = abs(roll) < 0.6
                let len = min(r.width, r.height) * 0.22
                let a = CGFloat(-roll * .pi / 180)
                var p = Path()
                let dx = cos(a) * len, dy = sin(a) * len
                p.move(to: CGPoint(x: r.midX - dx, y: r.midY - dy)); p.addLine(to: CGPoint(x: r.midX - dx * 0.25, y: r.midY - dy * 0.25))
                p.move(to: CGPoint(x: r.midX + dx * 0.25, y: r.midY + dy * 0.25)); p.addLine(to: CGPoint(x: r.midX + dx, y: r.midY + dy))
                ctx.stroke(p, with: .color(isLevel ? SI.ok.opacity(0.85) : SI.gold.opacity(0.6)), style: StrokeStyle(lineWidth: 1.5, lineCap: .round))
                if !isLevel {
                    // Fixed reference ticks show which way to turn.
                    var t = Path()
                    t.move(to: CGPoint(x: r.midX - len - 10, y: r.midY)); t.addLine(to: CGPoint(x: r.midX - len - 2, y: r.midY))
                    t.move(to: CGPoint(x: r.midX + len + 2, y: r.midY)); t.addLine(to: CGPoint(x: r.midX + len + 10, y: r.midY))
                    ctx.stroke(t, with: .color(.white.opacity(0.4)), style: StrokeStyle(lineWidth: 1.5, lineCap: .round))
                }
            }
        }
        .allowsHitTesting(false)
    }
}

/// Where the video sits inside the preview (letterboxed, aspect fit).
func videoRect(in size: CGSize, videoW: Int, videoH: Int) -> CGRect {
    guard videoW > 0, videoH > 0 else { return CGRect(origin: .zero, size: size) }
    let landscapeUI = size.width > size.height
    let vw = CGFloat(landscapeUI ? videoW : videoH), vh = CGFloat(landscapeUI ? videoH : videoW)
    return AVMakeRect(aspectRatio: CGSize(width: vw, height: vh), insideRect: CGRect(origin: .zero, size: size))
}

/// A thin always-on slider. Drag anywhere along it; double-tap resets.
struct SISlider: View {
    enum Axis { case vertical, horizontal }
    let axis: Axis
    @Binding var value: Double          // 0...1
    var label: String
    var onReset: (() -> Void)?

    var body: some View {
        GeometryReader { g in
            let len = axis == .vertical ? g.size.height : g.size.width
            let pos = CGFloat(value) * len
            ZStack(alignment: axis == .vertical ? .bottom : .leading) {
                Capsule().fill(SI.glass.opacity(0.55))
                    .overlay(Capsule().stroke(SI.bezel.opacity(0.7), lineWidth: 1))
                    .frame(width: axis == .vertical ? 6 : nil, height: axis == .vertical ? nil : 6)
                Capsule().fill(SI.action)
                    .frame(width: axis == .vertical ? 6 : pos, height: axis == .vertical ? pos : 6)
                Circle().fill(.white)
                    .frame(width: 20, height: 20)
                    .shadow(color: .black.opacity(0.4), radius: 3)
                    .offset(x: axis == .vertical ? 0 : pos - 10, y: axis == .vertical ? -(pos - 10) : 0)
            }
            .frame(width: g.size.width, height: g.size.height, alignment: axis == .vertical ? .bottom : .leading)
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0).onChanged { d in
                let t = axis == .vertical ? 1 - d.location.y / len : d.location.x / len
                value = Double(min(max(t, 0), 1))
            })
            .onTapGesture(count: 2) { onReset?() }
            .overlay(alignment: axis == .vertical ? .top : .trailing) {
                Text(label)
                    .font(SI.mono(11)).foregroundStyle(.white)
                    .padding(.horizontal, 6).padding(.vertical, 3)
                    .background(SI.glass.opacity(0.75), in: Capsule())
                    .fixedSize()
                    .offset(x: axis == .vertical ? 0 : 0, y: axis == .vertical ? -26 : -24)
                    .allowsHitTesting(false)
            }
        }
        .accessibilityElement()
        .accessibilityLabel(label)
        .accessibilityValue("\(Int(value * 100)) percent")
        .accessibilityAdjustableAction { dir in
            value = min(max(value + (dir == .increment ? 0.05 : -0.05), 0), 1)
        }
    }
}
