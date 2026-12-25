import SwiftUI
import UniformTypeIdentifiers

struct SettingsView: View {
    @EnvironmentObject var engine: CameraEngine
    @Environment(\.dismiss) private var dismiss
    @State private var pickFolder = false

    /// A binding into the engine's choice that re-applies it to the camera on every change.
    private func bind<T>(_ key: WritableKeyPath<CaptureChoice, T>) -> Binding<T> {
        Binding(get: { engine.choice[keyPath: key] },
                set: { engine.choice[keyPath: key] = $0; engine.applyChoice() })
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Button { engine.resetToMax() } label: {
                        Text("BEST THIS PHONE CAN DO")
                            .font(SI.title(15))
                            .foregroundStyle(SI.navyText)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                            .background(SI.action, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .listRowBackground(Color.clear)
                    row("Now", engine.setup.summary)
                    row("Lens", engine.setup.lensName)
                    row("Data rate", dataRate)
                    if let m = engine.minutesLeft { row("Space left", "\(Int(m)) min at this setting") }
                } footer: {
                    Text("Anything left on Best is chosen for you: the most pixels, then the best colour (HDR, or Log if you prefer it), then the highest frame rate up to 60, then ProRes when the phone allows it.")
                }

                Section("Picture") {
                    Picker("Resolution", selection: bind(\.resolution)) {
                        Text("Best").tag(CaptureChoice.Resolution?.none)
                        ForEach(engine.resolutionOptions, id: \.self) { r in
                            Text(r.label).tag(Optional(r))
                        }
                    }
                    Picker("Frame rate", selection: bind(\.fps)) {
                        Text("Best (up to 60)").tag(Double?.none)
                        ForEach(engine.fpsOptions, id: \.self) { f in
                            Text("\(Int(f)) fps").tag(Optional(f))
                        }
                    }
                    Picker("Codec", selection: bind(\.codec)) {
                        Text("Best").tag(VideoCodec?.none)
                        ForEach(engine.codecOptions) { c in Text(c.label).tag(Optional(c)) }
                    }
                    Picker("Colour", selection: bind(\.color)) {
                        Text("Best").tag(ColorMode?.none)
                        ForEach(engine.colorOptions) { c in Text(c.label).tag(Optional(c)) }
                    }
                    Toggle("Prefer Log when on Best", isOn: bind(\.preferLog))
                    Toggle("Allow ProRes RAW", isOn: bind(\.allowRAW))
                    Toggle("Open gate (full 4:3 sensor)", isOn: bind(\.openGate))
                    Picker("Stabilization", selection: bind(\.stabilization)) {
                        ForEach(Stabilization.allCases) { s in Text(s.label).tag(s) }
                    }
                }

                Section {
                    Picker("Mode", selection: Binding(get: { engine.exposureMode }, set: { engine.setExposureMode($0) })) {
                        ForEach(ExposureMode.allCases) { Text($0.label).tag($0) }
                    }
                    Picker("White balance", selection: Binding(get: { engine.whiteBalance }, set: { engine.setWhiteBalance($0) })) {
                        ForEach(WhiteBalance.allCases) { Text($0.label).tag($0) }
                    }
                    if engine.whiteBalance == .custom {
                        Stepper("Custom: \(Int(engine.customKelvin))K", value: Binding(get: { Double(engine.customKelvin) },
                                set: { engine.setWhiteBalance(.custom, kelvin: Float($0)) }), in: 2000...10000, step: 100)
                    }
                    if engine.nativeISO > 0 { row("Native ISO (this format)", "\(Int(engine.nativeISO))") }
                } header: {
                    Text("Exposure and colour")
                } footer: {
                    Text("Native ISO holds the sensor at its base ISO, the cleanest it gets, and the slider sets the shutter. 180° shutter fixes the shutter at 1/(2 × frame rate) for natural motion blur, and the slider sets ISO.")
                }

                Section {
                    Text("Three looks, Crisp, Film (ARRI-style) and Polaroid '80s, are applied when you review a clip: open Clips, pick a look, then export as 10-bit HDR HEVC or ProRes 422 HQ. Recording always stays clean, so you can change your mind later.")
                        .foregroundStyle(SI.text)
                    Text("The same looks are in Files › SI Camera › LUTs as .cube files for Resolve, Premiere, Final Cut or LumaFusion.")
                        .foregroundStyle(SI.value)
                } header: { Text("Looks") }

                Section {
                    Picker("Audio", selection: bind(\.audio)) {
                        ForEach(AudioQuality.allCases) { a in Text(a.label).tag(a) }
                    }
                    row("Recording", engine.setup.audio)
                } header: { Text("Sound") }

                Section {
                    Toggle("Save to Photos", isOn: bind(\.saveToPhotos))
                        .disabled(engine.externalFolderName != nil)
                    if let name = engine.externalFolderName {
                        row("Recording to", name)
                        Button("Record to the phone instead", role: .destructive) { engine.setExternalFolder(nil) }
                    } else {
                        Button("Record to an external drive or folder…") { pickFolder = true }
                    }
                } header: {
                    Text("Where recordings go")
                } footer: {
                    Text("ProRes at 4K60 needs a fast USB-C SSD on most iPhones. Plug it in, then choose a folder on it. Without Photos, clips are in the Files app under On My iPhone › SI Camera.")
                }

                if !engine.capabilityLines.isEmpty {
                    Section("What this lens can do") {
                        ForEach(engine.capabilityLines, id: \.self) { Text($0).foregroundStyle(SI.text) }
                    }
                }

                Section {
                    row("Thermal", thermalText)
                } footer: {
                    Text("SI Camera by Streaming Idiot")
                }
            }
            .scrollContentBackground(.hidden)
            .background(SI.ground)
            .navigationTitle("Quality")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() }.tint(SI.cyan) }
            }
            .fileImporter(isPresented: $pickFolder, allowedContentTypes: [.folder]) { result in
                if case .success(let url) = result { engine.setExternalFolder(url) }
            }
        }
        .tint(SI.cyan)
    }

    private var dataRate: String {
        let mbMin = engine.setup.megabytesPerMinute
        let gbHour = mbMin * 60 / 1000
        let rate = engine.setup.bitrateMbps > 0 ? "\(Int(engine.setup.bitrateMbps)) Mb/s, " : ""
        return "\(rate)about \(gbHour >= 10 ? String(Int(gbHour)) : String(format: "%.1f", gbHour)) GB per hour"
    }

    private var thermalText: String {
        switch engine.thermal {
        case .nominal: return "Cool"
        case .fair: return "Warm"
        case .serious: return "Hot: the phone may lower frame rate"
        case .critical: return "Too hot: stop and let it cool"
        @unknown default: return "—"
        }
    }

    private func row(_ k: String, _ v: String) -> some View {
        HStack {
            Text(k).foregroundStyle(SI.label)
            Spacer()
            Text(v).foregroundStyle(SI.value).multilineTextAlignment(.trailing)
        }
    }
}
