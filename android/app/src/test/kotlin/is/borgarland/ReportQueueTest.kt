package `is`.borgarland

import `is`.borgarland.data.FollowUps
import `is`.borgarland.data.MissingPhoto
import `is`.borgarland.data.QueueFull
import `is`.borgarland.data.ReportDrain
import `is`.borgarland.data.ReportQueue
import `is`.borgarland.net.RelayClient
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The offline queue (#227, decisions 0010, 0011 and 0015), reaching the store
 * through a temporary directory rather than a Context — the same seam
 * `FollowUpsStoreTest` uses, because nothing here needs a device.
 */
class ReportQueueTest {

    private fun root(): File = Files.createTempDirectory("queued-reports").toFile()

    private fun photo(bytes: ByteArray = ByteArray(4096) { it.toByte() }): Photo = Photo(
        bytes = bytes,
        name = "mynd.jpg",
        mime = "image/jpeg",
        rotationDegrees = 0,
    )

    private fun payload(
        id: String? = "a".repeat(32),
        email: String? = null,
        description: String = "rusl við gangstétt",
        photoBytes: ByteArray = ByteArray(4096) { it.toByte() },
        session: String? = "s".repeat(32),
        accuracyM: Int? = 25,
        intent: ReportIntent = ReportIntent.TEST,
    ): Payload = Payload(
        categorySlug = "ruslafotur",
        latitude = 64.1466,
        longitude = -21.9426,
        description = description,
        photos = listOf(photo(photoBytes)),
        email = email,
        reportId = id,
        session = session,
        accuracyM = accuracyM,
        intent = intent,
    )

    @Test
    fun `the bounds are the ones decision 0011 wrote down`() {
        assertEquals(20, ReportQueue.DEFAULT_MAX_REPORTS)
        assertEquals(200L * 1024 * 1024, ReportQueue.DEFAULT_MAX_BYTES)
        val queue = ReportQueue(root())
        assertEquals(20, queue.maxReports)
        assertEquals(200L * 1024 * 1024, queue.maxBytes)
    }

    @Test
    fun `a full queue refuses by count, evicts nothing and writes nothing`() {
        val root = root()
        val queue = ReportQueue(root, maxReports = 2, maxBytes = Long.MAX_VALUE)
        queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        queue.enqueue(payload(id = "b".repeat(32)), queuedAtMs = 2)

        val thrown = assertThrows(QueueFull::class.java) {
            queue.enqueue(payload(id = "c".repeat(32)), queuedAtMs = 3)
        }
        assertEquals(2, thrown.reports)
        assertEquals(2, queue.pending().size)
        assertEquals(listOf("a".repeat(32), "b".repeat(32)), queue.pending().map { it.id })
        assertFalse(File(root, "c".repeat(32)).exists())
    }

    @Test
    fun `a full queue refuses by bytes before the count is reached`() {
        val root = root()
        val queue = ReportQueue(root, maxReports = 20, maxBytes = 8192)
        queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        queue.enqueue(payload(id = "b".repeat(32)), queuedAtMs = 2)

        val thrown = assertThrows(QueueFull::class.java) {
            queue.enqueue(payload(id = "c".repeat(32)), queuedAtMs = 3)
        }
        assertEquals(8192L, thrown.bytes)
        assertEquals(2, queue.pending().size)
        assertFalse(File(root, "c".repeat(32)).exists())
    }

    @Test
    fun `room made by a removal lets the next report in`() {
        val root = root()
        val queue = ReportQueue(root, maxReports = 1, maxBytes = Long.MAX_VALUE)
        val first = queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        assertThrows(QueueFull::class.java) {
            queue.enqueue(payload(id = "b".repeat(32)), queuedAtMs = 2)
        }
        queue.remove(first.id)
        queue.enqueue(payload(id = "b".repeat(32)), queuedAtMs = 2)
        assertEquals(listOf("b".repeat(32)), queue.pending().map { it.id })
    }

    @Test
    fun `enqueueing an id that is already pending returns the entry unchanged`() {
        val queue = ReportQueue(root())
        val bytes = ByteArray(16) { 7 }
        val first = queue.enqueue(
            payload(id = "a".repeat(32), description = "fyrri lýsing", photoBytes = bytes),
            queuedAtMs = 5,
        )
        val again = queue.enqueue(
            payload(id = "a".repeat(32), description = "seinni lýsing"),
            queuedAtMs = 6,
        )
        assertEquals(first, again)
        assertEquals(1, queue.pending().size)
        assertEquals("fyrri lýsing", queue.pending().single().description)
        assertArrayEquals(bytes, queue.payloadFor(first, null).photos.single().bytes)
    }

    @Test
    fun `the payload id is the queue id, and a mint is only the fallback`() {
        val minted = ArrayDeque(listOf("f".repeat(32), "e".repeat(32)))
        val queue = ReportQueue(root(), newId = { minted.removeFirst() })

        val withId = queue.enqueue(payload(id = "cafe".repeat(8)), queuedAtMs = 1)
        assertEquals("cafe".repeat(8), withId.id)

        val withoutId = queue.enqueue(payload(id = null), queuedAtMs = 2)
        assertEquals("f".repeat(32), withoutId.id)
        assertEquals("f".repeat(32), queue.payloadFor(withoutId, null).reportId)
    }

    @Test
    fun `a queued report comes back whole, photograph included`() {
        val queue = ReportQueue(root())
        val bytes = ByteArray(5000) { (it * 31 % 251).toByte() }
        val queued = queue.enqueue(
            payload(id = "d".repeat(32), photoBytes = bytes),
            queuedAtMs = 1234,
        )
        val back = queue.payloadFor(queued, "nafn@example.is")
        assertArrayEquals(bytes, back.photos.single().bytes)
        assertEquals("d".repeat(32), back.reportId)
        assertEquals("s".repeat(32), back.session)
        assertEquals(25, back.accuracyM)
        assertEquals(64.1466, back.latitude, 0.0)
        assertEquals(-21.9426, back.longitude, 0.0)
        assertEquals("rusl við gangstétt", back.description)
        assertEquals("nafn@example.is", back.email)
        assertEquals(5000L, queued.bytes)
        assertEquals(1234L, queued.queuedAtEpochMs)
    }

    @Test
    fun `the persisted record carries no email, by key or by value`() {
        val root = root()
        val queue = ReportQueue(root)
        val address = "einstaklingur@example.is"
        queue.enqueue(payload(id = "a".repeat(32), email = address), queuedAtMs = 1)

        val dir = File(root, "a".repeat(32))
        val text = File(dir, "report.json").readText()
        assertFalse(text.contains("email"))
        assertFalse(text.contains(address))
        val keys = mutableSetOf<String>()
        val parsed = JSONObject(text)
        parsed.keys().forEach { keys.add(it) }
        assertEquals(
            setOf(
                "id", "session", "categorySlug", "latitude", "longitude", "accuracyM",
                "description", "intent", "queuedAtEpochMs", "attempts", "photos",
            ),
            keys,
        )
    }

    @Test
    fun `optional keys are omitted rather than written null`() {
        val root = root()
        val queue = ReportQueue(root)
        queue.enqueue(
            payload(id = "a".repeat(32), session = null, accuracyM = null),
            queuedAtMs = 1,
        )
        val parsed = JSONObject(File(File(root, "a".repeat(32)), "report.json").readText())
        assertFalse(parsed.has("session"))
        assertFalse(parsed.has("accuracyM"))
        val pending = queue.pending().single()
        assertNull(pending.session)
        assertNull(pending.accuracyM)
    }

    @Test
    fun `a record written before the optional keys existed still decodes`() {
        val root = root()
        val dir = File(root, "a".repeat(32)).apply { mkdirs() }
        File(dir, "photo-0").writeBytes(ByteArray(12) { 3 })
        val photoRef = JSONObject()
            .put("file", "photo-0")
            .put("name", "mynd.jpg")
            .put("mime", "image/jpeg")
            .put("rotationDegrees", 0)
        val record = JSONObject()
            .put("id", "a".repeat(32))
            .put("categorySlug", "ruslafotur")
            .put("latitude", 64.14)
            .put("longitude", -21.94)
            .put("description", "eldra eintak")
            .put("queuedAtEpochMs", 99)
            .put("photos", org.json.JSONArray().put(photoRef))
        File(dir, "report.json").writeText(record.toString())

        val pending = ReportQueue(root).pending().single()
        assertNull(pending.session)
        assertNull(pending.accuracyM)
        assertEquals(0, pending.attempts)
        assertEquals(0, pending.photos.single().bytes)
    }

    @Test
    fun `a real intent is frozen at enqueue and round-trips through a fresh instance`() {
        val root = root()
        val queue = ReportQueue(root)
        val queued = queue.enqueue(
            payload(id = "a".repeat(32), intent = ReportIntent.REAL),
            queuedAtMs = 1,
        )
        assertEquals(ReportIntent.REAL, queued.intent)

        // A fresh instance reads the persisted record back; the payload it
        // builds for the drain carries the frozen intent, not the toggle's.
        val reread = ReportQueue(root).pending().single()
        assertEquals(ReportIntent.REAL, reread.intent)
        assertEquals(ReportIntent.REAL, ReportQueue(root).payloadFor(reread, null).intent)
    }

    @Test
    fun `a record with no intent key, or a garbage one, decodes as test and still drains`() {
        val root = root()
        val dir = File(root, "a".repeat(32)).apply { mkdirs() }
        File(dir, "photo-0").writeBytes(ByteArray(12) { 3 })

        fun recordWith(intentValue: String?) {
            val photoRef = JSONObject()
                .put("file", "photo-0")
                .put("name", "mynd.jpg")
                .put("mime", "image/jpeg")
                .put("rotationDegrees", 0)
            val record = JSONObject()
                .put("id", "a".repeat(32))
                .put("categorySlug", "ruslafotur")
                .put("latitude", 64.14)
                .put("longitude", -21.94)
                .put("description", "eldra eintak")
                .put("queuedAtEpochMs", 99)
                .put("photos", org.json.JSONArray().put(photoRef))
            intentValue?.let { record.put("intent", it) }
            File(dir, "report.json").writeText(record.toString())
        }

        // No key at all: a record written before #183 existed.
        recordWith(null)
        val pending = ReportQueue(root).pending().single()
        assertEquals(ReportIntent.TEST, pending.intent)
        assertEquals(ReportIntent.TEST, ReportQueue(root).payloadFor(pending, null).intent)

        // Garbage: never a throw, never silently real either.
        recordWith("yes")
        assertEquals(ReportIntent.TEST, ReportQueue(root).pending().single().intent)
    }

    @Test
    fun `the oldest goes first, and the id breaks a tie on the millisecond`() {
        val queue = ReportQueue(root())
        queue.enqueue(payload(id = "b".repeat(32)), queuedAtMs = 100)
        queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 100)
        queue.enqueue(payload(id = "c".repeat(32)), queuedAtMs = 50)
        assertEquals(
            listOf("c".repeat(32), "a".repeat(32), "b".repeat(32)),
            queue.pending().map { it.id },
        )
    }

    @Test
    fun `attempts are counted on disk and an unknown id is silent`() {
        val root = root()
        val queue = ReportQueue(root)
        val queued = queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        queue.recordAttempt(queued.id)
        queue.recordAttempt(queued.id)
        queue.recordAttempt("z".repeat(32))
        // A fresh instance over the same directory: the count survived a restart.
        assertEquals(2, ReportQueue(root).pending().single().attempts)
    }

    @Test
    fun `removal takes the photograph with it, and a traversal id removes nothing`() {
        val root = root()
        val queue = ReportQueue(root)
        val queued = queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        val outside = File(root.parentFile, "outside-the-queue.txt").apply {
            writeText("heilt")
        }
        queue.remove("../${outside.name}")
        queue.remove("..")
        queue.remove("")
        assertTrue(outside.exists())
        assertEquals(listOf(queued.id), queue.pending().map { it.id })

        queue.remove(queued.id)
        assertFalse(File(root, queued.id).exists())
        assertTrue(queue.pending().isEmpty())
        queue.remove(queued.id)
    }

    @Test
    fun `an unreadable entry is skipped, counted, and takes nothing else down`() {
        val root = root()
        val queue = ReportQueue(root)
        queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        val corrupt = File(root, "b".repeat(32)).apply { mkdirs() }
        File(corrupt, "report.json").writeText("{ þetta er ekki json")

        assertEquals(listOf("a".repeat(32)), queue.pending().map { it.id })
        assertEquals(1, queue.unreadableCount())
    }

    @Test
    fun `temporary garbage is invisible rather than unreadable, and no tmp survives a write`() {
        val root = root()
        val queue = ReportQueue(root)
        File(root, "stray.tmp").writeText("rusl")
        val tmpDir = File(root, "junk.tmp").apply { mkdirs() }
        File(tmpDir, "report.json.tmp").writeText("{ rusl")

        queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        assertEquals(listOf("a".repeat(32)), queue.pending().map { it.id })
        assertEquals(0, queue.unreadableCount())

        val leftovers = root.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".tmp") && it.path != File(root, "stray.tmp").path }
            .filter { it.path != File(tmpDir, "report.json.tmp").path }
            .toList()
        assertEquals(emptyList<File>(), leftovers)
    }

    @Test
    fun `a failed enqueue leaves no half-written entry behind`() {
        val root = root()
        // A plain file where the report directory must go: creating it fails.
        File(root, "a".repeat(32)).writeText("lokar dyr")
        val queue = ReportQueue(root)
        assertThrows(Exception::class.java) {
            queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        }
        assertTrue(queue.pending().isEmpty())
        assertEquals(0, queue.unreadableCount())
    }

    @Test
    fun `discard all deletes every entry including the unreadable one`() {
        val root = root()
        val queue = ReportQueue(root)
        queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        val corrupt = File(root, "b".repeat(32)).apply { mkdirs() }
        File(corrupt, "report.json").writeText("{ ekki json")
        assertEquals(1, queue.unreadableCount())

        queue.discardAll()
        assertTrue(queue.pending().isEmpty())
        assertEquals(0, queue.unreadableCount())
        assertFalse(File(root, "b".repeat(32)).exists())
    }

    @Test
    fun `a report whose photograph is gone says so instead of returning half of it`() {
        val root = root()
        val queue = ReportQueue(root)
        val queued = queue.enqueue(payload(id = "a".repeat(32)), queuedAtMs = 1)
        File(File(root, queued.id), "photo-0").delete()
        val thrown = assertThrows(MissingPhoto::class.java) {
            queue.payloadFor(queued, null)
        }
        assertEquals("photo-0", thrown.file)
    }
}

