import SwiftUI
import AVFoundation

/// Hosts the engine's preview layer and reports taps (focus) and long presses (lock).
struct PreviewView: UIViewRepresentable {
    let layer: AVCaptureVideoPreviewLayer
    var onTap: (CGPoint, Bool) -> Void

    func makeUIView(context: Context) -> HostView {
        let v = HostView()
        v.backgroundColor = .black
        v.previewLayer = layer
        v.layer.addSublayer(layer)
        let tap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.tap(_:)))
        let hold = UILongPressGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.hold(_:)))
        v.addGestureRecognizer(tap)
        v.addGestureRecognizer(hold)
        return v
    }

    func updateUIView(_ uiView: HostView, context: Context) {
        context.coordinator.onTap = onTap
    }

    func makeCoordinator() -> Coordinator { Coordinator(onTap: onTap) }

    final class HostView: UIView {
        var previewLayer: AVCaptureVideoPreviewLayer?
        override func layoutSubviews() {
            super.layoutSubviews()
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            previewLayer?.frame = bounds
            CATransaction.commit()
        }
    }

    final class Coordinator: NSObject {
        var onTap: (CGPoint, Bool) -> Void
        init(onTap: @escaping (CGPoint, Bool) -> Void) { self.onTap = onTap }
        @objc func tap(_ g: UITapGestureRecognizer) { onTap(g.location(in: g.view), false) }
        @objc func hold(_ g: UILongPressGestureRecognizer) {
            if g.state == .began { onTap(g.location(in: g.view), true) }
        }
    }
}
