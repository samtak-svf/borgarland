import XCTest
import BorgarlandCore

/// The app builds its request from data/relay-request.json, and this test
/// pins the two together. It proves the body MultipartBodyBuilder builds
/// carries exactly the contract's parts, in the contract's order, with our
/// vocabulary and nothing else: the city's field names, display names and
/// summary strings never reach the wire (AGENTS.md puts them in the relay's
/// adapter alone).
final class RelayRequestTest: XCTestCase {

    func testAssetParsesToTheDocumentedContract() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))

        // The field keys, in the file's order — the order the parts are
        // written in. The check script asserts the same set on the relay
        // side. The fixed struct makes the order structural; this pins it to
        // the documented one so a reorder is a deliberate, reviewed change.
        XCTAssertEqual(
            contract.fieldsInContractOrder.map { $0.name },
            ["reportId", "session", "category", "latitude", "longitude", "accuracy", "description", "email", "intent", "photo"]
        )
        XCTAssertEqual(contract.endpoint.path, "/api/reports")
        XCTAssertEqual(contract.endpoint.method, "POST")
        XCTAssertEqual(contract.endpoint.contentType, "multipart/form-data")

        XCTAssertTrue(contract.category.required)
        XCTAssertTrue(contract.latitude.required)
        XCTAssertTrue(contract.longitude.required)
        XCTAssertTrue(contract.description.required)
        // Required of the APP, not of the relay (#163). The Worker still
        // accepts a report without an address, because builds 6 and 7 send
        // none; worker/tests/contract.test.ts pins that half. This is the one
        // field where the two sides differ on purpose.
        XCTAssertTrue(contract.email.required)
        // Optional, and for a reason the relay's own test states the other way
        // round: every build already on a phone sends no accuracy part, so a
        // relay or an app that required one would refuse those reports (#223).
        XCTAssertFalse(contract.accuracy.required)
        // Optional because builds already on phones send none; the relay maps
        // an absent part to test (#183, decision 0017).
        XCTAssertFalse(contract.intent.required)
        XCTAssertFalse(contract.photo.required)
    }

    /// #223. The fix's radius travels with the fix: after the coordinate it
    /// describes, before the description. Absent rather than zero when there is
    /// none, which is the EXIF path and every build older than the part.
    func testTheFixsAccuracyIsWrittenWhenThereIsOne() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let body = try MultipartBodyBuilder.buildBody(
            payload: Payload(
                categorySlug: "ruslafotur",
                latitude: 64.14658919,
                longitude: -21.93279823,
                description: "lýsing",
                photos: [],
                email: "nafn@example.is",
                accuracyM: 100
            ),
            contract: contract,
            boundary: "----boundary"
        )

        let text = String(decoding: body, as: UTF8.self)
        XCTAssertTrue(text.contains("name=\"accuracy\"\r\n\r\n100\r\n"), text)

        let names = text.components(separatedBy: "name=\"").dropFirst().compactMap { $0.components(separatedBy: "\"").first }
        XCTAssertEqual(names, ["category", "latitude", "longitude", "accuracy", "description", "email", "intent"])
    }

    func testAnAccuracyTheAppDoesNotHaveIsOmittedRatherThanZero() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let body = try MultipartBodyBuilder.buildBody(
            payload: Payload(
                categorySlug: "ruslafotur",
                latitude: 64.14658919,
                longitude: -21.93279823,
                description: "lýsing",
                photos: [],
                email: "nafn@example.is"
            ),
            contract: contract,
            boundary: "----boundary"
        )

        XCTAssertFalse(String(decoding: body, as: UTF8.self).contains("name=\"accuracy\""))
    }

    func testContractAgreesWithTheFactsFileWhereItClaimsTo() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let facts = try Facts.parse(ContractSource.dataFile("reykjavik-form.json"))

        // The description limit is the city's, stated by both files; the
        // Kotlin test also cross-checks the photo MIME list against the facts
        // file, which this port deliberately does not: that fact lives under
        // the city's own field name and decoding it would put the city's
        // vocabulary in the library. The relay contract carries its own copy
        // and the check script is the backstop for that pair.
        XCTAssertEqual(facts.fields.description.maxLength, contract.description.maxLength)
    }

    func testBuiltBodyWritesExactlyTheContractParts() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let payload = Payload(
            categorySlug: "ruslafotur",
            latitude: 64.14658919,
            longitude: -21.93279823,
            description: "Full ruslafata við stíginn",
            photos: [Photo(bytes: Data([1, 2, 3]), name: "mynd.jpg", mime: "image/jpeg", rotationDegrees: 0)],
            email: "nafn@example.is"
        )

        let boundary = "----boundary"
        let body = try MultipartBodyBuilder.buildBody(payload: payload, contract: contract, boundary: boundary)

        // The exact bytes the Kotlin reference produces for the same input:
        // same CRLF placement, same header lines, closing boundary once.
        let expected = "--\(boundary)\r\n"
            + "Content-Disposition: form-data; name=\"category\"\r\n\r\n"
            + "ruslafotur\r\n"
            + "--\(boundary)\r\n"
            + "Content-Disposition: form-data; name=\"latitude\"\r\n\r\n"
            + "64.14658919\r\n"
            + "--\(boundary)\r\n"
            + "Content-Disposition: form-data; name=\"longitude\"\r\n\r\n"
            + "-21.93279823\r\n"
            + "--\(boundary)\r\n"
            + "Content-Disposition: form-data; name=\"description\"\r\n\r\n"
            + "Full ruslafata við stíginn\r\n"
            + "--\(boundary)\r\n"
            + "Content-Disposition: form-data; name=\"email\"\r\n\r\n"
            + "nafn@example.is\r\n"
            + "--\(boundary)\r\n"
            + "Content-Disposition: form-data; name=\"intent\"\r\n\r\n"
            + "test\r\n"
            + "--\(boundary)\r\n"
            + "Content-Disposition: form-data; name=\"photo\"; filename=\"mynd.jpg\"\r\n"
            + "Content-Type: image/jpeg\r\n\r\n"
            + "\u{01}\u{02}\u{03}\r\n"
            + "--\(boundary)--\r\n"
        XCTAssertEqual(String(decoding: body, as: UTF8.self), expected)

        // The city's vocabulary never reaches the wire: not as a part name,
        // not as a value.
        let bodyText = String(decoding: body, as: UTF8.self)
        XCTAssertFalse(bodyText.contains("name=\"type\""))
        XCTAssertFalse(bodyText.contains("name=\"summary\""))
        XCTAssertFalse(bodyText.contains("name=\"lat\""))
        XCTAssertFalse(bodyText.contains("name=\"lng\""))
        XCTAssertFalse(bodyText.contains("name=\"files\""))
        XCTAssertFalse(bodyText.contains("Ruslafötur"))
        XCTAssertFalse(bodyText.contains("Ábending"))
    }

    func testOptionalAbsentFieldsAreOmitted() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let payload = Payload(
            categorySlug: "ruslafotur",
            latitude: 64.14658919,
            longitude: -21.93279823,
            description: "lýsing",
            photos: [],
            email: "nafn@example.is"
        )

        let body = try MultipartBodyBuilder.buildBody(payload: payload, contract: contract, boundary: "----b")

        // photo is optional and this payload has none, so the part may not
        // appear. reportId is optional too and this payload carries none.
        let text = String(decoding: body, as: UTF8.self)
        XCTAssertFalse(text.contains("name=\"photo\""))
        XCTAssertFalse(text.contains("name=\"reportId\""))
        XCTAssertTrue(text.contains("name=\"category\""))
    }

    /// #88. The id travels first, ahead of everything that describes the
    /// report, and only when the app has one: a build that predates the queue
    /// sends no part at all and the relay generates the id itself.
    func testTheReportIdIsWrittenFirstWhenThereIsOne() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let id = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
        let body = try MultipartBodyBuilder.buildBody(
            payload: Payload(
                categorySlug: "ruslafotur",
                latitude: 64.14658919,
                longitude: -21.93279823,
                description: "lýsing",
                photos: [],
                email: "nafn@example.is",
                reportId: id
            ),
            contract: contract,
            boundary: "----boundary"
        )
        let text = try XCTUnwrap(String(data: body, encoding: .utf8))
        XCTAssertTrue(text.contains("name=\"reportId\"\r\n\r\n\(id)\r\n"))
        let reportIdAt = try XCTUnwrap(text.range(of: "name=\"reportId\""))
        let categoryAt = try XCTUnwrap(text.range(of: "name=\"category\""))
        XCTAssertTrue(reportIdAt.lowerBound < categoryAt.lowerBound, "the id identifies the report, so it goes first")
    }

    func testNoReportIdMeansNoPart() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let body = try MultipartBodyBuilder.buildBody(
            payload: Payload(
                categorySlug: "ruslafotur",
                latitude: 64.14658919,
                longitude: -21.93279823,
                description: "lýsing",
                photos: [],
                email: "nafn@example.is"
            ),
            contract: contract,
            boundary: "----boundary"
        )
        let text = try XCTUnwrap(String(data: body, encoding: .utf8))
        XCTAssertFalse(text.contains("reportId"), "an optional part with no value is not written at all")
    }
    /// #186. The session joins the report to the walk's telemetry, so it sits
    /// beside the id and is written only when the app has one — a build that
    /// predates the field sends no part at all and the relay stores none.
    func testTheSessionIsWrittenBesideTheIdWhenThereIsOne() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let session = "cafe0000000000000000000000000001"
        let body = try MultipartBodyBuilder.buildBody(
            payload: Payload(
                categorySlug: "ruslafotur",
                latitude: 64.14658919,
                longitude: -21.93279823,
                description: "lýsing",
                photos: [],
                email: "nafn@example.is",
                reportId: "a1b2c3d4e5f60718293a4b5c6d7e8f90",
                session: session
            ),
            contract: contract,
            boundary: "----boundary"
        )
        let text = try XCTUnwrap(String(data: body, encoding: .utf8))
        XCTAssertTrue(text.contains("name=\"session\"\r\n\r\n\(session)\r\n"))
        let sessionAt = try XCTUnwrap(text.range(of: "name=\"session\""))
        let categoryAt = try XCTUnwrap(text.range(of: "name=\"category\""))
        XCTAssertTrue(sessionAt.lowerBound < categoryAt.lowerBound, "the session joins the walk, so it sits with the id")
    }

    func testNoSessionMeansNoPart() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let body = try MultipartBodyBuilder.buildBody(
            payload: Payload(
                categorySlug: "ruslafotur",
                latitude: 64.14658919,
                longitude: -21.93279823,
                description: "lýsing",
                photos: [],
                email: "nafn@example.is"
            ),
            contract: contract,
            boundary: "----boundary"
        )
        let text = try XCTUnwrap(String(data: body, encoding: .utf8))
        XCTAssertFalse(text.contains("session"), "an optional part with no value is not written at all")
    }

    /// #183. A new build always sends intent explicitly: a default payload
    /// carries `test` as a present part, a real one carries `real`, each at
    /// the contract position after email and before photo.
    func testIntentIsWrittenAtItsContractPositionForBothValues() throws {
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))

        for (intent, wire) in [(ReportIntent.test, "test"), (ReportIntent.real, "real")] {
            let body = try MultipartBodyBuilder.buildBody(
                payload: Payload(
                    categorySlug: "ruslafotur",
                    latitude: 64.14658919,
                    longitude: -21.93279823,
                    description: "lýsing",
                    photos: [],
                    email: "nafn@example.is",
                    intent: intent
                ),
                contract: contract,
                boundary: "----b"
            )
            let text = try XCTUnwrap(String(data: body, encoding: .utf8))
            XCTAssertTrue(text.contains("name=\"intent\"\r\n\r\n\(wire)\r\n"), text)
            let emailAt = try XCTUnwrap(text.range(of: "name=\"email\""))
            let intentAt = try XCTUnwrap(text.range(of: "name=\"intent\""))
            XCTAssertTrue(emailAt.lowerBound < intentAt.lowerBound, "intent follows email in the contract")
        }

        // And the default, with no intent argument at all, is the explicit
        // test part — present, never omitted.
        let defaulted = try MultipartBodyBuilder.buildBody(
            payload: Payload(
                categorySlug: "ruslafotur",
                latitude: 64.14658919,
                longitude: -21.93279823,
                description: "lýsing",
                photos: [],
                email: "nafn@example.is"
            ),
            contract: contract,
            boundary: "----b"
        )
        let text = try XCTUnwrap(String(data: defaulted, encoding: .utf8))
        XCTAssertTrue(text.contains("name=\"intent\"\r\n\r\ntest\r\n"), text)
    }

    func testAReportWithNoAddressCannotBeBuilt() throws {
        // The city answers a report by email and by nothing else, so we
        // require one though the city does not (#163). The refusal lives in
        // the same loop that refuses any missing required part — one gate, not
        // a second rule beside the screen's.
        //
        // This test used to prove the same mechanism by INVENTING a contract
        // that required the email, on the stated grounds that the app could
        // never fill it. That premise is now false, and the real contract says
        // what the synthetic one used to, so the case is the honest one: a
        // payload with no address, against the file as it actually ships.
        let contract = try RelayRequest.parse(ContractSource.dataFile("relay-request.json"))
        let payload = Payload(
            categorySlug: "ruslafotur",
            latitude: 64.14658919,
            longitude: -21.93279823,
            description: "lýsing",
            photos: []
        )

        XCTAssertThrowsError(
            try MultipartBodyBuilder.buildBody(payload: payload, contract: contract, boundary: "----boundary")
        ) { error in
            XCTAssertEqual(error as? RelayContractError, .requiredFieldMissing(wireName: "email"))
        }
    }
}