class ReportDrainTest {

    private fun root(): File = Files.createTempDirectory("queued-reports-drain").toFile()

    private fun payload(id: String): Payload = Payload(
        categorySlug = "ruslafotur",
        latitude = 64.1466,
        longitude = -21.9426,
        description = "rusl",
        photos = listOf(Photo(ByteArray(64) { 1 }, "mynd.jpg", "image/jpeg", 0)),
        reportId = id,
    )

    private fun result(status: Int, ok: Boolean = status in 200..299): RelayClient.Result =
        RelayClient.Result(ok = ok, status = status, body = "")

    @Test
    fun `a waiting answer retains the report, counts the attempt and stops the line`() {
        val root = root()
        val queue = ReportQueue(root)
        queue.enqueue(payload("a".repeat(32)), queuedAtMs = 1)
        queue.enqueue(payload("b".repeat(32)), queuedAtMs = 2)
        val sent = mutableListOf<String>()
        val drain = ReportDrain(
            queue = queue,
            emailProvider = { null },
            sender = { p ->
                sent.add(p.reportId.orEmpty())
                result(503, ok = false)
            },
        )
        drain.drain()

        // The second report was never attempted: nothing overtakes the first.
        assertEquals(listOf("a".repeat(32)), sent)
        val pending = queue.pending()
        assertEquals(listOf("a".repeat(32), "b".repeat(32)), pending.map { it.id })
        assertEquals(1, pending.first().attempts)
        assertEquals(0, pending.last().attempts)
    }

