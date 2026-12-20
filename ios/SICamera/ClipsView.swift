import SwiftUI

/// Recent recordings, newest first. Tap one to review, trim or apply a look.
struct ClipsView: View {
    @EnvironmentObject var engine: CameraEngine
    @Environment(\.dismiss) private var dismiss
    var onOpen: (ClipRef) -> Void

    var body: some View {
        NavigationStack {
            List {
                if engine.clips.isEmpty {
                    Text("Clips you record show up here for trimming and looks.").foregroundStyle(SI.value)
                }
                ForEach(engine.clips) { c in
                    Button { onOpen(c) } label: {
                        VStack(alignment: .leading, spacing: 3) {
                            Text(c.summary).font(SI.mono(13)).foregroundStyle(SI.label)
                            Text(c.date.formatted(date: .abbreviated, time: .shortened) + (c.photosID != nil ? " · Photos" : " · Files"))
                                .font(.system(size: 12)).foregroundStyle(SI.value)
                        }
                    }
                    .listRowBackground(SI.control)
                }
                .onDelete { idx in idx.map { engine.clips[$0] }.forEach(engine.removeClip) }
            }
            .scrollContentBackground(.hidden)
            .background(SI.ground)
            .navigationTitle("Clips")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() }.tint(SI.cyan) } }
        }
    }
}
