import AVFoundation
import Photos
import UIKit
import Combine

struct LensInfo: Identifiable, Equatable {
    let id: String
    let name: String
    let badge: String
    let isFront: Bool
}

/// Owns the capture session. Picks the highest-quality format the phone offers for the chosen
/// lens and records it with AVCaptureMovieFileOutput (the only output that can write ProRes RAW,
/// ProRes 422 HQ, Apple Log and Dolby Vision HDR at the camera's full data rate).
final class CameraEngine: NSObject, ObservableObject {
    // MARK: Published state (main thread)
    @Published var lenses: [LensInfo] = []
    @Published var setup = ActiveSetup()
    @Published var choice = CaptureChoice.load()
    @Published var isRecording = false
    @Published var recordingStart: Date?
    @Published var status: String?
    @Published var notice: String?
    @Published var audioLevels: [Float] = []
    @Published var thermal: ProcessInfo.ThermalState = .nominal
    @Published var minutesLeft: Double?
    @Published var permissionDenied = false
    @Published var focusLocked = false
    @Published var externalFolderName: String?
    @Published var savedCount = 0
    @Published var clips: [ClipRef] = ClipRef.load()

    // Live controls: on-screen sliders and the exposure / white balance modes.
    @Published var zoom: CGFloat = 1
    @Published var zoomRange: ClosedRange<CGFloat> = 1...1
    @Published var exposureMode: ExposureMode = ExposureMode(rawValue: UserDefaults.standard.string(forKey: "exposureMode") ?? "") ?? .auto
    @Published var exposureValue: Float = 0.5
    @Published var whiteBalance: WhiteBalance = WhiteBalance(rawValue: UserDefaults.standard.string(forKey: "whiteBalance") ?? "") ?? .auto
    @Published var customKelvin: Float = Float(UserDefaults.standard.integer(forKey: "customKelvin")).nonZero ?? 5600
    @Published var isoNow: Float = 0
    @Published var shutterNow: Double = 0
    @Published var kelvinNow: Float = 0
    @Published var nativeISO: Float = 0

    // Options for the settings sheet, for the current lens.
    @Published var resolutionOptions: [CaptureChoice.Resolution] = []
    @Published var fpsOptions: [Double] = []
    @Published var codecOptions: [VideoCodec] = []
    @Published var colorOptions: [ColorMode] = []
    @Published var capabilityLines: [String] = []

    let session = AVCaptureSession()
    lazy var previewLayer: AVCaptureVideoPreviewLayer = {
        let l = AVCaptureVideoPreviewLayer(session: session)
        l.videoGravity = .resizeAspect
        return l
    }()

    private let queue = DispatchQueue(label: "si.camera.session")
    private let movieOutput = AVCaptureMovieFileOutput()
    private var videoInput: AVCaptureDeviceInput?
    private var audioInput: AVCaptureDeviceInput?
    private var devices: [String: AVCaptureDevice] = [:]
    private var rotation: AVCaptureDevice.RotationCoordinator?
    private var rotationObs: NSKeyValueObservation?
    private var meterTimer: Timer?
    private var configured = false
    private var currentURL: URL?
    private var deviceObs: [NSKeyValueObservation] = []
    private var externalURL: URL?

    private let standardRates: [Double] = [240, 120, 100, 60, 50, 48, 30, 25, 24]

    override init() {
        super.init()
        thermal = ProcessInfo.processInfo.thermalState
        NotificationCenter.default.addObserver(forName: ProcessInfo.thermalStateDidChangeNotification, object: nil, queue: .main) { [weak self] _ in
            self?.thermal = ProcessInfo.processInfo.thermalState
        }
        NotificationCenter.default.addObserver(forName: AVCaptureSession.runtimeErrorNotification, object: session, queue: nil) { [weak self] n in
            let err = n.userInfo?[AVCaptureSessionErrorKey] as? Error
            self?.post(status: "Camera error: \(err?.localizedDescription ?? "unknown"). Restarting.")
            self?.queue.async { self?.session.startRunning() }
        }
        restoreExternalFolder()
    }

    // MARK: Start-up

    func start() {
        Task {
            let video = await AVCaptureDevice.requestAccess(for: .video)
            _ = await AVCaptureDevice.requestAccess(for: .audio)
            guard video else {
                await MainActor.run { self.permissionDenied = true }
                return
            }
            queue.async { self.configureSession() }
        }
    }

    private func configureSession() {
        if !configured {
            discoverLenses()
            session.beginConfiguration()
            session.sessionPreset = .inputPriority
            session.automaticallyConfiguresCaptureDeviceForWideColor = false
            if session.canAddOutput(movieOutput) { session.addOutput(movieOutput) }
            addAudioInput()
            session.commitConfiguration()
            configured = true
        }
        apply(choice: readChoice())
        if !session.isRunning { session.startRunning() }
        DispatchQueue.main.async { self.startMeters() }
    }

