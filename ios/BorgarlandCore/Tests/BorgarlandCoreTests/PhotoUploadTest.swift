import XCTest
import BorgarlandCore
import CoreGraphics
import ImageIO

/// #230: the photograph that goes to the relay is bounded in size on iOS too,
/// by the same arithmetic Android's PhotoUploadTest pins (#228).
///
/// The Android test reaches only the arithmetic, because the rescale needs
/// BitmapFactory and Bitmap.compress, which a JVM unit test cannot touch.
/// BorgarlandCore imports ImageIO rather than UIKit, so this side can also
/// run a real re-encode: the sizes below are measured on the bytes the wire
/// would actually carry, not argued from the constants.
final class PhotoUploadTest: XCTestCase {

    func testInsideTheBoundIsNotEnlarged() {
        let small = PhotoUpload.targetSize(width: 640, height: 480, maxEdge: 2048)
        XCTAssertEqual(small.width, 640)
        XCTAssertEqual(small.height, 480)

        let atTheBound = PhotoUpload.targetSize(width: 2048, height: 1000, maxEdge: 2048)
        XCTAssertEqual(atTheBound.width, 2048)
        XCTAssertEqual(atTheBound.height, 1000)

        // A degenerate size passes through rather than scaling by a
        // non-positive edge, mirroring the Kotlin guard.
        let degenerate = PhotoUpload.targetSize(width: 0, height: 0, maxEdge: 2048)
        XCTAssertEqual(degenerate.width, 0)
        XCTAssertEqual(degenerate.height, 0)
    }

    func testLargeIsScaledSoItsLongestEdgeIsTheBound() {
        // A Galaxy S23 Ultra capture, which the facts file measures at 2.66 MB.
        let landscape = PhotoUpload.targetSize(width: 4000, height: 3000, maxEdge: 2048)
        XCTAssertEqual(landscape.width, 2048)
        XCTAssertEqual(landscape.height, 1536)

        // Portrait, because the bound applies to the longest edge and not to width.
        let portrait = PhotoUpload.targetSize(width: 3000, height: 4000, maxEdge: 2048)
        XCTAssertEqual(portrait.width, 1536)
        XCTAssertEqual(portrait.height, 2048)
    }

    func testPanoramaDoesNotCollapseADimensionToZero() {
        // 10000x1 scaled by height alone rounds to 0, and a zero dimension
        // is what the resize would throw on — a crash on a photograph nobody
        // would call unusual.
        let size = PhotoUpload.targetSize(width: 10000, height: 1, maxEdge: 2048)

        XCTAssertEqual(size.width, 2048)
        XCTAssertEqual(size.height, 1)
    }

    func testTheBoundInTheCodeIsTheBoundTheCityNeeds() {
        // Not a tautology: the two constants are the whole policy, and this is
        // the assertion that a later session raising maxEdge to 8000 has to
        // argue with. 2048x2048 at quality 85 lands in the hundreds of
        // kilobytes, against a ceiling data/reykjavik-form.json records as
        // unknown and a measured 4.9 MB that the city accepted.
        XCTAssertEqual(PhotoUpload.maxEdge, 2048)
        XCTAssertEqual(PhotoUpload.quality, 85)
    }

    func testPrepareReEncodesACaptureInsideTheBound() {
        let capture = syntheticJPEG(width: 300, height: 200)

        let prepared = PhotoUpload.prepare(capture)

        XCTAssertNotNil(prepared)
        guard let prepared else { return }
        let size = pixelSize(of: prepared)
        XCTAssertEqual(size.width, 300)
        XCTAssertEqual(size.height, 200)
        XCTAssertEqual(Array(prepared.prefix(2)), [0xFF, 0xD8], "the wire copy is a JPEG")
    }

    func testPrepareScalesACaptureOverTheBound() {
        let capture = syntheticJPEG(width: 2100, height: 100)

        let prepared = PhotoUpload.prepare(capture)

        XCTAssertNotNil(prepared)
        guard let prepared else { return }
        let size = pixelSize(of: prepared)
        XCTAssertEqual(size.width, 2048)
        XCTAssertGreaterThan(size.height, 0)
        XCTAssertLessThanOrEqual(size.height, 2048)
    }

    func testPrepareAnswersNilForBytesItCannotDecode() {
        // The caller then sends what the camera produced rather than nothing:
        // a photograph the city may refuse for its size is a far better
        // outcome than a report with no photograph (#228).
        XCTAssertNil(PhotoUpload.prepare(Data([0x01, 0x02, 0x03])))
        XCTAssertNil(PhotoUpload.prepare(Data()))
    }

    /// A solid-colour JPEG of the given pixel size, encoded the way a test
    /// with no fixture file has to encode one.
    private func syntheticJPEG(width: Int, height: Int) -> Data {
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let context = CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        )!
        context.setFillColor(CGColor(red: 0.4, green: 0.5, blue: 0.6, alpha: 1))
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        let image = context.makeImage()!

        let data = NSMutableData()
        let destination = CGImageDestinationCreateWithData(data, "public.jpeg" as CFString, 1, nil)!
        CGImageDestinationAddImage(destination, image, nil)
        XCTAssertTrue(CGImageDestinationFinalize(destination))
        return data as Data
    }

    private func pixelSize(of jpeg: Data) -> (width: Int, height: Int) {
        let source = CGImageSourceCreateWithData(jpeg as CFData, nil)!
        let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as! [CFString: Any]
        let width = (properties[kCGImagePropertyPixelWidth] as! NSNumber).intValue
        let height = (properties[kCGImagePropertyPixelHeight] as! NSNumber).intValue
        return (width, height)
    }
}
