import SwiftUI
import UIKit
import BorgarlandCore

/// The two conversions the screens need from captured JPEG bytes, in one
/// place: the wire Photo and the on-screen Image. The fallible decoding
/// lives here rather than repeated in CameraScreen and SummaryScreen.
enum PhotoBytes {
    /// The captured JPEG as the wire Photo, bounded the way Android bounds
    /// it (#228, mirrored here by #230): longest edge 2048 px, re-encoded at
    /// quality 85, the rest of the capture's metadata stripped with the
    /// resize. The gallery copy is unaffected — the model saves the capture
    /// bytes it was handed, not this copy (decision 0018).
    ///
    /// The iPhone shoots HEIC by default and the city accepts only
    /// image/jpeg, image/png and image/gif, so the capture path asks
    /// AVCapturePhotoSettings for JPEG explicitly (AGENTS.md,
    /// docs/research/photos-exif-and-formats.md); the re-encode here is of
    /// that JPEG, for size, not a format transcode. Orientation needs no
    /// separate value: AVFoundation bakes it into the JPEG's EXIF and the
    /// bound applies it, so the returned Photo's rotationDegrees is 0 —
    /// already upright, and the orientation field it used to travel in has
    /// been re-encoded away. The Kotlin needs a separate rotation value
    /// because CameraX does not bake it.
    ///
    /// Fallback, mirroring the Kotlin caller: bytes the bound cannot decode
    /// go up as the camera produced them rather than not at all. A
    /// photograph the city may refuse for its size is a far better outcome
    /// than a report with no photograph.
    static func photo(from jpeg: Data) -> Photo {
        let uploaded = PhotoUpload.prepare(jpeg) ?? jpeg
        return Photo(bytes: uploaded, name: "mynd.jpg", mime: "image/jpeg", rotationDegrees: 0)
    }

    /// Decode for display. Returns nil on undecodable data instead of
    /// crashing; the screens fall back to showing nothing, the same way the
    /// Kotlin renders a 1x1 placeholder.
    static func image(from data: Data) -> Image? {
        guard let uiImage = UIImage(data: data) else { return nil }
        return Image(uiImage: uiImage)
    }
}
