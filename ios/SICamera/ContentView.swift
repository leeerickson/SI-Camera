import SwiftUI
import UniformTypeIdentifiers

struct ContentView: View {
    @EnvironmentObject var engine: CameraEngine
    @State private var showSettings = false
    @State private var focusPoint: CGPoint?
    @State private var focusLockedTap = false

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
        .onAppear { engine.start() }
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
                if engine.thermal == .serious || engine.thermal == .critical {
                    Chip(text: engine.thermal == .critical ? "TOO HOT" : "HOT", color: engine.thermal == .critical ? SI.error : SI.warn)
                }
                Spacer(minLength: 0)
            }
        }
        .padding(.horizontal, 14)
        .padding(.top, 8)
    }

    // MARK: Bottom

    private var bottomBar: some View {
        VStack(spacing: 14) {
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
                AudioMeter(levels: engine.audioLevels)
                    .frame(width: 60, height: 44)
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
                .frame(width: 60 + 30, alignment: .trailing)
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