    private func readChoice() -> CaptureChoice {
        var c = CaptureChoice()
        DispatchQueue.main.sync { c = self.choice }
        return c
    }

    private func discoverLenses() {
        let types: [AVCaptureDevice.DeviceType] = [.builtInUltraWideCamera, .builtInWideAngleCamera, .builtInTelephotoCamera]
        let found = AVCaptureDevice.DiscoverySession(deviceTypes: types, mediaType: .video, position: .unspecified).devices
        // Back lenses widest first, then the front camera.
        func rank(_ d: AVCaptureDevice) -> Int {
            let p = d.position == .front ? 10 : 0
            switch d.deviceType {
            case .builtInUltraWideCamera: return p + 0
            case .builtInWideAngleCamera: return p + 1
            default: return p + 2
            }
        }
        let sorted = found.sorted { rank($0) < rank($1) }
        var infos: [LensInfo] = []
        for d in sorted {
            devices[d.uniqueID] = d
            let badge: String
            if d.position == .front { badge = "SELFIE" }
            else if d.deviceType == .builtInUltraWideCamera { badge = "0.5×" }
            else if d.deviceType == .builtInWideAngleCamera { badge = "1×" }
            else { badge = "TELE" }
            infos.append(LensInfo(id: d.uniqueID, name: d.localizedName, badge: badge, isFront: d.position == .front))
        }
        DispatchQueue.main.async { self.lenses = infos }
    }

