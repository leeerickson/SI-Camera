import SwiftUI

@main
struct SICameraApp: App {
    @StateObject private var engine = CameraEngine()
    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(engine)
                .preferredColorScheme(.dark)
                .statusBarHidden(true)
        }
    }
}
