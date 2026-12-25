import SwiftUI
import UniformTypeIdentifiers

struct ContentView: View {
    @EnvironmentObject var engine: CameraEngine
    @State private var showSettings = false
    @State private var focusPoint: CGPoint?
    @State private var focusLockedTap = false
    @State private var showClips = false
    @State private var reviewClip: ClipRef?
    @StateObject private var levelMonitor = LevelMonitor()
    @AppStorage("ovCenter") private var ovCenter = true
    @AppStorage("ovSafe") private var ovSafe = false
    @AppStorage("ovThirds") private var ovThirds = true
    @AppStorage("ovLevel") private var ovLevel = true
    @AppStorage("look") private var lookName = Look.natural.rawValue
    @AppStorage("sky") private var sky = false

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if engine.permissionDenied {
                permissionView
            } else {
                PreviewView(layer: engine.previewLayer) { point, lock in
                    engine.focus(at: point, lock: lock)
                    focusPoint = point
                    focusLockedTap = lock
                    DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { if focusPoint == point { focusPoint = nil } }
                }
                .ignoresSafeArea()

                if engine.setup.width == 0 { noCameraView }

                GeometryReader { g in
                    FramingOverlay(videoRect: videoRect(in: g.size, videoW: engine.setup.width, videoH: engine.setup.height),
                                   center: ovCenter, safe: ovSafe, thirds: ovThirds, level: ovLevel, roll: levelMonitor.roll)
                }
                .ignoresSafeArea()

                // Always-on exposure slider, right edge.
                HStack {
                    Spacer()
                    SISlider(axis: .vertical, value: Binding(get: { Double(engine.exposureValue) },
                                                             set: { engine.setExposureValue(Float($0)) }),
                             label: exposureLabel, onReset: { engine.setExposureValue(0.5) })
                        .frame(width: 34, height: 230)
                        .padding(.trailing, 10)
                        .disabled(engine.setup.width == 0)
                }

                if let p = focusPoint {
                    RoundedRectangle(cornerRadius: 6)
                        .stroke(focusLockedTap ? SI.gold : SI.cyan, lineWidth: 2)
                        .frame(width: 74, height: 74)
                        .position(p)
                        .allowsHitTesting(false)
                }

                VStack(spacing: 0) {
                    topBar
                    Spacer()
                    if let notice = engine.notice { toast(notice) }
                    bottomBar
                }
            }
        }
        .onAppear { engine.start(); levelMonitor.start() }
        .sheet(isPresented: $showClips) {
            ClipsView { c in showClips = false; DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { reviewClip = c } }
                .environmentObject(engine)
        }
        .fullScreenCover(item: $reviewClip) { c in ReviewView(clip: c).environmentObject(engine) }
        .sheet(isPresented: $showSettings) {
            SettingsView().environmentObject(engine)
        }
        .onChange(of: engine.notice) { _, new in
            guard new != nil else { return }
            DispatchQueue.main.asyncAfter(deadline: .now() + 4) { if engine.notice == new { engine.notice = nil } }
        }
    }

    // MARK: Top

    private var topBar: some View {
        VStack(spacing: 8) {
            HStack(spacing: 8) {
                Wordmark(size: 16)
                Spacer()
                if engine.isRecording, let start = engine.recordingStart {
                    TimelineView(.periodic(from: start, by: 1)) { ctx in
                        HStack(spacing: 6) {
                            Circle().fill(SI.live).frame(width: 9, height: 9)
                            Text(timecode(ctx.date.timeIntervalSince(start)))
                                .font(SI.mono(14))
                                .foregroundStyle(.white)
                        }
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .background(SI.live.opacity(0.25), in: Capsule())
                    }
                }
                Spacer()
                Button { showSettings = true } label: {
                    Image(systemName: "slider.horizontal.3")
                        .font(.system(size: 18, weight: .semibold))
                        .foregroundStyle(.white)
                        .frame(width: 42, height: 42)
                        .background(SI.control.opacity(0.85), in: Circle())
                        .overlay(Circle().stroke(SI.bezel, lineWidth: 1))
                }
                .disabled(engine.isRecording)
                .opacity(engine.isRecording ? 0.4 : 1)
                .accessibilityLabel("Quality settings")
            }
            HStack(spacing: 6) {
                Button { if !engine.isRecording { showSettings = true } } label: {
                    Chip(text: engine.setup.summary, color: SI.label)
                }
                if let mins = engine.minutesLeft {
                    Chip(text: minutesText(mins), color: mins < 5 ? SI.error : (mins < 20 ? SI.warn : SI.value))
                }
                if engine.focusLocked {
                    Button { engine.focus(at: CGPoint(x: engine.previewLayer.bounds.midX, y: engine.previewLayer.bounds.midY), lock: false) } label: {
                        Chip(text: "AE/AF LOCK", color: SI.gold)
                    }
                }
                if engine.isoNow > 0 {
                    Chip(text: readout, color: SI.value)
                }
                if engine.thermal == .serious || engine.thermal == .critical {
                    Chip(text: engine.thermal == .critical ? "TOO HOT" : "HOT", color: engine.thermal == .critical ? SI.error : SI.warn)
                }
                Spacer(minLength: 0)
            }
        }
        .padding(.horizontal, 14)
        .padding(.top, 8)
        .overlay(alignment: .bottomLeading) { quickMenus.offset(y: 44).padding(.leading, 14) }
    }

    private var quickMenus: some View {
        HStack(spacing: 6) {
            Menu {
                Picker("Exposure", selection: Binding(get: { engine.exposureMode }, set: { engine.setExposureMode($0) })) {
                    ForEach(ExposureMode.allCases) { Text($0.label).tag($0) }
                }
            } label: { Chip(text: "EXP \(engine.exposureMode.short)", color: SI.label) }
            Menu {
                Picker("White balance", selection: Binding(get: { engine.whiteBalance }, set: { engine.setWhiteBalance($0) })) {
                    ForEach(WhiteBalance.allCases.filter { $0 != .custom }) { Text($0.label).tag($0) }
                }
                Menu("Custom Kelvin") {
                    ForEach([2800, 3200, 4000, 4500, 5000, 5600, 6000, 6500, 7500, 9000], id: \.self) { k in
                        Button("\(k)K") { engine.setWhiteBalance(.custom, kelvin: Float(k)) }
                    }
                }
            } label: { Chip(text: "WB \(wbShort)", color: SI.label) }
            Menu {
                Picker("Look for review and export", selection: $lookName) {
                    ForEach(Look.allCases) { Text("\($0.name): \($0.blurb)").tag($0.rawValue) }
                }
                Toggle("Sky filter: tames bright skies", isOn: $sky)
            } label: {
                Chip(text: "LOOK " + (lookName == Look.natural.rawValue ? "OFF" : (Look(rawValue: lookName)?.name.uppercased() ?? "")) + (sky ? " +SKY" : ""), color: SI.gold)
            }
            Menu {
                Toggle("Centre mark", isOn: $ovCenter)
                Toggle("Rule of thirds", isOn: $ovThirds)
                Toggle("Safe areas", isOn: $ovSafe)
                Toggle("Level", isOn: $ovLevel)
            } label: { Chip(text: "GUIDES", color: SI.label) }
        }
        .disabled(engine.setup.width == 0)
    }

    private var wbShort: String {
        switch engine.whiteBalance {
        case .auto: return "AUTO"
        case .locked: return "LOCK"
        case .custom: return "\(Int(engine.customKelvin))K"
        default: return "\(Int(engine.whiteBalance.kelvin ?? 0))K"
        }
    }

    private var readout: String {
        let sh = engine.shutterNow > 0 ? "1/\(Int((1 / engine.shutterNow).rounded()))" : "—"
        let k = engine.kelvinNow > 0 ? " · \(Int((engine.kelvinNow / 50).rounded() * 50))K" : ""
        return "ISO \(Int(engine.isoNow)) · \(sh)\(k)"
    }

    private var exposureLabel: String {
        switch engine.exposureMode {
        case .auto:
            let ev = -3 + 6 * Double(engine.exposureValue)
            return String(format: "EV %@%.1f", ev >= 0 ? "+" : "", ev)
        case .nativeISO:
            return engine.shutterNow > 0 ? "1/\(Int((1 / engine.shutterNow).rounded()))" : "SHUTTER"
        case .shutter180:
            return "ISO \(Int(engine.isoNow))"
        }
    }

    private var zoomBinding: Binding<Double> {
        Binding(get: {
            let r = engine.zoomRange
            guard r.upperBound > r.lowerBound else { return 0 }
            return Double(log(engine.zoom / r.lowerBound) / log(r.upperBound / r.lowerBound))
        }, set: { t in
            let r = engine.zoomRange
            engine.setZoom(r.lowerBound * pow(r.upperBound / r.lowerBound, CGFloat(t)))
        })
    }

    // MARK: Bottom

    private var bottomBar: some View {
        VStack(spacing: 14) {
            if engine.zoomRange.upperBound > engine.zoomRange.lowerBound {
                SISlider(axis: .horizontal, value: zoomBinding, label: String(format: "%.1f×", engine.zoom),
                         onReset: { engine.setZoom(engine.zoomRange.lowerBound) })
                    .frame(width: 240, height: 30)
                    .padding(.top, 10)
            }
            if engine.lenses.count > 1 {
                HStack(spacing: 8) {
                    ForEach(engine.lenses) { lens in
                        let on = (engine.choice.lensID ?? engine.lenses.first(where: { $0.badge == "1×" })?.id) == lens.id
                        Button { engine.selectLens(lens.id) } label: {
                            Text(lens.badge)
                                .font(SI.title(13))
                                .foregroundStyle(on ? SI.navyText : .white)
                                .padding(.horizontal, 12).padding(.vertical, 8)
                                .background {
                                    if on { Capsule().fill(SI.action) } else { Capsule().fill(SI.control.opacity(0.85)) }
                                }
                                .overlay(Capsule().stroke(on ? .clear : SI.bezel, lineWidth: 1))
                        }
                        .disabled(engine.isRecording)
                        .accessibilityLabel(lens.name)
                    }
                }
            }
            HStack(alignment: .center) {
                Button { showClips = true } label: {
                    Image(systemName: "film.stack")
                        .font(.system(size: 18, weight: .semibold)).foregroundStyle(.white)
                        .frame(width: 46, height: 46)
                        .background(SI.control.opacity(0.85), in: RoundedRectangle(cornerRadius: 10))
                        .overlay(RoundedRectangle(cornerRadius: 10).stroke(SI.bezel, lineWidth: 1))
                        .overlay(alignment: .topTrailing) {
                            if !engine.clips.isEmpty {
                                Text("\(engine.clips.count)").font(SI.mono(10)).foregroundStyle(SI.navyText)
                                    .padding(.horizontal, 5).padding(.vertical, 1)
                                    .background(SI.gold, in: Capsule()).offset(x: 6, y: -6)
                            }
                        }
                }
                .disabled(engine.isRecording)
                .accessibilityLabel("Clips: review and trim")
                AudioMeter(levels: engine.audioLevels)
                    .frame(width: 40, height: 44)
                Spacer()
                recordButton
                Spacer()
                VStack(alignment: .trailing, spacing: 2) {
                    Text(engine.setup.codec.isProRes ? "PRORES" : (engine.setup.bitrateMbps > 0 ? "\(Int(engine.setup.bitrateMbps)) Mb/s" : "AUTO"))
                        .font(SI.mono(11)).foregroundStyle(SI.value)
                    Text(engine.externalFolderName.map { "→ \($0)" } ?? (engine.choice.saveToPhotos ? "→ PHOTOS" : "→ FILES"))
                        .font(SI.mono(11)).foregroundStyle(SI.value)
                        .lineLimit(1)
                }
                .frame(width: 96, alignment: .trailing)
            }
        }
        .padding(.horizontal, 18)
        .padding(.bottom, 18)
        .padding(.top, 14)
        .background(LinearGradient(colors: [.clear, SI.ground.opacity(0.85)], startPoint: .top, endPoint: .bottom).ignoresSafeArea())
    }

    private var recordButton: some View {
        Button { engine.toggleRecording() } label: {
            ZStack {
                Circle().stroke(SI.action, lineWidth: 5).frame(width: 78, height: 78)
                if engine.isRecording {
                    RoundedRectangle(cornerRadius: 8).fill(SI.live).frame(width: 30, height: 30)
                } else {
                    Circle().fill(SI.live).frame(width: 62, height: 62)
                }
            }
            .animation(.easeOut(duration: 0.15), value: engine.isRecording)
        }
        .disabled(engine.setup.width == 0)
        .accessibilityLabel(engine.isRecording ? "Stop recording" : "Record")
    }

    private func toast(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 14, weight: .medium))
            .foregroundStyle(SI.text)
            .padding(.horizontal, 14).padding(.vertical, 10)
            .background(SI.glass.opacity(0.92), in: RoundedRectangle(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).stroke(SI.bezel, lineWidth: 1))
            .padding(.bottom, 8)
            .onTapGesture { engine.notice = nil }
    }

    // MARK: Empty states

    private var noCameraView: some View {
        VStack(spacing: 12) {
            Image(systemName: "camera.aperture").font(.system(size: 44)).foregroundStyle(SI.accent)
            Text(engine.status ?? "Starting the camera…")
                .font(.system(size: 15)).foregroundStyle(SI.text).multilineTextAlignment(.center)
        }
        .padding(30)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(SI.ground)
        .ignoresSafeArea()
    }

    private var permissionView: some View {
        VStack(spacing: 16) {
            Wordmark(size: 26)
            Text("SI Camera needs the camera (and the microphone for sound). Turn them on in Settings.")
                .font(.system(size: 15)).foregroundStyle(SI.text).multilineTextAlignment(.center)
            Button {
                if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
            } label: {
                Text("OPEN SETTINGS").font(SI.title(15)).foregroundStyle(SI.navyText)
                    .padding(.horizontal, 26).padding(.vertical, 12)
                    .background(SI.action, in: Capsule())
            }
        }
        .padding(30)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(SI.ground)
        .ignoresSafeArea()
    }

    // MARK: Formatting

    private func timecode(_ t: TimeInterval) -> String {
        let s = Int(t)
        return String(format: "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    }

    private func minutesText(_ m: Double) -> String {
        m >= 600 ? "10h+ LEFT" : (m >= 60 ? String(format: "%.0fh %02.0fm LEFT", (m / 60).rounded(.down), m.truncatingRemainder(dividingBy: 60)) : "\(Int(m)) MIN LEFT")
    }
}

/// Peak-style meter bars, one per channel, from the movie output's audio levels (dBFS).
struct AudioMeter: View {
    let levels: [Float]
    var body: some View {
        HStack(alignment: .bottom, spacing: 4) {
            ForEach(Array((levels.isEmpty ? [-160] : levels).enumerated()), id: \.offset) { _, db in
                GeometryReader { g in
                    let norm = CGFloat(max(0, min(1, (db + 60) / 60)))
                    ZStack(alignment: .bottom) {
                        RoundedRectangle(cornerRadius: 3).fill(SI.glass.opacity(0.8))
                        RoundedRectangle(cornerRadius: 3)
                            .fill(db > -3 ? SI.error : (db > -12 ? SI.warn : SI.ok))
                            .frame(height: g.size.height * norm)
                    }
                }
                .frame(width: 8)
            }
            Image(systemName: levels.isEmpty ? "mic.slash" : "mic.fill")
                .font(.system(size: 12)).foregroundStyle(SI.value)
        }
        .accessibilityHidden(true)
    }
}
