#if DEBUG
import Foundation

/// A test-mode walk photographs itself (#225; the Android original is #164).
///
/// "When new test data arrives" in data/AGENTS.md asks for screenshots and
/// then has to say where they came from: a chat thread, because the only
/// person who can take one is holding the phone. That is the wrong place for
/// evidence, twice over — it depends on somebody remembering in the moment,
/// and it arrives somewhere that is not durable. The 2026-08-24 sweep found
/// five images where there had been eight, and caught it only because a
/// person asked.
///
/// So in a debug build the app captures its own window at each moment the
/// telemetry already names, and writes the image beside the report on the
/// device. The telemetry records what the app DID and can never record what
/// the person SAW; an image per step is the only artefact that can falsify a
/// timeline, which is why data/AGENTS.md's step 3 cross-checks the two.
///
/// Three properties this type exists to hold:
///
///   1. **A release build cannot capture.** This file is wholly inside
///      `#if DEBUG`, so the type does not exist outside a debug build at all
///      — there is nothing for a release build to be talked into enabling.
///      The one wiring site is likewise inside the gate, and `WalkCaptureTest`
///      asserts both over the source rather than trusting this comment,
///      because no unit test can observe a release build's compilation
///      conditions. The `enabled` parameter remains so a test can construct
///      both sides of the switch, exactly as the Android original does.
///   2. **Own window, not the screen.** The grab the shell injects renders
///      this app's own window hierarchy, which needs no permission and cannot
///      see another app. A device-screen capture would ask the person a
///      question they should not have to answer, and it is a different
///      feature with a different consent story.
///   3. **The images join to the walk.** The directory is the session id the
///      telemetry envelope carries, and each file is numbered and named after
///      the event that caused it, so the image set and the event timeline are
///      the same walk by construction.
///
/// What a capture contains is not nothing: the details screen shows the
/// reporter's own email address, which decision 0015 keeps on the phone
/// deliberately. So captures belong in the gitignored `private/screenshots`,
/// indexed in `private/testers.json`, and never in this repository.
public final class WalkCapture {

    private let enabled: Bool
    private let directory: URL
    private let grab: (URL) -> Void
    private let lock = NSLock()
    private var index = 0

    public init(enabled: Bool, directory: URL, grab: @escaping (URL) -> Void) {
        self.enabled = enabled
        self.directory = directory
        self.grab = grab
    }

    /// One image for one step, numbered in the order the steps happened.
    ///
    /// Does nothing at all when `enabled` is false: no directory is created,
    /// the grab is not called, and a counter does not advance. That is what
    /// the release-build test checks, so it has to be the first thing this
    /// method does.
    ///
    /// Nothing is captured for an event that is not in `steps`, and the
    /// counter does not move for one either — the numbering counts images,
    /// not events.
    ///
    /// The event name is a fixed enum from `data/relay-events.json`, so a
    /// filename can never carry anything a person typed.
    public func record(_ event: String) {
        guard enabled else { return }
        guard Self.steps.contains(event) else { return }
        lock.lock()
        index += 1
        let number = index
        lock.unlock()
        grab(directory.appendingPathComponent(String(format: "%02d-%@.jpg", number, event)))
    }

    /// The events worth an image: the steps a walk is reconstructed from,
    /// and the list #164 names — the photo captured, the location resolved,
    /// the category chosen, a screen left, the relay answered.
    ///
    /// `description-length` is deliberately NOT in here, and that is a
    /// correction the first Android walk made (#164, 2026-09-15). The
    /// capturer there first captured every event the telemetry channel
    /// records, which produced **six near-identical screenshots of one
    /// sentence being typed** — because the event fires on every keystroke.
    /// The telemetry buffer coalesces consecutive ones; this list is the
    /// same idea one layer up, and it is the difference between five images
    /// for a walk and fifty.
    ///
    /// `camera-permission` and `app-opened` are out for the same reason:
    /// they belong to a screen, not to a step, and the first Android walk
    /// captured one of them before the window had a size, which is a file
    /// that never appears.
    public static let steps: Set<String> = [
        "photo-captured",
        "location-resolved",
        "category-chosen",
        "screen-left",
        "send-result",
    ]

    /// The per-session directory under a base the shell chooses: the Android
    /// original is `filesDir/walk-captures/<session id>/`, and the shell here
    /// passes Application Support, where every other on-device record in
    /// this package already lives. Named after the session id the telemetry
    /// envelope carries, so the images and the events join without
    /// hand-transcription.
    public static func sessionDirectory(base: URL, sessionID: String) -> URL {
        base
            .appendingPathComponent("walk-captures", isDirectory: true)
            .appendingPathComponent(sessionID, isDirectory: true)
    }
}
#endif
