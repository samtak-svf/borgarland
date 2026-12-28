package `is`.borgarland.data

import `is`.borgarland.Payload
import `is`.borgarland.net.RelayClient
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sends what is waiting in the queue, oldest first (#227), as a plain unit a
 * JVM test can drive with a fake sender — the same split the follow-up store
 * uses, because the view model needs a Context and a test must not.
 *
 * The rules are the iOS drain's, and each is load-bearing:
 *
 * - One drain at a time. A second call while one is running is a no-op, so
 *   the send press, a resume and a network-back callback may all ask at once.
 * - `recordAttempt` before the send, so the count on disk is honest even if
 *   the process dies in the attempt.
 * - SENT and REFUSED both leave the queue — the relay took it, or read it and
 *   refused it, and the same bytes would be refused again — and the line
 *   continues to the next report. SENT is also recorded for the follow-up
 *   question, through [onSent]; REFUSED is not.
 * - WAITING stops the line. The report stays, and nothing behind it goes
 *   first: the order they were filed in is the order they are owed.
 * - A report whose photograph is gone can never be built, so it leaves the
 *   queue and the line continues; left alone it would sit at the head forever.
 *
 * The `handled` set is not bookkeeping for its own sake: a removal that
 * failed would leave the same entry at the head, and without it the loop
 * would take it again forever.
 */
class ReportDrain(
    private val queue: ReportQueue,
    /** The address from the phone, read at send time (decision 0015). */
    private val emailProvider: () -> String?,
    private val sender: (Payload) -> RelayClient.Result,
    /** A report the relay took. The view model records the follow-up here. */
    private val onSent: (QueuedReport) -> Unit = {},
    /** Fired before each attempt, for the telemetry around it. */
    private val onAttemptStart: (QueuedReport, Payload) -> Unit = { _, _ -> },
    /** Fired after each attempt, with how long it took. */
    private val onAttempt: (
        report: QueuedReport,
        payload: Payload,
        result: RelayClient.Result,
        disposition: RelayDisposition,
        elapsedMs: Int,
    ) -> Unit = { _, _, _, _, _ -> },
    /** A report dropped because its photograph bytes are gone. */
    private val onMissingPhoto: (QueuedReport) -> Unit = {},
) {
    private val running = AtomicBoolean(false)

    val isDraining: Boolean get() = running.get()

    fun drain() {
        if (!running.compareAndSet(false, true)) return
        try {
            val handled = mutableSetOf<String>()
            while (true) {
                val report = queue.pending().firstOrNull { it.id !in handled } ?: break
                handled.add(report.id)
                val payload = try {
                    queue.payloadFor(report, emailProvider())
                } catch (e: MissingPhoto) {
                    queue.remove(report.id)
                    runCatching { onMissingPhoto(report) }
                    continue
                }
                queue.recordAttempt(report.id)
                runCatching { onAttemptStart(report, payload) }
                val startedAt = System.currentTimeMillis()
                val result = runCatching { sender(payload) }.getOrElse { error ->
                    RelayClient.Result(
                        ok = false,
                        status = 0,
                        body = error.message ?: error.javaClass.simpleName,
                        failure = RelayClient.Failure.OTHER,
                    )
                }
                val elapsedMs = maxOf(0, (System.currentTimeMillis() - startedAt).toInt())
                val disposition = RelayDisposition.of(result.status, result.ok)
                runCatching { onAttempt(report, payload, result, disposition, elapsedMs) }
                when (disposition) {
                    RelayDisposition.SENT -> {
                        runCatching { onSent(report) }
                        queue.remove(report.id)
                    }
                    RelayDisposition.REFUSED -> queue.remove(report.id)
                    RelayDisposition.WAITING -> break
                }
            }
        } finally {
            running.set(false)
        }
    }
}
