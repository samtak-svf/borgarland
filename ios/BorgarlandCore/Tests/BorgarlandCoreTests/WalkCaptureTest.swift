import Foundation
import XCTest
@testable import BorgarlandCore

/// #225, the iOS half of #164: in a test build the walk photographs itself, and
/// a release build cannot.
///
/// Two kinds of test here, and the difference matters — the same difference
/// `WalkCaptureTest` on Android draws.
///
/// The behavioural ones are about what the capturer does: a capture that is
/// switched off does nothing at all, and one that is on numbers its images in
/// the order the steps happened and names each after its event. They are
/// inside `#if DEBUG` because the capturer itself is: the type does not exist
/// in a release build, which is the property under test, and a test that
/// referenced it unguarded would fail to compile in exactly the configuration
/// the guard exists to describe (the `RelayEndpointTest` precedent).
///
/// The source guards are structural, in the shape `NoCityEndpointTest` already
/// uses. "A release build cannot capture" is a property of where the code is
/// compiled, and no unit test can observe a release build's compilation
/// conditions. So the guards read the shell's source and assert the shape:
/// the snapshot half and the capturer are wholly inside `#if DEBUG`, there is
/// exactly one wiring site and it is inside the gate, and nothing outside a
/// gate so much as names the capturer. What they deliberately do not try to
/// grep is the missing permission: that is a property of which API the
/// snapshot uses, and it is stated in `WalkCaptureSnapshot`'s own comment
/// because a substring scan cannot tell an own-window snapshot from a
/// screen capture without breaking on the comment that explains the
/// difference. The one API that must never appear is named anyway, so a
/// future screen-recording capture cannot arrive by accident.
final class WalkCaptureTest: XCTestCase {

    // MARK: Behaviour (the capturer exists only in a debug build)

    #if DEBUG

    private func tempDirectory(_ name: String) -> URL {
        URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
            .appendingPathComponent("borgarland-walk-capture-test")
            .appendingPathComponent(name)
    }

    func testADisabledCaptureWritesNothingAndCreatesNothing() {
        let dir = tempDirectory("disabled")
        try? FileManager.default.removeItem(at: dir)
        var grabs = 0

        let capture = WalkCapture(enabled: false, directory: dir, grab: { _ in grabs += 1 })
        capture.record("photo-captured")
        capture.record("location-resolved")

        XCTAssertEqual(grabs, 0, "a disabled capture must not reach the grab at all")
        XCTAssertFalse(
            FileManager.default.fileExists(atPath: dir.path),
            "and must not leave a directory behind either"
        )
    }

    func testAnEnabledCaptureNumbersItsImagesInTheOrderTheStepsHappened() {
        let dir = tempDirectory("enabled")
        try? FileManager.default.removeItem(at: dir)
        var written: [String] = []

        let capture = WalkCapture(enabled: true, directory: dir, grab: { written.append($0.lastPathComponent) })
        capture.record("photo-captured")
        capture.record("category-chosen")
        capture.record("send-result")

        XCTAssertEqual(written, ["01-photo-captured.jpg", "02-category-chosen.jpg", "03-send-result.jpg"])
    }

    func testAnEventThatIsNotAStepIsNotPhotographedAndDoesNotAdvanceTheNumbering() {
        let dir = tempDirectory("steps")
        try? FileManager.default.removeItem(at: dir)
        var written: [String] = []

        let capture = WalkCapture(enabled: true, directory: dir, grab: { written.append($0.lastPathComponent) })
        capture.record("photo-captured")
        // Six keystrokes, which is one sentence in the first Android walk.
        for _ in 0..<6 { capture.record("description-length") }
        capture.record("category-chosen")

        XCTAssertEqual(
            written,
            ["01-photo-captured.jpg", "02-category-chosen.jpg"],
            "a keystroke is not a step, and must not consume a number either"
        )
    }

    func testTheDirectoryIsNamedAfterTheSessionTheTelemetryEnvelopeCarries() {
        let base = URL(fileURLWithPath: "/tmp/walk-capture-base", isDirectory: true)
        let dir = WalkCapture.sessionDirectory(base: base, sessionID: "0123456789abcdef0123456789abcdef")

        XCTAssertEqual(dir.lastPathComponent, "0123456789abcdef0123456789abcdef")
        XCTAssertEqual(dir.deletingLastPathComponent().lastPathComponent, "walk-captures")
    }

    func testTelemetryReportsEachEventNameToItsHookAfterBuffering() {
        var names: [String] = []
        let telemetry = Telemetry(sessionID: "0123456789abcdef0123456789abcdef")
        telemetry.send = { _, _ in }
        telemetry.onTrack = { names.append($0) }

        telemetry.track(.photoCaptured(elapsedMs: 0, bytes: 1, mime: "image/jpeg"))
        telemetry.track(.descriptionLength(length: 3))
        telemetry.track(.screenLeft(screen: .camera, completed: true))

        // The hook sees every tracked event, in order; deciding which events
        // are worth an image is the capturer's step list, not the hook's.
        XCTAssertEqual(names, ["photo-captured", "description-length", "screen-left"])
    }

    #endif

    // MARK: Structure (holds in any build, because it reads the source)