    @Test
    fun `a sent report is recorded as a follow-up, removed, and the line continues`() {
        val queue = ReportQueue(root())
        val followUpsDir = Files.createTempDirectory("follow-ups").toFile()
        queue.enqueue(payload("a".repeat(32)), queuedAtMs = 2)
        queue.enqueue(payload("b".repeat(32)), queuedAtMs = 1)
        val seen = mutableListOf<String>()
        val drain = ReportDrain(
            queue = queue,
            emailProvider = { null },
            sender = { p ->
                seen.add(p.reportId.orEmpty())
                result(201)
            },
            onSent = { report ->
                FollowUps.record(followUpsDir, report.id, report.categorySlug, 1000L)
            },
        )
        drain.drain()

        assertEquals(listOf("b".repeat(32), "a".repeat(32)), seen)
        assertTrue(queue.pending().isEmpty())
        assertEquals(2, FollowUps.counts(followUpsDir).first)
    }

    @Test
    fun `a refused report leaves the queue, is not a follow-up, and the line continues`() {
        val queue = ReportQueue(root())
        queue.enqueue(payload("a".repeat(32)), queuedAtMs = 1)
        queue.enqueue(payload("b".repeat(32)), queuedAtMs = 2)
        val sentIds = mutableListOf<String>()
        val drain = ReportDrain(
            queue = queue,
            emailProvider = { null },
            sender = { p ->
                if (p.reportId == "a".repeat(32)) result(400, ok = false) else result(200)
            },
            onSent = { sentIds.add(it.id) },
        )
        drain.drain()

        assertTrue(queue.pending().isEmpty())
        assertEquals(listOf("b".repeat(32)), sentIds)
    }