    private func addAudioInput() {
        guard let mic = AVCaptureDevice.default(for: .audio),
              let input = try? AVCaptureDeviceInput(device: mic),
              session.canAddInput(input) else { return }
        session.addInput(input)
        // Stereo from the phone's built-in mics where the hardware has it.
        if #available(iOS 18.0, *), input.isMultichannelAudioModeSupported(.stereo) {
            input.multichannelAudioMode = .stereo
        }
        audioInput = input
    }

    // MARK: Choosing the format

    /// Re-applies the user's choice (call after changing `choice`).
    func applyChoice() {
        choice.save()
        let c = choice
        queue.async { self.apply(choice: c) }
    }

    func selectLens(_ id: String) {
        guard !isRecording else { return }
        choice.lensID = id
        // A resolution/frame rate picked for one lens may not exist on another.
        choice.resolution = nil
        choice.fps = nil
        applyChoice()
    }

    func resetToMax() {
        let lens = choice.lensID
        let keep = (choice.saveToPhotos, choice.audio)
        choice = CaptureChoice()
        choice.lensID = lens
        choice.saveToPhotos = keep.0
        choice.audio = keep.1
        applyChoice()
    }

    private func defaultDevice() -> AVCaptureDevice? {
        AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back)
            ?? devices.values.first
    }

    private func colorPreference(_ c: CaptureChoice) -> [ColorMode] {
        if let color = c.color { return [color, .hdrHLG, .p3, .sRGB] }
        return c.preferLog ? [.appleLog2, .appleLog, .hdrHLG, .p3, .sRGB] : [.hdrHLG, .p3, .sRGB]
    }

    /// How well a format's pixel layout suits a codec (higher is better, 0 = unusable).
    private func pixelScore(_ f: FormatInfo, codec: VideoCodec) -> Int {
        switch codec {
        case .proResRAW: return f.isRAW ? 3 : 0
        case .proRes422HQ, .proRes422:
            if f.isRAW { return 0 }
            return f.is422_10bit ? 3 : (f.is420_10bit ? 2 : 1)
        case .hevc:
            if f.isRAW { return 0 }
            return f.is420_10bit ? 3 : (f.is422_10bit ? 2 : 1)
        case .h264:
            if f.isRAW { return 0 }
            return f.isTenBit ? 0 : 3
        }
    }

    private struct Plan {
        let device: AVCaptureDevice
        let info: FormatInfo
        let fps: Double
        let color: ColorMode
        let codec: VideoCodec
        let all: [FormatInfo]
    }

    private func plan(for c: CaptureChoice, codec: VideoCodec) -> Plan? {
        guard let device = c.lensID.flatMap({ devices[$0] }) ?? defaultDevice() else { return nil }
        let all = device.formats.map(FormatInfo.init)
        var cands = all.filter { c.openGate ? ($0.isWidescreen || $0.isFourThree) : $0.isWidescreen }
        if cands.isEmpty { cands = all }
        cands = cands.filter { pixelScore($0, codec: codec) > 0 }
        guard !cands.isEmpty else { return nil }

        // 1. Resolution: the one asked for, or the most pixels.
        let res: CaptureChoice.Resolution
        if let r = c.resolution, cands.contains(where: { $0.width == r.width && $0.height == r.height }) {
            res = r
        } else {
            let best = cands.max { a, b in
                a.pixels != b.pixels ? a.pixels < b.pixels : a.maxFPS < b.maxFPS
            }!
            res = .init(width: best.width, height: best.height)
        }
        let atRes = cands.filter { $0.width == res.width && $0.height == res.height }

        // 2. Colour: the first in preference order that a format at this resolution has.
        var color: ColorMode = .sRGB
        var colorCands = atRes
        for mode in colorPreference(c) {
            let m = atRes.filter { $0.colorModes.contains(mode) }
            if !m.isEmpty { color = mode; colorCands = m; break }
        }

        // 3. Frame rate: the one asked for, or the highest standard rate up to 60.
        let rates = standardRates.filter { r in colorCands.contains { $0.supports(fps: r) } }
        let fps: Double
        if let want = c.fps, rates.contains(want) { fps = want }
        else { fps = rates.first(where: { $0 <= 60 }) ?? rates.first ?? 30 }
        let fpsCands = colorCands.filter { $0.supports(fps: fps) }

        // 4. Pixel layout that suits the codec, unbinned (full sensor readout) first.
        let pickFrom = fpsCands.isEmpty ? colorCands : fpsCands
        let info = pickFrom.max { a, b in
            let sa = pixelScore(a, codec: codec), sb = pixelScore(b, codec: codec)
            if sa != sb { return sa < sb }
            if a.format.isVideoBinned != b.format.isVideoBinned { return a.format.isVideoBinned }
            return a.maxFPS > b.maxFPS   // prefer a mode that isn't a high-speed variant
        }!
        return Plan(device: device, info: info, fps: fps, color: color, codec: codec, all: all)
    }

    private func apply(choice c: CaptureChoice) {
        guard configured else { return }
        // Codec we aim for before knowing what the movie output allows on this format.
        var wanted: VideoCodec = c.codec ?? (c.allowRAW ? .proResRAW : .proRes422HQ)
        if wanted == .proResRAW && !c.allowRAW && c.codec == nil { wanted = .proRes422HQ }

        guard var p = self.plan(for: c, codec: wanted) ?? self.plan(for: c, codec: .hevc) else {
            post(status: "No camera found on this device.")
            DispatchQueue.main.async { self.setup = ActiveSetup() }
            return
        }
        configure(p)

        // The movie output only lists ProRes when the active format and phone allow it.
        let available = movieOutput.availableVideoCodecTypes
        var codec = p.codec
        if !available.contains(codec.avType) {
            let fallback: [VideoCodec] = [.proRes422HQ, .proRes422, .hevc, .h264]
            codec = fallback.first { available.contains($0.avType) } ?? .h264
            if c.codec != nil && c.codec != codec {
                post(notice: "\(c.codec!.label) isn't available at this setting, using \(codec.label).")
            }
            if codec != p.codec, let again = self.plan(for: c, codec: codec) {
                p = again
                configure(p)
                if !movieOutput.availableVideoCodecTypes.contains(codec.avType) { codec = .hevc }
            }
        }
        setOutputs(p, codec: codec, choice: c)
        publishOptions(p, codec: codec, choice: c)
    }

    private func configure(_ p: Plan) {
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        if videoInput?.device != p.device {
            if let old = videoInput { session.removeInput(old) }
            guard let input = try? AVCaptureDeviceInput(device: p.device), session.canAddInput(input) else {
                post(status: "Couldn't open \(p.device.localizedName).")
                return
            }
            session.addInput(input)
            videoInput = input
            observe(p.device)
            DispatchQueue.main.async { self.setupRotation(for: p.device) }
        }
        do {
            try p.device.lockForConfiguration()
            p.device.activeFormat = p.info.format
            if let space = p.info.format.supportedColorSpaces.first(where: { p.color.matches($0) }) {
                p.device.activeColorSpace = space
            }
            let duration = CMTime(value: 1000, timescale: CMTimeScale((p.fps * 1000).rounded()))
            p.device.activeVideoMinFrameDuration = duration
            p.device.activeVideoMaxFrameDuration = duration
            if p.device.isFocusModeSupported(.continuousAutoFocus) { p.device.focusMode = .continuousAutoFocus }
            if p.device.isExposureModeSupported(.continuousAutoExposure) { p.device.exposureMode = .continuousAutoExposure }
            p.device.videoZoomFactor = max(1, p.device.minAvailableVideoZoomFactor)
            let zr = max(1, p.device.minAvailableVideoZoomFactor)...max(1, min(p.device.maxAvailableVideoZoomFactor, 10))
            let native = p.info.format.minISO
            p.device.unlockForConfiguration()
            DispatchQueue.main.async {
                self.zoomRange = zr
                self.zoom = zr.lowerBound
                self.nativeISO = native
                self.applyExposure()
                self.applyWhiteBalance()
            }
            DispatchQueue.main.async { self.focusLocked = false }
        } catch {
            post(status: "Couldn't configure the camera: \(error.localizedDescription)")
        }
    }

    private func stabilizationMode(_ s: Stabilization, format: AVCaptureDevice.Format) -> AVCaptureVideoStabilizationMode {
        switch s {
        case .off: return .off
        case .standard: return format.isVideoStabilizationModeSupported(.standard) ? .standard : .off
        case .cinematic:
            if #available(iOS 18.0, *), format.isVideoStabilizationModeSupported(.cinematicExtendedEnhanced) { return .cinematicExtendedEnhanced }
            if format.isVideoStabilizationModeSupported(.cinematicExtended) { return .cinematicExtended }
            if format.isVideoStabilizationModeSupported(.cinematic) { return .cinematic }
            return format.isVideoStabilizationModeSupported(.standard) ? .standard : .off
        }
    }

    private func setOutputs(_ p: Plan, codec: VideoCodec, choice c: CaptureChoice) {
        var bitrate = 0.0
        var stabName = "Off"
        var audioName = "—"
        if let conn = movieOutput.connection(with: .video) {
            var settings: [String: Any] = [AVVideoCodecKey: codec.avType]
            let keys = movieOutput.supportedOutputSettingsKeys(for: conn)
            if codec.takesBitrate && keys.contains(AVVideoCompressionPropertiesKey) {
                let bps = targetBitrate(width: p.info.width, height: p.info.height, fps: p.fps, codec: codec)
                settings[AVVideoCompressionPropertiesKey] = [AVVideoAverageBitRateKey: bps]
                bitrate = Double(bps) / 1_000_000
            }
            var err = SIObjC.catchException { self.movieOutput.setOutputSettings(settings, for: conn) }
            if err != nil, settings[AVVideoCompressionPropertiesKey] != nil {
                // Some phones refuse a custom bitrate: keep the codec, use Apple's rate.
                settings.removeValue(forKey: AVVideoCompressionPropertiesKey)
                bitrate = 0
                err = SIObjC.catchException { self.movieOutput.setOutputSettings(settings, for: conn) }
            }
            if let err { post(notice: "Video settings refused (\(err)); using the camera's defaults.") }

            if conn.isVideoStabilizationSupported {
                let mode = stabilizationMode(c.stabilization, format: p.info.format)
                conn.preferredVideoStabilizationMode = mode
                switch mode {
                case .off: stabName = "Off"
                case .standard: stabName = "Standard"
                case .cinematic: stabName = "Cinematic"
                case .cinematicExtended: stabName = "Cinematic extended"
                default:
                    stabName = "Auto"
                    if #available(iOS 18.0, *), mode == .cinematicExtendedEnhanced { stabName = "Cinematic extended enhanced" }
                }
            }
            if conn.isVideoMirroringSupported {
                conn.automaticallyAdjustsVideoMirroring = false
                conn.isVideoMirrored = false   // record what the lens sees, like a real camera
            }
        }
        if let aconn = movieOutput.connection(with: .audio) {
            var channels = 1
            if #available(iOS 18.0, *), audioInput?.multichannelAudioMode == .stereo { channels = 2 }
            let keys = movieOutput.supportedOutputSettingsKeys(for: aconn)
            var settings: [String: Any]
            if c.audio == .pcm24 {
                settings = [AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 48_000, AVNumberOfChannelsKey: channels,
                            AVLinearPCMBitDepthKey: 24, AVLinearPCMIsFloatKey: false, AVLinearPCMIsBigEndianKey: false,
                            AVLinearPCMIsNonInterleaved: false]
                audioName = "PCM 24-bit 48 kHz \(channels == 2 ? "stereo" : "mono")"
            } else {
                settings = [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 48_000, AVNumberOfChannelsKey: channels,
                            AVEncoderBitRateKey: channels == 2 ? 320_000 : 192_000]
                audioName = "AAC \(channels == 2 ? "320" : "192") kbps \(channels == 2 ? "stereo" : "mono")"
            }
            settings = settings.filter { keys.contains($0.key) }
            if !settings.isEmpty, let err = SIObjC.catchException({ self.movieOutput.setOutputSettings(settings, for: aconn) }) {
                _ = SIObjC.catchException { self.movieOutput.setOutputSettings(nil, for: aconn) }
                audioName = "AAC (phone default)"
                post(notice: "Audio settings refused (\(err)); using AAC.")
            }
        }

        var mbps = codec.isProRes ? proResMbps(width: p.info.width, height: p.info.height, fps: p.fps, codec: codec) : bitrate
        if mbps == 0 { mbps = Double(targetBitrate(width: p.info.width, height: p.info.height, fps: p.fps, codec: codec)) / 3_000_000 }
        let audioMbps = c.audio == .pcm24 ? 2.3 : 0.32
        let s = ActiveSetup(lensName: p.device.localizedName, width: p.info.width, height: p.info.height, fps: p.fps,
                            codec: codec, color: p.color, tenBit: p.info.isTenBit, bitrateMbps: bitrate,
                            stabilization: stabName, audio: audioName,
                            megabytesPerMinute: (mbps + audioMbps) * 60 / 8)
        DispatchQueue.main.async {
            self.setup = s
            self.refreshStorage()
        }
    }

    private func publishOptions(_ p: Plan, codec: VideoCodec, choice c: CaptureChoice) {
        let videoish = p.all.filter { !$0.isRAW || c.allowRAW || codec == .proResRAW }
        let shape = videoish.filter { c.openGate ? ($0.isWidescreen || $0.isFourThree) : $0.isWidescreen }
        let resSet = Set(shape.filter { pixelScore($0, codec: codec) > 0 }.map { CaptureChoice.Resolution(width: $0.width, height: $0.height) })
        let resolutions = resSet.sorted { $0.width * $0.height > $1.width * $1.height }
        let atRes = p.all.filter { $0.width == p.info.width && $0.height == p.info.height }
        let rates = standardRates.filter { r in atRes.contains { $0.colorModes.contains(p.color) && $0.supports(fps: r) } }
        let colors = ColorMode.allCases.filter { m in atRes.contains { $0.colorModes.contains(m) } }
        let codecs = VideoCodec.allCases.filter { movieOutput.availableVideoCodecTypes.contains($0.avType) || $0 == .proResRAW && p.all.contains(where: \.isRAW) }

        // A plain-language summary of what this lens can do at its best.
        var lines: [String] = []
        if let top = p.all.filter({ !$0.isRAW }).max(by: { $0.pixels < $1.pixels }) {
            lines.append("Largest video frame: \(top.width)×\(top.height)")
        }
        if let fastest = p.all.filter({ $0.width >= 3840 }).map(\.maxFPS).max() {
            lines.append("Fastest 4K: \(Int(fastest)) fps")
        }
        if let fastestAny = p.all.map(\.maxFPS).max() {
            lines.append("Fastest frame rate: \(Int(fastestAny)) fps (slow motion)")
        }
        let spaces = Set(p.all.flatMap(\.colorModes))
        if spaces.contains(.appleLog2) { lines.append("Apple Log 2") } else if spaces.contains(.appleLog) { lines.append("Apple Log") }
        if spaces.contains(.hdrHLG) { lines.append("10-bit HDR (HLG / Dolby Vision)") }
        if p.all.contains(where: \.isRAW) { lines.append("ProRes RAW (12-bit Bayer)") }
        if movieOutput.availableVideoCodecTypes.contains(.proRes422HQ) { lines.append("ProRes 422 HQ") }

        DispatchQueue.main.async {
            self.resolutionOptions = resolutions
            self.fpsOptions = rates
            self.colorOptions = colors
            self.codecOptions = codecs
            self.capabilityLines = lines
        }
    }

    // MARK: Rotation

    private func setupRotation(for device: AVCaptureDevice) {
        rotationObs = nil
        let coord = AVCaptureDevice.RotationCoordinator(device: device, previewLayer: previewLayer)
        rotation = coord
        previewLayer.connection?.videoRotationAngle = coord.videoRotationAngleForHorizonLevelPreview
        rotationObs = coord.observe(\.videoRotationAngleForHorizonLevelPreview, options: [.new]) { [weak self] c, _ in
            DispatchQueue.main.async {
                self?.previewLayer.connection?.videoRotationAngle = c.videoRotationAngleForHorizonLevelPreview
            }
        }
    }

    // MARK: Recording

    func toggleRecording() {
        if isRecording { stopRecording() } else { startRecording() }
    }

    private func newFileURL() -> URL {
        let f = DateFormatter()
        f.dateFormat = "yyyyMMdd_HHmmss"
        let name = "SI_\(f.string(from: Date())).mov"
        if let ext = externalURL { return ext.appendingPathComponent(name) }
        return documentsURL().appendingPathComponent(name)
    }

    private func startRecording() {
        guard setup.width > 0, !movieOutput.isRecording else { return }
        let angle = rotation?.videoRotationAngleForHorizonLevelCapture ?? 90
        let url = newFileURL()
        if externalURL != nil { _ = externalURL?.startAccessingSecurityScopedResource() }
        UIApplication.shared.isIdleTimerDisabled = true
        isRecording = true
        recordingStart = Date()
        queue.async {
            if let conn = self.movieOutput.connection(with: .video), conn.isVideoRotationAngleSupported(angle) {
                conn.videoRotationAngle = angle
            }
            self.currentURL = url
            self.movieOutput.startRecording(to: url, recordingDelegate: self)
        }
    }

    private func stopRecording() {
        queue.async { self.movieOutput.stopRecording() }
    }

    // MARK: Focus and exposure

    func focus(at layerPoint: CGPoint, lock: Bool) {
        let p = previewLayer.captureDevicePointConverted(fromLayerPoint: layerPoint)
        queue.async {
            guard let d = self.videoInput?.device, (try? d.lockForConfiguration()) != nil else { return }
            if d.isFocusPointOfInterestSupported { d.focusPointOfInterest = p }
            if d.isExposurePointOfInterestSupported { d.exposurePointOfInterest = p }
            if lock {
                if d.isFocusModeSupported(.autoFocus) { d.focusMode = .autoFocus }
                if d.isExposureModeSupported(.autoExpose) { d.exposureMode = .autoExpose }
                // Lock once the one-shot focus/exposure has settled.
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) {
                    self.queue.async {
                        guard (try? d.lockForConfiguration()) != nil else { return }
                        if d.isFocusModeSupported(.locked) { d.focusMode = .locked }
                        if d.isExposureModeSupported(.locked) { d.exposureMode = .locked }
                        if d.isWhiteBalanceModeSupported(.locked) { d.whiteBalanceMode = .locked }
                        d.unlockForConfiguration()
                    }
                }
            } else {
                if d.isFocusModeSupported(.continuousAutoFocus) { d.focusMode = .continuousAutoFocus }
                if d.isExposureModeSupported(.continuousAutoExposure) { d.exposureMode = .continuousAutoExposure }
                if d.isWhiteBalanceModeSupported(.continuousAutoWhiteBalance) { d.whiteBalanceMode = .continuousAutoWhiteBalance }
            }
            d.unlockForConfiguration()
            DispatchQueue.main.async { self.focusLocked = lock }
        }
    }

    // MARK: Meters, storage

    private func startMeters() {
        meterTimer?.invalidate()
        meterTimer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in
            guard let self else { return }
            let chans = self.movieOutput.connection(with: .audio)?.audioChannels ?? []
            self.audioLevels = chans.map(\.averagePowerLevel)
        }
        Timer.scheduledTimer(withTimeInterval: 10, repeats: true) { [weak self] _ in self?.refreshStorage() }
    }

    func refreshStorage() {
        let url = externalURL ?? documentsURL()
        var bytes: Double?
        if externalURL != nil {
            _ = url.startAccessingSecurityScopedResource()
            if let v = try? url.resourceValues(forKeys: [.volumeAvailableCapacityKey]).volumeAvailableCapacity { bytes = Double(v) }
        } else if let v = try? url.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage {
            bytes = Double(v)
        }
        guard let bytes, setup.megabytesPerMinute > 0 else { minutesLeft = nil; return }
        minutesLeft = bytes / 1_000_000 / setup.megabytesPerMinute
    }

    private func documentsURL() -> URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
    }

    // MARK: External drive / Files folder

    func setExternalFolder(_ url: URL?) {
        guard let url else {
            externalURL = nil
            externalFolderName = nil
            UserDefaults.standard.removeObject(forKey: "externalBookmark")
            refreshStorage()
            return
        }
        guard url.startAccessingSecurityScopedResource() else {
            notice = "Couldn't open that folder."
            return
        }
        defer { url.stopAccessingSecurityScopedResource() }
        if let data = try? url.bookmarkData(options: [], includingResourceValuesForKeys: nil, relativeTo: nil) {
            UserDefaults.standard.set(data, forKey: "externalBookmark")
        }
        externalURL = url
        externalFolderName = url.lastPathComponent
        refreshStorage()
    }

    private func restoreExternalFolder() {
        guard let data = UserDefaults.standard.data(forKey: "externalBookmark") else { return }
        var stale = false
        if let url = try? URL(resolvingBookmarkData: data, options: [], relativeTo: nil, bookmarkDataIsStale: &stale) {
            externalURL = url
            externalFolderName = url.lastPathComponent
        }
    }

    // MARK: Helpers

    private func post(status: String) { DispatchQueue.main.async { self.status = status } }
    private func post(notice: String) { DispatchQueue.main.async { self.notice = notice } }

    /// Saves a finished file to Photos (moving it, so there's no second copy) and lists it in clips.
    func saveToPhotos(_ url: URL, summary: String? = nil) {
        let summary = summary ?? setupSummaryForClip()
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { auth in
            guard auth == .authorized || auth == .limited else {
                self.addClip(ClipRef(path: url.path, summary: summary))
                self.post(notice: "Saved in Files › SI Camera (Photos access is off).")
                return
            }
            var placeholder: String?
            PHPhotoLibrary.shared().performChanges({
                let req = PHAssetCreationRequest.forAsset()
                placeholder = req.placeholderForCreatedAsset?.localIdentifier
                let opts = PHAssetResourceCreationOptions()
                opts.shouldMoveFile = true   // no second copy of a multi-gigabyte ProRes file
                req.addResource(with: .video, fileURL: url, options: opts)
            }) { ok, err in
                if ok {
                    self.post(notice: "Saved to Photos.")
                    if let id = placeholder { self.addClip(ClipRef(photosID: id, summary: summary)) }
                } else {
                    self.addClip(ClipRef(path: url.path, summary: summary))
                    self.post(notice: "Kept in Files › SI Camera (Photos said: \(err?.localizedDescription ?? "no")).")
                }
                DispatchQueue.main.async { self.refreshStorage() }
            }
        }
    }
}

