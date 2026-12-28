import XCTest
import BorgarlandCore

/// The meant-for-real toggle (#183, decision 0017) at the seam this package
/// can reach: `ReportModel` and the SwiftUI screens live in the app target,
/// which has no test target, so — the NoCityEndpointTest precedent — the
/// toggle's shape is source-asserted over the app sources. The wording is
/// asserted as text because a wrong sentence here is the defect: a toggle
/// that promises the city, when it decides nothing.
final class ReportIntentTest: XCTestCase {

    private func appSource(_ name: String) throws -> String {
        let url = ContractSource.appSourcesDirectory.appendingPathComponent(name)
        return try String(contentsOf: url, encoding: .utf8)
    }

    /// Text between `start` and the next `end`, for the per-function shapes.
    private func segment(_ source: String, from start: String, to end: String) throws -> String {
        let startRange = try XCTUnwrap(source.range(of: start), "\(start) is gone")
        let tail = source[startRange.lowerBound...]
        let endRange = try XCTUnwrap(tail.range(of: end), "\(end) after \(start) is gone")
        return String(tail[..<endRange.lowerBound])
    }

    func testTheToggleDefaultsOffPerReport() throws {
        let model = try appSource("ReportModel.swift")
        XCTAssertTrue(
            model.contains("var realReport: Bool = false"),
            "realReport must default false, per report (#183)"
        )
    }

    func testRetakeClearsTheIntentExplicitly() throws {
        let model = try appSource("ReportModel.swift")
        let retake = try segment(model, from: "func retakePhoto()", to: "func selectCategory")
        XCTAssertTrue(
            retake.contains("state.realReport = false"),
            "retakePhoto must reset realReport; it reads:\n\(retake)"
        )
    }

    func testStartOverDoesNotPreserveTheIntent() throws {
        let model = try appSource("ReportModel.swift")
        let startOver = try segment(model, from: "func startOver()", to: "func sendToRelay()")
        // The reset is structural: a fresh ReportUiState whose carried
        // fields are named. Carrying realReport across would mark the next
        // report with this one's intent.
        XCTAssertFalse(
            startOver.contains("realReport:"),
            "startOver must not carry realReport into the next report; it reads:\n\(startOver)"
        )
    }

    func testTheSetterIsStateOnlyWithNoSettingsWrite() throws {
        let model = try appSource("ReportModel.swift")
        let setter = try segment(model, from: "func setRealReport(", to: "func setSaveToGallery(")
        XCTAssertTrue(setter.contains("state.realReport = real"))
        XCTAssertFalse(
            setter.contains("settings."),
            "the toggle is per-report state, not device state; it reads:\n\(setter)"
        )
    }

    func testTheSummaryToggleCarriesTheExactLabelAndNoCitySendPromise() throws {
        let summary = try appSource("SummaryScreen.swift")
        XCTAssertTrue(
            summary.contains("Þetta er alvöru ábending"),
            "the toggle label is the ruled wording and nothing more (#183)"
        )
        // Never a promise that the report goes to the city: the toggle
        // decides nothing (decision 0017).
        XCTAssertFalse(summary.contains("senda til borgarinnar"))
    }
}