    @Test
    fun `a report with a missing photograph is dropped and the line continues`() {
        val root = root()
        val queue = ReportQueue(root)
        queue.enqueue(payload("a".repeat(32)), queuedAtMs = 1)
        queue.enqueue(payload("b".repeat(32)), queuedAtMs = 2)
        File(File(root, "a".repeat(32)), "photo-0").delete()
        val sent = mutableListOf<String>()
        val dropped = mutableListOf<String>()
        val drain = ReportDrain(
            queue = queue,
            emailProvider = { null },
            sender = { p ->
                sent.add(p.reportId.orEmpty())
                result(200)
            },
            onMissingPhoto = { dropped.add(it.id) },
        )
        drain.drain()

        assertEquals(listOf("b".repeat(32)), sent)
        assertEquals(listOf("a".repeat(32)), dropped)
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun `the drain sends to the address the phone holds now, not the one from enqueue`() {
        val queue = ReportQueue(root())
        queue.enqueue(payload("a".repeat(32)), queuedAtMs = 1)
        var address: String? = "gamla@example.is"
        val seenEmails = mutableListOf<String?>()
        val drain = ReportDrain(
            queue = queue,
            emailProvider = { address },
            sender = { p ->
                seenEmails.add(p.email)
                result(503, ok = false)
            },
        )
        address = "nýja@example.is"
        drain.drain()
        assertEquals(listOf("nýja@example.is"), seenEmails)
    }

    @Test
    fun `a drain already running makes a second one a no-op`() {
        val queue = ReportQueue(root())
        queue.enqueue(payload("a".repeat(32)), queuedAtMs = 1)
        val sent = mutableListOf<String>()
        lateinit var drain: ReportDrain
        drain = ReportDrain(
            queue = queue,
            emailProvider = { null },
            sender = { p ->
                sent.add(p.reportId.orEmpty())
                // Re-entering mid-send must not send the same report a second time.
                drain.drain()
                result(200)
            },
        )
        drain.drain()
        assertEquals(listOf("a".repeat(32)), sent)
        assertTrue(queue.pending().isEmpty())
    }
}