extension CameraEngine: AVCaptureFileOutputRecordingDelegate {
    func fileOutput(_ output: AVCaptureFileOutput, didFinishRecordingTo outputFileURL: URL,
                    from connections: [AVCaptureConnection], error: Error?) {
        var ok = error == nil
        if let e = error as NSError?, let done = e.userInfo[AVErrorRecordingSuccessfullyFinishedKey] as? Bool, done { ok = true }
        let external = externalURL != nil
        DispatchQueue.main.async {
            self.isRecording = false
            self.recordingStart = nil
            UIApplication.shared.isIdleTimerDisabled = false
            if external { self.externalURL?.stopAccessingSecurityScopedResource() }
            if ok { self.savedCount += 1 }
            self.refreshStorage()
        }
        guard ok else {
            post(notice: "Recording failed: \(error?.localizedDescription ?? "unknown error")")
            return
        }
        let summary = setupSummaryForClip()
        if external {
            addClip(ClipRef(path: outputFileURL.path, summary: summary))
            post(notice: "Saved to \(externalFolderName ?? "your folder").")
        } else if readChoice().saveToPhotos {
            saveToPhotos(outputFileURL, summary: summary)
        } else {
            addClip(ClipRef(path: outputFileURL.path, summary: summary))
            post(notice: "Saved in Files › SI Camera.")
        }
    }
}

