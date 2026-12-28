package `is`.borgarland.data

import android.content.Context
import `is`.borgarland.Payload
import `is`.borgarland.Photo
import `is`.borgarland.ReportIntent
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * A report someone filed that has not reached the relay yet, and where its
 * bytes are. The Android twin of the iOS `QueuedReport` (#227): the fields are
 * the report's own, not the queue's bookkeeping in disguise, and `photos`
 * names files rather than carrying them, so listing the queue does not pull
 * every photograph into memory to answer "is anything waiting".
 *
 * There is deliberately no address in here (decision 0015). The reporter's
 * address belongs to the device and is read at send time, so this record is
 * the one persisted format in the app that must never grow such a key.
 */
data class QueuedReport(
    val id: String,
    val session: String?,
    val categorySlug: String,
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Int?,
    val description: String,
    /** Whole milliseconds since 1970, for the same reason iOS uses an integer. */
    val queuedAtEpochMs: Long,
    val attempts: Int,
    val photos: List<QueuedPhotoRef>,
    /**
     * Whether this report was meant for real (#183), copied from the payload
     * at enqueue time and frozen: the intent belongs to the report, unlike
     * the address, which belongs to the device and is read at send time.
     * Defaults to TEST so a record written before the key existed — read
     * back through [readRecord]'s absent-key default — is "not marked real".
     */
    val intent: ReportIntent = ReportIntent.TEST,
) {
    /** What this report costs on the phone, near enough: the photographs are all of it. */
    val bytes: Long get() = photos.sumOf { it.bytes.toLong() }
}

/**
 * One photograph, as a file inside this report's directory plus the three
 * facts the relay request needs about it. `bytes` is decoded with a default
 * rather than required: this is a PERSISTED format, and a required key is a
 * silent eviction (decision 0011) — a record written before the key existed
 * fails to decode, the listing skips it, and the report disappears untold.
 */
data class QueuedPhotoRef(
    val file: String,
    val name: String,
    val mime: String,
    val rotationDegrees: Int,
    val bytes: Int,
)

/** The queue is at its bound and this report was not written down (decision 0011). */
class QueueFull(val reports: Int, val bytes: Long) : Exception(
    "the offline queue is full ($reports reports, $bytes bytes) and the report was not stored",
)

/** The photo file named by the record is not there; the entry can never be built. */
class MissingPhoto(val file: String) : Exception("queued photo is missing: $file")

/**
 * Reports that could not be sent, kept on the phone until they can be (#227),
 * the Android counterpart of the iOS queue (#73). One directory per report:
 *
 *     <root>/<id>/report.json
 *     <root>/<id>/photo-0
 *
 * Writes follow the atomic sibling-then-rename shape `FollowUps` and
 * `ContactDetails` already use (#129): photographs first, the record's rename
 * is the commit point, and a half-written directory is removed on failure —
 * photo bytes with no readable record are invisible to the listing, uncounted
 * by the byte bound and removable by nothing.
 *
 * The queue REFUSES rather than evicts (decision 0011): `enqueue` throws
 * [QueueFull] before writing anything, and the caller must not send unqueued
 * in that case, because a send that cannot be retried is how the report was
 * lost in the first place.
 */
class ReportQueue(
    private val root: File,
    val maxReports: Int = DEFAULT_MAX_REPORTS,
    val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val newId: () -> String = { mintId() },
) {
    private val lock = Any()

    companion object {
        /** Twenty reports or 200 MB, whichever comes first (decision 0011). */
        const val DEFAULT_MAX_REPORTS = 20
        const val DEFAULT_MAX_BYTES: Long = 200L * 1024 * 1024
        private const val RECORD = "report.json"

        /** Where the app keeps it: `filesDir/queued-reports`, beside the other device files. */
        fun forContext(context: Context): ReportQueue =
            ReportQueue(File(context.filesDir, "queued-reports"))

        /** 32 lowercase hex, the same shape the relay generates for a report (#88). */
        fun mintId(): String {
            val bytes = ByteArray(16)
            java.security.SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
        }
    }

    /**
     * Writes a report down and returns it. Call this BEFORE trying to send:
     * the failure it guards against arrives after the decision to send.
     *
     * The report's own id is the directory's name, never a second one minted
     * here (#88); a mint happens only when the payload carries none. An id
     * already pending returns the existing entry unchanged, so a retry and a
     * double press are the same harmless thing — and that check runs before
     * the bounds, because re-storing what is already stored is not new weight.
     */
    fun enqueue(payload: Payload, queuedAtMs: Long = System.currentTimeMillis()): QueuedReport =
        synchronized(lock) {
            val requestedId = payload.reportId?.takeIf { isUsableId(it) }
            if (requestedId != null) {
                pendingLocked().firstOrNull { it.id == requestedId }?.let { return@synchronized it }
            }
            val waiting = pendingLocked()
            val incoming = payload.photos.sumOf { it.bytes.size.toLong() }
            val held = waiting.sumOf { it.bytes }
            if (waiting.size >= maxReports || held + incoming > maxBytes) {
                throw QueueFull(reports = waiting.size, bytes = held)
            }

            val id = requestedId ?: newId()
            val directory = File(root, id)
            try {
                if (!directory.mkdirs() && !directory.isDirectory) {
                    throw IOException("could not create the queued report directory")
                }
                val refs = payload.photos.mapIndexed { index, photo ->
                    val file = "photo-$index"
                    writeAtomic(File(directory, file), photo.bytes)
                    QueuedPhotoRef(
                        file = file,
                        name = photo.name,
                        mime = photo.mime,
                        rotationDegrees = photo.rotationDegrees,
                        bytes = photo.bytes.size,
                    )
                }
                val report = QueuedReport(
                    id = id,
                    session = payload.session,
                    categorySlug = payload.categorySlug,
                    latitude = payload.latitude,
                    longitude = payload.longitude,
                    accuracyM = payload.accuracyM,
                    description = payload.description,
                    queuedAtEpochMs = queuedAtMs,
                    attempts = 0,
                    photos = refs,
                    intent = payload.intent,
                )
                writeRecord(report)
                report
            } catch (e: Exception) {
                directory.deleteRecursively()
                throw e
            }
        }

    /** One more attempt against this report's name. Silent when the entry has gone. */
    fun recordAttempt(id: String) {
        synchronized(lock) {
            val report = readRecord(id) ?: return
            runCatching { writeRecord(report.copy(attempts = report.attempts + 1)) }
        }
    }

    /**
     * Drops a report and its photographs — sent, refused and discarded-by-hand
     * are the same act from here. A traversal in an id would reach outside the
     * queue, so it removes nothing.
     */
    fun remove(id: String) {
        synchronized(lock) {
            if (!isUsableId(id)) return
            runCatching { File(root, id).deleteRecursively() }
        }
    }

    /**
     * Throws away every entry, including the unreadable ones — by deliberate
     * choice: discard-all is a person choosing to empty the queue, and an
     * entry the listing cannot read is exactly the one a person cannot
     * otherwise be rid of.
     */
    fun discardAll() {
        synchronized(lock) {
            root.listFiles()?.forEach { child ->
                runCatching {
                    if (child.isDirectory) child.deleteRecursively() else child.delete()
                }
            }
        }
    }

    /** Everything waiting, oldest first; the id breaks a tie on the millisecond. */
    fun pending(): List<QueuedReport> = synchronized(lock) { pendingLocked() }

    /**
     * Entries present on disk but unparseable: a directory holding a record
     * that does not decode. Temporary garbage and half-written directories
     * hold no record at all and are invisible rather than unreadable, so they
     * do not count here.
     */
    fun unreadableCount(): Int = synchronized(lock) {
        root.listFiles()
            ?.filter { it.isDirectory && File(it, RECORD).isFile }
            ?.count { readRecord(it.name) == null }
            ?: 0
    }

    /**
     * The report as something that can be sent, photo bytes and all. Throws
     * [MissingPhoto] when the bytes are gone. The address is passed in rather
     * than read off the record because it belongs to the phone (decision
     * 0015): a report that waited goes out to whatever the phone holds NOW.
     */
    fun payloadFor(report: QueuedReport, email: String?): Payload = synchronized(lock) {
        val directory = File(root, report.id)
        val photos = report.photos.map { ref ->
            if (!isUsableId(ref.file)) throw MissingPhoto(ref.file)
            val bytes = File(directory, ref.file)
                .takeIf { it.isFile }
                ?.let { runCatching { it.readBytes() }.getOrNull() }
                ?: throw MissingPhoto(ref.file)
            Photo(
                bytes = bytes,
                name = ref.name,
                mime = ref.mime,
                rotationDegrees = ref.rotationDegrees,
            )
        }
        Payload(
            categorySlug = report.categorySlug,
            latitude = report.latitude,
            longitude = report.longitude,
            description = report.description,
            photos = photos,
            email = email,
            reportId = report.id,
            session = report.session,
            accuracyM = report.accuracyM,
            intent = report.intent,
        )
    }

    private fun pendingLocked(): List<QueuedReport> =
        root.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { readRecord(it.name) }
            ?.sortedWith(compareBy<QueuedReport> { it.queuedAtEpochMs }.thenBy { it.id })
            ?: emptyList()

    private fun recordFile(id: String): File = File(File(root, id), RECORD)

    /**
     * Read with defaults rather than requirements for the same reason as
     * [QueuedPhotoRef.bytes]: a persisted record must keep decoding for older
     * builds, and a record that needs a key it was written without is a report
     * silently gone. Unparseable content, by contrast, is unreadable and is
     * skipped — never thrown.
     */
    private fun readRecord(id: String): QueuedReport? {
        if (!isUsableId(id)) return null
        val file = recordFile(id)
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val photos = mutableListOf<QueuedPhotoRef>()
        val arr = o.optJSONArray("photos")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                photos.add(
                    QueuedPhotoRef(
                        file = p.optString("file"),
                        name = p.optString("name"),
                        mime = p.optString("mime"),
                        rotationDegrees = p.optInt("rotationDegrees"),
                        bytes = p.optInt("bytes", 0),
                    ),
                )
            }
        }
        return QueuedReport(
            id = o.optString("id").ifEmpty { id },
            session = if (o.has("session") && !o.isNull("session")) o.optString("session") else null,
            categorySlug = o.optString("categorySlug"),
            latitude = o.optDouble("latitude"),
            longitude = o.optDouble("longitude"),
            accuracyM = if (o.has("accuracyM") && !o.isNull("accuracyM")) {
                o.optInt("accuracyM")
            } else {
                null
            },
            description = o.optString("description"),
            queuedAtEpochMs = o.optLong("queuedAtEpochMs"),
            attempts = o.optInt("attempts", 0),
            photos = photos,
            // Absent or garbage reads as TEST, never a throw (#183): a
            // record written before the key existed is a report that simply
            // was not marked real, and an unrecognised value is the same.
            intent = if (o.optString("intent") == ReportIntent.REAL.wire) {
                ReportIntent.REAL
            } else {
                ReportIntent.TEST
            },
        )
    }

    private fun writeRecord(report: QueuedReport) {
        val o = JSONObject()
            .put("id", report.id)
        report.session?.let { o.put("session", it) }
        o.put("categorySlug", report.categorySlug)
            .put("latitude", report.latitude)
            .put("longitude", report.longitude)
        report.accuracyM?.let { o.put("accuracyM", it) }
        o.put("description", report.description)
            // Always written (#183), explicit either way — the mirror of the
            // wire rule, so a queued report's intent is never left to guess.
            .put("intent", report.intent.wire)
            .put("queuedAtEpochMs", report.queuedAtEpochMs)
            .put("attempts", report.attempts)
        val arr = JSONArray()
        report.photos.forEach { ref ->
            arr.put(
                JSONObject()
                    .put("file", ref.file)
                    .put("name", ref.name)
                    .put("mime", ref.mime)
                    .put("rotationDegrees", ref.rotationDegrees)
                    .put("bytes", ref.bytes),
            )
        }
        o.put("photos", arr)
        writeAtomic(recordFile(report.id), o.toString().toByteArray(Charsets.UTF_8))
    }

    /**
     * Write to a sibling temporary and rename over the target, so a death
     * mid-write leaves the previous file rather than half of the new one (#129).
     */
    private fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("could not commit ${target.name} in the queued report directory")
        }
    }

    private fun isUsableId(id: String): Boolean =
        id.isNotEmpty() && !id.contains('/') && !id.contains('\\') && id != "." && id != ".."
}