    /// One wiring site, inside the gate: the shell may attach the capturer to
    /// the telemetry hook in exactly one place, and a release build must not
    /// compile that attachment. The Android original asserts the same two
    /// facts over `MainActivity` and `BuildConfig.DEBUG`.
    func testTheOneWiringSiteIsInsideTheDebugGate() throws {
        let files = try appSourceFiles()
        let wiring = try files.filter { file in
            let code = try stripComments(String(contentsOf: file, encoding: .utf8))
            return code.range(of: #"onTrack\s*="#, options: .regularExpression) != nil
        }

        XCTAssertEqual(
            wiring.count, 1,
            "exactly one place may wire a self-capture; found: \(wiring.map(\.lastPathComponent))"
        )
        let text = try stripComments(String(contentsOf: wiring[0], encoding: .utf8))
        guard let assignment = text.range(of: "onTrack") else {
            XCTFail("the wiring file does not name onTrack")
            return
        }
        let before = text[..<assignment.lowerBound]
        let after = text[assignment.upperBound...]
        XCTAssertTrue(
            before.contains("#if DEBUG"),
            "the wiring site must sit inside #if DEBUG, so a release build cannot capture"
        )
        XCTAssertTrue(after.contains("#endif"), "the #if DEBUG gate around the wiring must close")
        XCTAssertTrue(
            after.contains("walkCapture.record"),
            "the wiring site must attach the walk capturer, not some other hook"
        )
    }

    /// The capturer and its snapshot half are debug-only source: a release
    /// build does not compile them at all, so there is nothing for a release
    /// build to be talked into enabling. Each file's first code line opens
    /// the gate and its last closes it.
    func testTheCapturerAndItsSnapshotAreWhollyInsideDebugGates() throws {
        let snapshot = ContractSource.appSourcesDirectory
            .appendingPathComponent("WalkCaptureSnapshot.swift")
        let capturer = ContractSource.sourcesDirectory
            .appendingPathComponent("BorgarlandCore")
            .appendingPathComponent("WalkCapture.swift")

        for file in [snapshot, capturer] {
            let code = try stripComments(String(contentsOf: file, encoding: .utf8))
            let codeLines = code
                .split(separator: "\n", omittingEmptySubsequences: true)
                .map { $0.trimmingCharacters(in: .whitespaces) }
            XCTAssertEqual(
                codeLines.first, "#if DEBUG",
                "\(file.lastPathComponent): the first code line must open the debug gate"
            )
            XCTAssertEqual(
                codeLines.last, "#endif",
                "\(file.lastPathComponent): the last code line must close the debug gate"
            )
        }
    }

    /// Nothing outside a `#if DEBUG` region in the shell may so much as name
    /// the capturer or the hook it hangs off. This is the half of the proof
    /// the wiring-site test cannot see: a second, ungated attachment in some
    /// other file would still leave exactly one file matching `onTrack =`
    /// only if it shared the file, and a stray reference is how a release
    /// build would end up carrying the feature.
    func testNothingOutsideADebugGateNamesTheCapturer() throws {
        let offenders = try appSourceFiles().flatMap { file -> [String] in
            let code = try stripComments(String(contentsOf: file, encoding: .utf8))
            let outside = textOutsideDebugGates(code)
            return ["WalkCapture", "onTrack"]
                .filter { outside.contains($0) }
                .map { "\(file.lastPathComponent): \($0)" }
        }
        XCTAssertTrue(
            offenders.isEmpty,
            "the capturer may be named only inside #if DEBUG; found: \(offenders)"
        )
    }

    /// An own-window snapshot needs no permission; a screen capture is a
    /// different feature with a different consent story (#225). The recorder
    /// API is the one spelling that must never reach this source.
    func testNoScreenRecordingAPIAppearsInTheShellSource() throws {
        let offenders = try appSourceFiles().flatMap { file -> [String] in
            let code = try stripComments(String(contentsOf: file, encoding: .utf8))
            return ["RPScreenRecorder", "import ReplayKit"]
                .filter { code.contains($0) }
                .map { "\(file.lastPathComponent): \($0)" }
        }
        XCTAssertTrue(
            offenders.isEmpty,
            "the walk captures its own window, never the screen; found: \(offenders)"
        )
    }

    /// The shell's source with every `#if DEBUG` region removed — the `#else`
    /// arm of a gate, if one ever appears, counts as outside, because it is
    /// the part a release build compiles.
    private func textOutsideDebugGates(_ text: String) -> String {
        var kept: [String] = []
        var depth = 0
        for line in text.split(separator: "\n", omittingEmptySubsequences: false) {
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            if trimmed == "#if DEBUG" {
                depth += 1
            } else if trimmed == "#endif" {
                depth = max(0, depth - 1)
            } else if trimmed == "#else" {
                if depth > 0 { depth -= 1; kept.append(String(line)) }
            } else if depth == 0 {
                kept.append(String(line))
            }
        }
        return kept.joined(separator: "\n")
    }

    /// Comments are stripped before scanning, for the reason
    /// `NoCityEndpointTest` gives: a guard that matches a substring rather
    /// than a structure fails the very comment that explains it.
    private func stripComments(_ text: String) throws -> String {
        let block = try NSRegularExpression(pattern: "/\\*.*?\\*/", options: [.dotMatchesLineSeparators])
        let withoutBlocks = block.stringByReplacingMatches(
            in: text,
            range: NSRange(text.startIndex..<text.endIndex, in: text),
            withTemplate: ""
        )
        return withoutBlocks
            .split(separator: "\n", omittingEmptySubsequences: false)
            .map { line in
                guard let range = line.range(of: "//") else { return String(line) }
                return String(line[..<range.lowerBound])
            }
            .joined(separator: "\n")
    }

    private func appSourceFiles() throws -> [URL] {
        let directory = ContractSource.appSourcesDirectory
        XCTAssertTrue(
            FileManager.default.fileExists(atPath: directory.path),
            "expected \(directory.path) to exist"
        )
        guard let walker = FileManager.default.enumerator(
            at: directory,
            includingPropertiesForKeys: nil
        ) else { return [] }
        return walker
            .compactMap { $0 as? URL }
            .filter { $0.pathExtension == "swift" }
    }
}