// MARK: - Live controls: zoom, exposure, white balance, clips

extension CameraEngine {
    func setZoom(_ z: CGFloat) {
        let v = min(max(z, zoomRange.lowerBound), zoomRange.upperBound)
        zoom = v
        queue.async {
            guard let d = self.videoInput?.device, (try? d.lockForConfiguration()) != nil else { return }
            d.videoZoomFactor = v
            d.unlockForConfiguration()
        }
    }

    func setExposureMode(_ m: ExposureMode) {
        // Carry the current brightness into the new mode so the picture doesn't jump.
        guard let d = videoInput?.device else { exposureMode = m; return }
        let f = d.activeFormat
        let maxDur = min(f.maxExposureDuration.seconds, 1 / max(setup.fps, 1))
        let minDur = f.minExposureDuration.seconds
        switch m {
        case .auto:
            exposureValue = 0.5
        case .nativeISO:
            let needed = d.exposureDuration.seconds * Double(d.iso) / Double(f.minISO)
            exposureValue = Float(logPos(min(max(needed, minDur), maxDur), minDur, maxDur))
        case .shutter180:
            let dur = min(max(1 / (2 * max(setup.fps, 1)), minDur), maxDur)
            let needed = Double(d.iso) * d.exposureDuration.seconds / dur
            exposureValue = Float(logPos(min(max(needed, Double(f.minISO)), Double(f.maxISO)), Double(f.minISO), Double(f.maxISO)))
        }
        exposureMode = m
        UserDefaults.standard.set(m.rawValue, forKey: "exposureMode")
        applyExposure()
    }

