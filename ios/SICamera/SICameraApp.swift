import SwiftUI

@main
struct SICameraApp: App {
    @StateObject private var engine = CameraEngine()
    init() { DispatchQueue.global(qos: .utility).async { Look.writeCubeFiles() } }
    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(engine)
                .preferredColorScheme(.dark)
                .statusBarHidden(true)
        }
    }
}
