import SwiftUI

/// Streaming Idiot style guide v1 (SI plugin family) colours.
enum SI {
    static let ground = Color(hex: 0x23213d)
    static let header = Color(hex: 0x1c1a33)
    static let glass = Color(hex: 0x16152a)
    static let control = Color(hex: 0x2b2848)
    static let bezel = Color(hex: 0x4a4672)
    static let label = Color.white
    static let value = Color(hex: 0xa9a5c4)
    static let text = Color(hex: 0xd4d1e6)
    static let cyan = Color(hex: 0x6fe3ff)
    static let peach = Color(hex: 0xf6a58a)
    static let gold = Color(hex: 0xf4c66e)
    static let navyText = Color(hex: 0x14183c)
    static let ok = Color(hex: 0x5ee08a)
    static let warn = Color(hex: 0xffb020)
    static let error = Color(hex: 0xff5c6c)
    static let live = Color(hex: 0xff4d6a)
    static let idle = Color(hex: 0x6b6890)
    /// SI Camera's accent pair (hot pink to violet).
    static let accent1 = Color(hex: 0xff5edb)
    static let accent2 = Color(hex: 0x7b4dff)
    static let accent = LinearGradient(colors: [accent1, accent2], startPoint: .leading, endPoint: .trailing)
    static let action = LinearGradient(colors: [peach, gold], startPoint: .leading, endPoint: .trailing)

    static func title(_ size: CGFloat) -> Font { .system(size: size, weight: .semibold, design: .rounded) }
    static func mono(_ size: CGFloat) -> Font { .system(size: size, weight: .medium, design: .monospaced) }
}

extension Color {
    init(hex: UInt32) {
        self.init(red: Double((hex >> 16) & 0xff) / 255, green: Double((hex >> 8) & 0xff) / 255, blue: Double(hex & 0xff) / 255)
    }
}

/// A small dark pill used for HUD readouts.
struct Chip: View {
    let text: String
    var color: Color = SI.label
    var body: some View {
        Text(text)
            .font(SI.mono(12))
            .foregroundStyle(color)
            .padding(.horizontal, 10).padding(.vertical, 6)
            .background(SI.glass.opacity(0.78), in: Capsule())
            .overlay(Capsule().stroke(SI.bezel.opacity(0.8), lineWidth: 1))
    }
}

/// Header lockup: "SI" in white, the name in the tool's gradient.
struct Wordmark: View {
    var size: CGFloat = 18
    var body: some View {
        HStack(spacing: 6) {
            Text("SI").foregroundStyle(.white)
            Text("CAMERA").foregroundStyle(SI.accent)
        }
        .font(SI.title(size))
        .tracking(1.5)
    }
}