    func setExposureValue(_ v: Float) {
        exposureValue = min(max(v, 0), 1)
        applyExposure()
    }

    func applyExposure() {
        let mode = exposureMode, v = Double(exposureValue), fps = max(setup.fps, 1)
        queue.async {
            guard let d = self.videoInput?.device, (try? d.lockForConfiguration()) != nil else { return }
            defer { d.unlockForConfiguration() }
            let f = d.activeFormat
            let maxDur = min(f.maxExposureDuration.seconds, 1 / fps)
            let minDur = f.minExposureDuration.seconds
            switch mode {
            case .auto:
                if d.isExposureModeSupported(.continuousAutoExposure) { d.exposureMode = .continuousAutoExposure }
                let lo = max(-3, d.minExposureTargetBias), hi = min(3, d.maxExposureTargetBias)
                d.setExposureTargetBias(Float(lo + Float(v) * (hi - lo)), completionHandler: nil)
            case .nativeISO:
                guard d.isExposureModeSupported(.custom) else { return }
                let dur = linFromLog(v, minDur, maxDur)
                d.setExposureModeCustom(duration: CMTime(seconds: dur, preferredTimescale: 1_000_000), iso: f.minISO, completionHandler: nil)
            case .shutter180:
                guard d.isExposureModeSupported(.custom) else { return }
                let dur = min(max(1 / (2 * fps), minDur), maxDur)
                let iso = Float(linFromLog(v, Double(f.minISO), Double(f.maxISO)))
                d.setExposureModeCustom(duration: CMTime(seconds: dur, preferredTimescale: 1_000_000), iso: iso, completionHandler: nil)
            }
        }
    }

