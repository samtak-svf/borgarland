import Foundation
import ImageIO
import CoreGraphics

/// What actually goes to the relay: a photograph the city can take, and nothing
/// else about it (#228 on Android, #230 here).
///
/// Two things happen here, and they are separate reasons for the same step.
///
/// **The size.** `data/reykjavik-form.json` records that the city's maximum
/// upload size is *unknown* — its client sets no `maxSize`, so finding the
/// limit means uploading until something breaks, and the uplink is the only
/// place a report can fail with nothing to show for it. What is measured is
/// how close a real capture gets: 1.1 MB from a Galaxy A71 and 2.66 MB from a
/// Galaxy S23 Ultra, so *"three photos from a recent phone approach 8 MB and
/// the unknown limit is not academic"*. Two constants below bound what any
/// one report can weigh, whatever the camera produced.
///
/// **The EXIF.** A photograph carries the device, the software and the
/// timestamp. This app submits its coordinate in the relay's own field, so
/// the rest of that block is metadata the city did not ask for and the
/// reporter never chose to send. Re-encoding through ImageIO is what removes
/// it: the encoder writes an image, not a container of somebody else's
/// metadata. The coordinate itself is read from the capture's original bytes
/// in the model, before this step runs — read it afterwards and there is
/// nothing there (the Android caller carries the same warning).
///
/// What this deliberately does NOT touch: the copy in the reporter's own
/// gallery. Decision 0018 is that the saved photograph is byte-faithful to
/// what the camera produced, and the model saves the capture bytes it was
/// handed, not the bytes this returns. Two copies of one photograph is the
/// price of that, and it is a few megabytes for as long as the report takes
/// to build.
///
/// The capture path asks AVFoundation for JPEG directly, so no format
/// transcode happens here — the HEIC-to-JPEG conversion AGENTS.md warns
/// against, which runs larger than the original, is a gallery-path concern
/// on a path nobody has built. This re-encode is of a JPEG we took
/// ourselves, for size and for the metadata, and it is the Android bound
/// (#228) applied to the same wire on this platform (#230).
public enum PhotoUpload {

    /// The longest edge kept, in pixels.
    ///
    /// 2048 is twice a phone's width, which keeps what a crew is being sent
    /// to look at legible — a number plate, a burst bag, a street sign —
    /// while bounding the file. Chosen rather than measured, and the
    /// measurement is what it produces: see the sizes in the PR and in the
    /// field-test record for the walk #228 landed on.
    public static let maxEdge = 2048

    /// JPEG quality after the rescale, on the 0...100 scale Android's
    /// `Bitmap.compress` uses (ImageIO's lossy compression quality is the
    /// same setting as a 0...1 fraction, divided out at the encode below).
    ///
    /// 85 is the usual knee of the curve and the facts file has the shape of
    /// it from the other direction: a 4.14 MB HEIC became 4.78 MB as JPEG at
    /// 90 and 3.30 MB at 80. Rescaling does most of the work here; this is
    /// the setting that does not undo it.
    public static let quality = 85

    /// The size (width, height) to scale to: the aspect ratio is preserved,
    /// the longest edge is `maxEdge`, and a photograph already inside the
    /// bound is returned unchanged rather than enlarged.
    ///
    /// Pure arithmetic, and the part a macOS-host unit test reaches — which
    /// is why it is a function rather than three lines inside `prepare`:
    /// the rounding at the edges is where a rescale goes wrong, and it is
    /// checkable here. The rounding mode is `.toNearestOrEven`, matching the
    /// Kotlin `roundToInt` the Android side uses (which rounds a tie to the
    /// even neighbour), so the two platforms' arithmetic agrees on a tie as
    /// well as on the cases `PhotoUploadTest` pins.
    public static func targetSize(
        width: Int,
        height: Int,
        maxEdge: Int = PhotoUpload.maxEdge
    ) -> (width: Int, height: Int) {
        let longest = max(width, height)
        if longest <= 0 || longest <= maxEdge { return (width, height) }
        let scale = Double(maxEdge) / Double(longest)
        // Never zero: a 10000x1 panorama scaled by height would round to 0
        // and the resize throws on a zero dimension.
        return (
            max(1, Int((Double(width) * scale).rounded(.toNearestOrEven))),
            max(1, Int((Double(height) * scale).rounded(.toNearestOrEven)))
        )
    }

    /// The bytes to upload: upright, rescaled, re-encoded, EXIF gone.
    ///
    /// Nil when the capture cannot be decoded, and the caller then sends
    /// what the camera produced rather than nothing. A photograph the city
    /// may refuse for its size is a far better outcome than a report with no
    /// photograph, and the telemetry records which happened.
    ///
    /// No rotation value is carried in, because there is none to carry:
    /// AVFoundation bakes the orientation into the JPEG's EXIF on this
    /// platform (CameraX does not, which is why the Kotlin needs the
    /// separate value), and the thumbnail transform below applies that EXIF
    /// orientation to the pixels. A re-encode that skipped the transform
    /// would arrive sideways, so the returned copy is already upright and
    /// its rotation is 0.
    public static func prepare(_ bytes: Data) -> Data? {
        guard let source = CGImageSourceCreateWithData(bytes as CFData, nil),
            let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
            let storedWidth = properties[kCGImagePropertyPixelWidth] as? NSNumber,
            let storedHeight = properties[kCGImagePropertyPixelHeight] as? NSNumber
        else { return nil }

        // The bounds are computed on the upright dimensions — the ones the
        // transform produces — because the stored dimensions swap axes
        // under a mirrored or rotated orientation (EXIF 5...8), and a bound
        // applied to the stored pair would bound the wrong edge.
        let orientation = (properties[kCGImagePropertyOrientation] as? NSNumber)?.intValue ?? 1
        let swapsAxes = (5...8).contains(orientation)
        let uprightWidth = swapsAxes ? storedHeight.intValue : storedWidth.intValue
        let uprightHeight = swapsAxes ? storedWidth.intValue : storedHeight.intValue

        let target = targetSize(width: uprightWidth, height: uprightHeight)
        let longest = max(target.width, target.height)

        let thumbnailOptions: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: NSNumber(value: longest),
        ]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, thumbnailOptions as CFDictionary)
        else { return nil }

        let out = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(out, "public.jpeg" as CFString, 1, nil)
        else { return nil }
        let encodingProperties: [CFString: Any] = [
            kCGImageDestinationLossyCompressionQuality: NSNumber(value: Double(quality) / 100)
        ]
        CGImageDestinationAddImage(destination, image, encodingProperties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return out as Data
    }
}
