/// The shell half of the walk self-capture (#225): this app's own window,
/// rendered to a JPEG in its per-session directory.
///
/// Wholly inside `#if DEBUG`, like the capturer it serves
/// (BorgarlandCore/WalkCapture.swift): a release build compiles neither, so
/// there is no snapshot code in a build anybody can install for a release
/// build to be talked into running. `WalkCaptureTest` asserts the gate over
/// this source, because no unit test can observe a release build's
/// compilation conditions.
#if DEBUG
import UIKit
import BorgarlandCore

extension WalkCapture {
    /// The real thing, wired once in `BorgarlandApp`: this app's own window,
    /// and a directory under Application Support — where every other
    /// on-device record in BorgarlandCore already lives — named after the
    /// telemetry session.
    ///
    /// `enabled` is true here rather than read from the build type, because
    /// this file only compiles in a debug build at all; the parameter on the
    /// capturer itself exists so its tests can construct both sides of the
    /// switch, and so the decision is never a literal somebody copies into
    /// ungated code. The gate above is the proof, and the test checks it.
    static func fromWindow() -> WalkCapture {
        let support = try? FileManager.default.url(
            for: .applicationSupportDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: true
        )
        let base = support ?? URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
        return WalkCapture(
            enabled: true,
            directory: sessionDirectory(base: base, sessionID: Telemetry.shared.sessionID),
            grab: { file in captureOwnWindow(to: file) }
        )
    }

    /// Renders this app's own window into a JPEG, off the main thread once
    /// the pixels are in hand.
    ///
    /// Own window, not the screen: `drawHierarchy` renders the window's own
    /// layer tree into an image context. It needs no permission and cannot
    /// see another app. Anything that captures the device screen is a
    /// different feature with a different consent story, and must not be
    /// substituted here.
    ///
    /// The render hops to the main queue first. `track` fires synchronously
    /// out of the state change it names — `screen-left` is recorded before
    /// the new screen is on it — so capturing in the same turn would
    /// photograph the screen being left. The Android original gets the
    /// same deferral from `PixelCopy` being asynchronous, and its first
    /// walk showed two steps landing inside one frame as byte-identical
    /// pairs; here the next main-queue turn is the equivalent moment.
    ///
    /// Before the first layout there is nothing to render, and asking for a
    /// zero-sized image traps. The next event will have a window. Nothing
    /// here throws and nothing is reported: a capture that fails leaves a
    /// missing image, which is visible in the numbering, and the walk
    /// itself goes on — the same posture as the telemetry channel it hangs
    /// off. One known limit of a hierarchy render, to be read off the
    /// on-device walk rather than assumed here: content a layer streams
    /// instead of draws, such as the camera preview, may not appear in it,
    /// where Android's `PixelCopy` reads the composited pixels.
    private static func captureOwnWindow(to file: URL) {
        DispatchQueue.main.async {
            guard let window = ownWindow(),
                  window.bounds.width > 0, window.bounds.height > 0,
                  let image = render(window),
                  let data = image.jpegData(compressionQuality: 0.9) else {
                return
            }
            DispatchQueue.global(qos: .background).async {
                try? FileManager.default.createDirectory(
                    at: file.deletingLastPathComponent(),
                    withIntermediateDirectories: true
                )
                try? data.write(to: file, options: .atomic)
            }
        }
    }

    private static func render(_ window: UIWindow) -> UIImage? {
        let format = UIGraphicsImageRendererFormat()
        format.scale = window.traitCollection.displayScale
        return UIGraphicsImageRenderer(bounds: window.bounds, format: format).image { _ in
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: false)
        }
    }

    /// This app's foreground key window: the only window a single-window,
    /// portrait app can be showing, looked up at capture time rather than
    /// wiring time so no window needs to exist when the hook is attached.
    private static func ownWindow() -> UIWindow? {
        let scenes = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
        let foreground = scenes.first { $0.activationState == .foregroundActive } ?? scenes.first
        return foreground?.windows.first { $0.isKeyWindow } ?? foreground?.windows.first
    }
}
#endif