    func setWhiteBalance(_ wb: WhiteBalance, kelvin: Float? = nil) {
        whiteBalance = wb
        if let kelvin { customKelvin = kelvin; UserDefaults.standard.set(Int(kelvin), forKey: "customKelvin") }
        UserDefaults.standard.set(wb.rawValue, forKey: "whiteBalance")
        applyWhiteBalance()
    }

    func applyWhiteBalance() {
        let wb = whiteBalance, custom = customKelvin
        queue.async {
            guard let d = self.videoInput?.device, (try? d.lockForConfiguration()) != nil else { return }
            defer { d.unlockForConfiguration() }
            switch wb {
            case .auto:
                if d.isWhiteBalanceModeSupported(.continuousAutoWhiteBalance) { d.whiteBalanceMode = .continuousAutoWhiteBalance }
            case .locked:
                if d.isWhiteBalanceModeSupported(.locked) { d.whiteBalanceMode = .locked }
            default:
                guard d.isLockingWhiteBalanceWithCustomDeviceGainsSupported else { return }
                let k = wb == .custom ? custom : (wb.kelvin ?? 5600)
                var g = d.deviceWhiteBalanceGains(for: .init(temperature: k, tint: 0))
                let mx = d.maxWhiteBalanceGain
                // Gains must sit in 1...max; scale so the smallest is 1, then clamp.
                let lo = min(g.redGain, g.greenGain, g.blueGain)
                if lo > 0 { g.redGain /= lo; g.greenGain /= lo; g.blueGain /= lo }
                g.redGain = min(max(g.redGain, 1), mx)
                g.greenGain = min(max(g.greenGain, 1), mx)
                g.blueGain = min(max(g.blueGain, 1), mx)
                d.setWhiteBalanceModeLocked(with: g, completionHandler: nil)
            }
        }
    }

