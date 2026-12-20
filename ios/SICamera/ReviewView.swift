import SwiftUI
import AVKit
import Photos

/// Plays a clip, trims it and applies a look. Trims are saved losslessly (the original frames
/// are copied, not re-encoded); a look is baked in as 10-bit HDR HEVC or ProRes 422 HQ.
struct ReviewView: View {
    @EnvironmentObject var engine: CameraEngine
    @Environment(\.dismiss) private var dismiss
    let clip: ClipRef

    @State private var asset: AVAsset?
    @State private var player = AVPlayer()
    @State private var duration: Double = 0
    @State private var start: Double = 0
    @State private var end: Double = 0
    @State private var look: Look = .natural
    @State private var sky = false
    @State private var source: SourceEncoding = .sdr
    @State private var isProRes = false
    @State private var busy: String?
    @State private var progress: Float = 0
    @State private var message: String?
    @State private var timeObs: Any?

    var body: some View {
        NavigationStack {
            VStack(spacing: 14) {
                if asset == nil {
                    Spacer()
                    ProgressView(message ?? "Opening clip…").tint(SI.cyan).foregroundStyle(SI.text)
                    Spacer()
                } else {
                    VideoPlayer(player: player)
                        .aspectRatio(16 / 9, contentMode: .fit)
                        .clipShape(RoundedRectangle(cornerRadius: 12))
                        .overlay(RoundedRectangle(cornerRadius: 12).stroke(SI.bezel, lineWidth: 1))

                    trimControls
                    lookPicker
                    Spacer(minLength: 0)
                    actions
                }
            }
            .padding(16)
            .background(SI.ground.ignoresSafeArea())
            .navigationTitle("Review")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() }.tint(SI.cyan) }
            }
            .overlay {
                if let busy {
                    VStack(spacing: 12) {
                        Text(busy).font(SI.title(16)).foregroundStyle(.white)
                        ProgressView(value: progress).tint(SI.gold).frame(width: 220)
                    }
                    .padding(24)
                    .background(SI.glass, in: RoundedRectangle(cornerRadius: 14))
                    .overlay(RoundedRectangle(cornerRadius: 14).stroke(SI.bezel))
                }
            }
        }
        .task { await load() }
        .onDisappear {
            player.pause()
            if let timeObs { player.removeTimeObserver(timeObs) }
        }
    }

    // MARK: Pieces

    private var trimControls: some View {
        VStack(spacing: 6) {
            RangeSlider(lower: $start, upper: $end, bounds: 0...max(duration, 0.01)) { t in
                player.seek(to: CMTime(seconds: t, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
            }
            .frame(height: 34)
            HStack {
                Text(fmt(start)).font(SI.mono(12)).foregroundStyle(SI.value)
                Spacer()
                Text("TRIM · \(fmt(end - start))").font(SI.title(12)).foregroundStyle(SI.label)
                Spacer()
                Text(fmt(end)).font(SI.mono(12)).foregroundStyle(SI.value)
            }
        }
    }

    private var gradeName: String { sky ? (look == .natural ? "Sky" : "\(look.name) + Sky") : "\(look.name) look" }

    private var lookPicker: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("LOOK  ·  \(source.label) clip").font(SI.title(12)).foregroundStyle(SI.cyan)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(Look.allCases) { l in
                        let on = l == look
                        Button {
                            look = l
                            Task { await applyLookToPlayer() }
                        } label: {
                            VStack(alignment: .leading, spacing: 3) {
                                Text(l.name).font(SI.title(14)).foregroundStyle(on ? SI.navyText : .white)
                                Text(l.blurb).font(.system(size: 11)).foregroundStyle(on ? SI.navyText.opacity(0.8) : SI.value)
                                    .lineLimit(2).multilineTextAlignment(.leading)
                            }
                            .frame(width: 150, height: 58, alignment: .topLeading)
                            .padding(10)
                            .background {
                                if on { RoundedRectangle(cornerRadius: 12).fill(SI.action) }
                                else { RoundedRectangle(cornerRadius: 12).fill(SI.control) }
                            }
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(on ? .clear : SI.bezel))
                        }
                        .buttonStyle(.plain)
                    }
                    // Sky filter: adds to any look.
                    Button {
                        sky.toggle()
                        Task { await applyLookToPlayer() }
                    } label: {
                        VStack(alignment: .leading, spacing: 3) {
                            Text(sky ? "Sky ✓" : "Sky").font(SI.title(14)).foregroundStyle(sky ? SI.navyText : .white)
                            Text("Tames bright skies, deeper blue. Adds to any look").font(.system(size: 11))
                                .foregroundStyle(sky ? SI.navyText.opacity(0.8) : SI.value)
                                .lineLimit(2).multilineTextAlignment(.leading)
                        }
                        .frame(width: 150, height: 58, alignment: .topLeading)
                        .padding(10)
                        .background {
                            if sky { RoundedRectangle(cornerRadius: 12).fill(SI.action) }
                            else { RoundedRectangle(cornerRadius: 12).fill(SI.control) }
                        }
                        .overlay(RoundedRectangle(cornerRadius: 12).stroke(sky ? .clear : SI.bezel))
                    }
                    .buttonStyle(.plain)
                }
            }
            if source == .appleLog {
                Text("Log clips play flat until a look converts them; Natural gives a clean HDR picture.")
                    .font(.system(size: 12)).foregroundStyle(SI.value)
            }
        }
    }

    private var actions: some View {
        VStack(spacing: 10) {
            if let message {
                Text(message).font(.system(size: 13)).foregroundStyle(SI.text).multilineTextAlignment(.center)
            }
            Button { Task { await saveTrim() } } label: {
                Text("SAVE TRIM (NO QUALITY LOSS)")
                    .font(SI.title(15)).foregroundStyle(SI.navyText)
                    .frame(maxWidth: .infinity).padding(.vertical, 13)
                    .background(SI.action, in: Capsule())
            }
            .disabled(busy != nil)
            Menu {
                Button("10-bit HDR HEVC (smaller)") { Task { await exportLook(proRes: false) } }
                Button("ProRes 422 HQ (largest, for editing)") { Task { await exportLook(proRes: true) } }
            } label: {
                Text(look == .natural && !sky && source != .appleLog ? "EXPORT A COPY" : "EXPORT WITH \(gradeName.uppercased())")
                    .font(SI.title(15)).foregroundStyle(.white)
                    .frame(maxWidth: .infinity).padding(.vertical, 13)
                    .background(SI.control, in: Capsule())
                    .overlay(Capsule().stroke(SI.bezel))
            }
            .disabled(busy != nil)
            Text("Trims copy the original frames exactly. A look needs a new encode: ProRes 422 HQ keeps it close to lossless.")
                .font(.system(size: 11)).foregroundStyle(SI.value).multilineTextAlignment(.center)
        }
    }

    // MARK: Loading

    private func load() async {
        guard let a = await loadAsset() else { return }
        let dur = (try? await a.load(.duration).seconds) ?? 0
        let track = try? await a.loadTracks(withMediaType: .video).first
        if let track {
            source = await SourceEncoding.of(track)
            if let d = try? await track.load(.formatDescriptions).first {
                let sub = CMFormatDescriptionGetMediaSubType(d)
                isProRes = [kCMVideoCodecType_AppleProRes422HQ, kCMVideoCodecType_AppleProRes422, kCMVideoCodecType_AppleProRes4444,
                            kCMVideoCodecType_AppleProRes422LT, kCMVideoCodecType_AppleProRes422Proxy].contains(sub)
            }
        }
        look = Look(rawValue: UserDefaults.standard.string(forKey: "look") ?? "") ?? .natural
        sky = UserDefaults.standard.bool(forKey: "sky")
        duration = dur; start = 0; end = dur
        asset = a
        player.replaceCurrentItem(with: AVPlayerItem(asset: a))
        await applyLookToPlayer()
        timeObs = player.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 10), queue: .main) { t in
            if t.seconds >= end - 0.02 { player.seek(to: CMTime(seconds: start, preferredTimescale: 600)) }
        }
        player.play()
    }

    private func loadAsset() async -> AVAsset? {
        if let path = clip.path {
            let url = URL(fileURLWithPath: path)
            guard FileManager.default.fileExists(atPath: path) else { message = "That clip has been moved or deleted."; return nil }
            return AVURLAsset(url: url)
        }
        guard let id = clip.photosID else { return nil }
        let status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        guard status == .authorized || status == .limited else {
            message = "Allow SI Camera to read Photos to review clips saved there."
            return nil
        }
        guard let ph = PHAsset.fetchAssets(withLocalIdentifiers: [id], options: nil).firstObject else {
            message = "That clip is no longer in Photos."
            return nil
        }
        return await withCheckedContinuation { cont in
            let o = PHVideoRequestOptions()
            o.version = .current
            o.deliveryMode = .highQualityFormat
            o.isNetworkAccessAllowed = true
            PHImageManager.default().requestAVAsset(forVideo: ph, options: o) { a, _, _ in cont.resume(returning: a) }
        }
    }

    private func applyLookToPlayer() async {
        guard let asset, let item = player.currentItem else { return }
        item.videoComposition = try? await LookRenderer(look: look, source: source, sky: sky).videoComposition(for: asset)
    }

    // MARK: Saving

    private var range: CMTimeRange {
        CMTimeRange(start: CMTime(seconds: start, preferredTimescale: 600), end: CMTime(seconds: end, preferredTimescale: 600))
    }

    private func outputURL(_ suffix: String) -> URL {
        let f = DateFormatter(); f.dateFormat = "yyyyMMdd_HHmmss"
        return FileManager.default.temporaryDirectory.appendingPathComponent("SI_\(f.string(from: Date()))_\(suffix).mov")
    }

    private func saveTrim() async {
        guard let asset else { return }
        await export(asset: asset, preset: AVAssetExportPresetPassthrough, composition: nil, suffix: "trim",
                     title: "Saving trim…", summary: clip.summary + " · TRIM")
    }

    private func exportLook(proRes: Bool) async {
        guard let asset else { return }
        let comp = try? await LookRenderer(look: look, source: source, sky: sky).videoComposition(for: asset)
        var preset = proRes ? AVAssetExportPresetAppleProRes422LPCM : AVAssetExportPresetHEVCHighestQuality
        let ok = await AVAssetExportSession.compatibility(ofExportPreset: preset, with: asset, outputFileType: .mov)
        if !ok { preset = AVAssetExportPresetHEVCHighestQuality }
        await export(asset: asset, preset: preset, composition: comp, suffix: look.rawValue + (sky ? "-sky" : ""),
                     title: "Exporting \(gradeName)…", summary: "\(gradeName.uppercased()) · \(proRes ? "PRORES HQ" : "HEVC 10-BIT")")
    }

    private func export(asset: AVAsset, preset: String, composition: AVVideoComposition?, suffix: String, title: String, summary: String) async {
        guard let session = AVAssetExportSession(asset: asset, presetName: preset) else {
            message = "This clip can't be exported with that setting."
            return
        }
        let url = outputURL(suffix)
        session.outputURL = url
        session.outputFileType = .mov
        session.timeRange = range
        session.videoComposition = composition
        session.shouldOptimizeForNetworkUse = false
        busy = title; progress = 0
        let timer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { _ in progress = session.progress }
        await withCheckedContinuation { cont in session.exportAsynchronously { cont.resume() } }
        timer.invalidate()
        busy = nil
        guard session.status == .completed else {
            message = "Export failed: \(session.error?.localizedDescription ?? "unknown error")"
            return
        }
        if engine.externalFolderName == nil && engine.choice.saveToPhotos {
            engine.saveToPhotos(url, summary: summary)
            message = "Saved to Photos."
        } else {
            let dest = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent(url.lastPathComponent)
            try? FileManager.default.moveItem(at: url, to: dest)
            engine.addClip(ClipRef(path: dest.path, summary: summary))
            message = "Saved in Files › SI Camera."
        }
    }

    private func fmt(_ t: Double) -> String {
        let s = max(t, 0)
        return String(format: "%d:%02d.%d", Int(s) / 60, Int(s) % 60, Int((s * 10).truncatingRemainder(dividingBy: 10)))
    }
}