    fileprivate func observe(_ d: AVCaptureDevice) {
        deviceObs = [
            d.observe(\.iso, options: [.new]) { [weak self] dev, _ in
                let v = dev.iso
                DispatchQueue.main.async { self?.isoNow = v }
            },
            d.observe(\.exposureDuration, options: [.new]) { [weak self] dev, _ in
                let v = dev.exposureDuration.seconds
                DispatchQueue.main.async { self?.shutterNow = v }
            },
            d.observe(\.deviceWhiteBalanceGains, options: [.new]) { [weak self] dev, _ in
                var g = dev.deviceWhiteBalanceGains
                let mx = dev.maxWhiteBalanceGain
                g.redGain = min(max(g.redGain, 1), mx); g.greenGain = min(max(g.greenGain, 1), mx); g.blueGain = min(max(g.blueGain, 1), mx)
                let t = dev.temperatureAndTintValues(for: g).temperature
                DispatchQueue.main.async { self?.kelvinNow = t }
            },
        ]
    }

    func setupSummaryForClip() -> String {
        var s = ""
        if Thread.isMainThread { s = setup.summary } else { DispatchQueue.main.sync { s = self.setup.summary } }
        return s
    }

    func addClip(_ c: ClipRef) {
        DispatchQueue.main.async {
            self.clips.insert(c, at: 0)
            ClipRef.save(self.clips)
        }
    }

    func removeClip(_ c: ClipRef) {
        clips.removeAll { $0.id == c.id }
        ClipRef.save(clips)
    }
}

private func logPos(_ v: Double, _ lo: Double, _ hi: Double) -> Double {
    guard hi > lo, lo > 0 else { return 0.5 }
    return (log(v) - log(lo)) / (log(hi) - log(lo))
}

private func linFromLog(_ t: Double, _ lo: Double, _ hi: Double) -> Double {
    guard hi > lo, lo > 0 else { return lo }
    return exp(log(lo) + min(max(t, 0), 1) * (log(hi) - log(lo)))
}

extension Float {
    var nonZero: Float? { self == 0 ? nil : self }
}