/// Two-handle range slider for trimming.
struct RangeSlider: View {
    @Binding var lower: Double
    @Binding var upper: Double
    let bounds: ClosedRange<Double>
    var onScrub: (Double) -> Void

    var body: some View {
        GeometryReader { g in
            let w = g.size.width - 24
            let span = bounds.upperBound - bounds.lowerBound
            let x0 = CGFloat((lower - bounds.lowerBound) / span) * w
            let x1 = CGFloat((upper - bounds.lowerBound) / span) * w
            ZStack(alignment: .leading) {
                Capsule().fill(SI.glass).frame(height: 8).padding(.horizontal, 12)
                Capsule().fill(SI.action).frame(width: max(x1 - x0, 0), height: 8).offset(x: 12 + x0)
                handle.offset(x: x0)
                    .gesture(DragGesture(coordinateSpace: .named("range")).onChanged { d in
                        let t = bounds.lowerBound + Double(min(max(d.location.x - 12, 0), w) / w) * span
                        lower = min(t, upper - 0.1); onScrub(lower)
                    })
                handle.offset(x: x1)
                    .gesture(DragGesture(coordinateSpace: .named("range")).onChanged { d in
                        let t = bounds.lowerBound + Double(min(max(d.location.x - 12, 0), w) / w) * span
                        upper = max(t, lower + 0.1); onScrub(upper)
                    })
            }
            .frame(height: g.size.height)
            .coordinateSpace(name: "range")
        }
    }

    private var handle: some View {
        RoundedRectangle(cornerRadius: 5).fill(.white)
            .frame(width: 24, height: 32)
            .overlay(RoundedRectangle(cornerRadius: 1).fill(SI.navyText).frame(width: 3, height: 14))
            .shadow(color: .black.opacity(0.4), radius: 3)
    }
}
