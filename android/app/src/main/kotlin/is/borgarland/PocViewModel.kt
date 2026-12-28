package `is`.borgarland

import android.app.Application
import android.content.Context
import android.location.LocationManager
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import `is`.borgarland.photo.PhotoUpload
import `is`.borgarland.net.RelayClient
import `is`.borgarland.net.Telemetry
import `is`.borgarland.net.TelemetryEvent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import `is`.borgarland.data.Category
import `is`.borgarland.data.ContactDetails
import `is`.borgarland.data.Facts
import `is`.borgarland.data.FollowUps
import `is`.borgarland.data.GallerySaver
import `is`.borgarland.data.Settings
import `is`.borgarland.data.StorageAsks
import `is`.borgarland.data.CategoryLabels
import `is`.borgarland.data.CategoryLabelsFile
import `is`.borgarland.data.FactsFile
import `is`.borgarland.data.LocationPermission
import `is`.borgarland.data.QueueFull
import `is`.borgarland.data.RelayDisposition
import `is`.borgarland.data.RelayOutcome
import `is`.borgarland.data.RelayOutcomes
import `is`.borgarland.data.RelayOutcomesFile
import `is`.borgarland.data.RelayRequest
import `is`.borgarland.data.RelayRequestFile
import `is`.borgarland.data.ReportDrain
import `is`.borgarland.data.ReportQueue
import `is`.borgarland.exif.ExifGps
import `is`.borgarland.location.DeviceFix
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.max
import kotlin.math.roundToInt

sealed interface Screen {
    /**
     * Shown once, on the first launch, and never again once the phone holds an
     * address (#163). Not on the path to a report: the report flow still opens
     * on the camera, which is what AGENTS.md means by the camera being the
     * entry point.
     */
    data object Onboarding : Screen

    data object Camera : Screen

    data object Details : Screen

    data object Summary : Screen
}

data class Coordinate(val lat: Double, val lng: Double)

/**
 * What the person is told about a relay answer, and the answer itself.
 *
 * Both, not either: the sentence is what the screen leads with, and the relay's
 * own body stays reachable behind a control they open on purpose. The readout
 * was right for a proof of concept driven by the people who wrote it; the
 * defect was that it was the ONLY thing anyone was shown (#77).
 */
data class SendOutcome(
    /**
     * Our sentence, or null when data/relay-outcomes.json is not in the assets
     * to say it. The screen then shows the relay's own answer alone, which is
     * exactly what it did before this issue.
     */
    val outcome: RelayOutcome?,
    /** The relay's answer, verbatim, status line included. */
    val raw: String,
    val status: Int,
    val ok: Boolean,
)

data class PocUiState(
    val screen: Screen = Screen.Camera,
    val factsError: String? = null,
    val categories: List<Category> = emptyList(),
    /**
     * What to SHOW for each slug, and the optional line under it. Resolved in
     * the model so the screen never has to know that an override exists (#40).
     */
    val categoryDisplay: Map<String, String> = emptyMap(),
    val categoryHelp: Map<String, String> = emptyMap(),
    val descriptionMaxLength: Int = 2500,
    val photo: Photo? = null,
    val photoError: String? = null,
    val coordinate: Coordinate? = null,
    val locationSource: String? = null,
    val locating: Boolean = false,
    val needsLocationPermission: Boolean = false,
    /**
     * The permission is denied for good, not merely unanswered. The difference
     * decides which way out the screen offers, because Android does not show
     * the dialog again once someone has refused twice and only app settings
     * can undo it (#76).
     */
    val locationDenied: Boolean = false,
    val locationError: String? = null,
    val selectedSlug: String? = null,
    val description: String = "",
    /**
     * Where the city will send its confirmation (#163). Read from the device
     * at startup, so somebody who has filed before finds it already there.
     */
    val email: String = "",
    /**
     * Whether that address is one we will send with. Resolved here rather than
     * on the screen for the same reason `categoryDisplay` is: the rule lives
     * in data/ContactDetails.kt, and a screen that re-implemented it would be
     * a second rule that can disagree with the first.
     */
    val emailValid: Boolean = false,
    /**
     * Whether captured photographs are also saved to the device gallery
     * (#179). Device state, default ON, kept in data/Settings.kt — never part
     * of a report, and the relay learns nothing about it.
     */
    val saveToGallery: Boolean = true,
    /**
     * Whether THIS report was meant for real (#183): the summary screen's
     * toggle, default off. Per-report state, deliberately unlike
     * `saveToGallery` — it is part of the report being filed, not device
     * state, so it is never written to Settings and a new report starts
     * from false again. It informs the operator only (decision 0017).
     */
    val realReport: Boolean = false,
    /**
     * The toggle cannot lie: on API 26–28 the save needs WRITE_EXTERNAL_STORAGE,
     * and once that has been asked and refused the platform will not show the
     * dialog again — only app settings can undo it (#76's distinction, applied
     * to #179). True exactly when the save is wanted but can never happen, so
     * the screen offers the settings exit instead of a switch that sits on
     * "saving" while nothing is saved. On API 29+ there is no permission and
     * this is always false.
     */
    val galleryBlocked: Boolean = false,
    val outOfBounds: Boolean = false,
    val sending: Boolean = false,
    val sendOutcome: SendOutcome? = null,
    /**
     * What is happening to THIS report when the relay has not answered: it is
     * waiting for a network, was discarded, or its photograph is gone. Separate
     * from `sendOutcome`, which only exists once the relay has answered (#227).
     */
    val deliveryNote: String? = null,
    /**
     * How many reports are on the phone waiting to be sent, this one included.
     * The camera screen shows it, because after starting over that is the only
     * place a waiting report is visible at all (#227).
     */
    val queuedCount: Int = 0,
    /**
     * Whether the report THIS screen is about is still waiting. Drives the
     * discard control on the summary screen (#227).
     */
    val currentReportIsQueued: Boolean = false,
    /**
     * A report this phone filed long enough ago to ask about (#57, decision
     * 0013). Null almost always: it is one question, once, about one report.
     */
    val followUp: FollowUps.Pending? = null,
)

/**
 * Camera first, coordinate guarded, category and description chosen by a
 * person, payload shown and never sent. The facts file is loaded from assets
 * at startup; if it is missing or unparseable the app says so instead of
 * inventing the category list.
 */
class PocViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(PocUiState())
    val state: StateFlow<PocUiState> = _state

    init {
        // The save toggle's honest state at startup, both halves of it.
        //
        // The SWITCH is read from the stored setting, which Android was not
        // doing: `saveToGallery` defaulted to true on every launch while the
        // save path read the real value from `Settings`, so somebody who
        // turned it off came back to a switch showing on and a photograph
        // that was correctly not being saved. iOS has always read the setting
        // here (`ReportModel`), so this was one-sided and the parity file did
        // not catch it — the capability is detected on the saver type, not on
        // where the switch gets its value.
        //
        // The BLOCK is the API 26-28 permission refused for good. On API 29+
        // there is no permission to refuse and it stays false.
        val saved = runCatching { Settings.saveToGallery(getApplication<Application>()) }
            .getOrDefault(_state.value.saveToGallery)
        _state.update { it.copy(saveToGallery = saved, galleryBlocked = galleryBlockedNow(saved)) }
    }

    /**
     * The ONE place the gallery block is computed (#201). It had two copies
     * that disagreed about whether the switch mattered, and a third caller was
     * about to be added, which is the point at which a predicate wants a name.
     *
     * Only API 26-28 can block the gallery save: `WRITE_EXTERNAL_STORAGE`
     * refused for good. On API 29+ there is no permission to refuse, so this
     * is closed false there and the switch is always honourable.
     */
    private fun galleryBlockedNow(save: Boolean): Boolean {
        if (!save || Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return false
        val app = getApplication<Application>()
        val granted = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        return StorageAsks.asked(app) && !granted
    }

    /**
     * The permission launcher has answered (#201). This is the moment the
     * state actually changes, and until now nothing recomputed here: a denial
     * left the Details caption claiming the photograph was saved for the whole
     * Activity lifetime, surviving rotation and a second capture, and only a
     * toggle touch or a process restart corrected it.
     *
     * Called on grant as well as denial. A grant clears a block that a
     * previous refusal had set, which is the same screen telling the same
     * truth in the other direction.
     */
    fun onStoragePermissionResult() {
        _state.update { it.copy(galleryBlocked = galleryBlockedNow(it.saveToGallery)) }
    }

    private var facts: FactsFile? = null

    // Our own words for a category, where the city's are wrong for a walker
    // (#40). Optional on purpose: a missing or unreadable file falls back to
    // the city's names, which is a degraded picker rather than a dead app. The
    // facts file is the one that stops everything, because without it there
    // are no categories at all.
    private var categoryLabels: CategoryLabelsFile? = null

    // The relay request contract, from the same assets copy the facts file
    // uses. Sending is impossible without it: RelayClient writes parts under
    // exactly the names this file carries.
    private var relayRequest: RelayRequestFile? = null

    // Our sentences for what the relay answered (#77). Null when the file is
    // missing from the assets, which costs the sentence and nothing else.
    private var relayOutcomes: RelayOutcomesFile? = null

    /**
     * When the current photo was captured — the start of the location step.
     * The telemetry channel's `elapsedMs` for the location and category
     * events measures from here (data/relay-events.json).
     */
    private var photoCapturedAtMs: Long? = null

    /**
     * The bytes the CAMERA produced, kept beside the upload copy because two
     * callers want different things and since #2 they are no longer the same
     * bytes.
     *
     * `state.photo.bytes` is what goes on the wire: bounded in size and
     * re-encoded, which is what strips its metadata. The gallery is the other
     * record, and decision 0018 is that the saved copy is byte-faithful to
     * what the camera produced. So the save that runs at capture time reads
     * the capture, and the DEFERRED save — the one the camera screen calls
     * after WRITE_EXTERNAL_STORAGE is granted on API 26–28, by which point the
     * capture is long gone — reads this. Reading `state.photo.bytes` there
     * would put a rescaled, re-encoded copy in the gallery and make 0018 false
     * on exactly one API range: the one the emulator and the A71 cannot
     * exercise, because both are API 29+ and neither asks for the permission.
     */
    private var capturedBytes: ByteArray? = null

    /**
     * How wrong the device fix behind the coordinate on screen might be, in
     * whole metres (#223). Kept beside the coordinate for the same reason
     * [capturedBytes] is kept beside the upload copy: the telemetry event and
     * the report are built at different moments from different places, and the
     * value has to survive from the first to the second.
     *
     * Null when the coordinate came from the photograph's EXIF — which carries
     * no radius at all (decision 0023, point 4) — and that null is sent as no
     * part rather than as a zero.
     */
    private var locationAccuracyM: Int? = null

    /**
     * The id of the report on screen, generated once and kept until the walk
     * starts over (#88). Pressing send a second time therefore sends the SAME
     * id, and the relay answers with the row it already has instead of storing
     * a second one. A tester filed the same ábending twice on 2026-08-23
     * because the screen never said the first one had worked; this is the half
     * of that fix which does not depend on anybody reading the screen.
     */
    private var currentReportId: String? = null

    /**
     * Reports that have not reached the relay yet, on disk (#227). Everything a
     * person files goes in here BEFORE it is sent, so losing the network cannot
     * lose the report (#227), as on iOS.
     */
    private val reportQueue: ReportQueue = ReportQueue.forContext(application)

    /** The one delivery in flight, or null. One at a time, always. */
    private var deliveryJob: Job? = null
    private val deliveryLock = Any()

    /**
     * The drain, wired to this screen's telemetry and its follow-up record.
     * The address it sends with is read from the phone at drain time
     * (decision 0015), never off the queued record.
     */
    private val drain: ReportDrain = ReportDrain(
        queue = reportQueue,
        emailProvider = {
            ContactDetails.read(getApplication<Application>())
                ?.let { ContactDetails.normalise(it) }
                ?.ifEmpty { null }
        },
        sender = { payload ->
            val contract = relayRequest
            if (contract == null) {
                RelayClient.Result(ok = false, status = 0, body = "relay-request.json vantar")
            } else {
                RelayClient.send(payload, contract)
            }
        },
        onSent = { report ->
            runCatching {
                FollowUps.record(
                    getApplication<Application>(),
                    report.id,
                    report.categorySlug,
                    System.currentTimeMillis(),
                )
            }
        },
        onAttemptStart = { _, _ -> Telemetry.shared.track(TelemetryEvent.SendStarted) },
        onAttempt = { report, _, result, disposition, elapsedMs ->
            trackSendResult(result, elapsedMs)
            // A natural end point: the events around the report send go now.
            Telemetry.shared.flush()
            renderAttempt(result, disposition, report.id, queuedPath = true)
        },
        onMissingPhoto = { report ->
            if (report.id == currentReportId) {
                currentReportId = null
                _state.update {
                    it.copy(
                        currentReportIsQueued = false,
                        sendOutcome = null,
                        deliveryNote = "Myndin fannst ekki lengur í símanum, svo ekki var hægt að senda ábendinguna. Taktu nýja mynd.",
                    )
                }
            }
        },
    )

    /**
     * Outlives the screen, unlike viewModelScope. Only the outcome delivery
     * uses it, and only because losing an answer to a Back press is the exact
     * failure #129 is about.
     */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        val text = runCatching {
            getApplication<Application>().assets.open("reykjavik-form.json")
                .bufferedReader().use { it.readText() }
        }.getOrNull()
        val parsed = text?.let { runCatching { Facts.parse(it) }.getOrNull() }
        val relayText = runCatching {
            getApplication<Application>().assets.open("relay-request.json")
                .bufferedReader().use { it.readText() }
        }.getOrNull()
        relayRequest = relayText?.let { runCatching { RelayRequest.parse(it) }.getOrNull() }
        val labelsText = runCatching {
            getApplication<Application>().assets.open("category-labels.json")
                .bufferedReader().use { it.readText() }
        }.getOrNull()
        categoryLabels = labelsText?.let { runCatching { CategoryLabels.parse(it) }.getOrNull() }
        val outcomesText = runCatching {
            getApplication<Application>().assets.open("relay-outcomes.json")
                .bufferedReader().use { it.readText() }
        }.getOrNull()
        relayOutcomes = outcomesText?.let { runCatching { RelayOutcomes.parse(it) }.getOrNull() }
        if (parsed == null) {
            _state.update {
                it.copy(factsError = "reykjavik-form.json vantar eða er ólæsilegt í assets. Ekki er hægt að halda áfram.")
            }
        } else {
            facts = parsed
            _state.update {
                it.copy(
                    categories = parsed.categories,
                    categoryDisplay = parsed.categories.associate {
                        it.slug to CategoryLabels.display(it, categoryLabels)
                    },
                    categoryHelp = parsed.categories.mapNotNull { c ->
                        CategoryLabels.help(c, categoryLabels)?.let { c.slug to it }
                    }.toMap(),
                    descriptionMaxLength = parsed.fields.description.maxLength,
                )
            }
        }

        // The address the city answers to, from the last time somebody typed
        // one on this phone (#163). Absent on a fresh install, which is the
        // one walk where it has to be asked for.
        val storedEmail = runCatching { ContactDetails.read(getApplication()) }.getOrNull()
        _state.update {
            it.copy(
                email = storedEmail.orEmpty(),
                emailValid = storedEmail != null && ContactDetails.isValid(storedEmail),
                // A phone with no address is a phone that has not been asked
                // yet. Everything else starts where it always did. Not gated on
                // factsError: a missing facts file is shown by MainActivity
                // over whatever screen this is, and asking for the address is
                // still the right first thing.
                screen = if (storedEmail == null) Screen.Onboarding else it.screen,
            )
        }

        // No app-opened here, deliberately (#70). This init runs once per
        // ViewModel, and a ViewModel is cleared when its Activity finishes —
        // Back, a swipe out of recents — while the process, and with it the
        // telemetry session, carries on. Emitting here therefore emitted twice
        // in one session. The event marks the start of a session, and a
        // session is a process, so BorgarlandApplication.onCreate owns it.

        // Is there a report old enough to ask about (#57)? Reading a small
        // local file, so it is safe here; a failure must never stop the app
        // from doing the thing it is for, which is filing a report.
        refreshFollowUp()

        // Reports waiting from an earlier launch (#227), so the camera screen
        // can say something is waiting before anyone presses anything.
        refreshQueuedCount()

        // Anything the person answered that the relay never heard (#129).
        deliverOutcomes()
    }

    /**
     * The answer to "was it fixed?", posted against a report id this phone
     * generated itself (#57, decision 0013).
     *
     * The answer is WRITTEN DOWN before it is sent, and kept until the relay
     * confirms (#129). The first version marked the report asked and then fired
     * the post into a coroutine whose result it discarded, on the reasoning
     * that an answer is worth more than the delivery of it. That was wrong for
     * this feature: the delivery IS the feature, because the relay exists to
     * collect this one bit. Any failure at answer time -- outdoors, mobile
     * data, or simply pressing Back before the request finished -- lost the
     * answer with no retry and no trace on either side.
     */
    fun answerFollowUp(fixed: Boolean) {
        val pending = _state.value.followUp ?: return
        _state.update { it.copy(followUp = null) }
        val ctx = getApplication<Application>()
        runCatching { FollowUps.markAnswered(ctx, pending.id, fixed) }
        deliverOutcomes()
    }

    /**
     * Dismissed without answering. Still marked asked: somebody who ignores
     * the question has answered it, and asking again is a nag. Nothing is
     * queued, because there is nothing to tell the relay.
     */
    fun dismissFollowUp() {
        val pending = _state.value.followUp ?: return
        _state.update { it.copy(followUp = null) }
        runCatching { FollowUps.markDismissed(getApplication<Application>(), pending.id) }
    }

    /**
     * Send any answers the relay has not accepted yet, and stop retrying each
     * one only when it does.
     *
     * Deliberately NOT tied to viewModelScope: that scope is cancelled when the
     * Activity finishes, so answering and immediately pressing Back killed the
     * in-flight post (#129). The work is short, idempotent on the relay side
     * (setOutcome is an UPDATE keyed by id) and safe to repeat, so it runs on a
     * scope that outlives the screen.
     */
    fun deliverOutcomes() {
        val ctx = getApplication<Application>()
        appScope.launch {
            val queued = withContext(Dispatchers.IO) {
                runCatching { FollowUps.unposted(ctx) }.getOrDefault(emptyList())
            }
            queued.forEach { pending ->
                val result = withContext(Dispatchers.IO) {
                    runCatching { RelayClient.postOutcome(pending.id, pending.fixed) }.getOrNull()
                }
                // 404 means the relay has no such row, so retrying forever
                // cannot help; treat it as delivered rather than as a queue
                // that never drains. Anything else is retried next launch.
                if (result != null && (result.ok || result.status == 404)) {
                    withContext(Dispatchers.IO) {
                        runCatching { FollowUps.markPosted(ctx, pending.id) }
                    }
                }
            }
        }
    }

    /** How many reports are waiting, and whether the one on screen is among them. */
    private fun refreshQueuedCount() {
        val pending = runCatching { reportQueue.pending() }.getOrDefault(emptyList())
        val current = currentReportId
        _state.update {
            it.copy(
                queuedCount = pending.size,
                currentReportIsQueued = current != null && pending.any { report -> report.id == current },
            )
        }
    }

    /**
     * Sends what is waiting, oldest first (#227). Safe to call from anywhere
     * and as often as anything likes — the send press, a resume, the camera's
     * send-now button and the network-back callback: a delivery already in
     * flight makes this a no-op, so two deliveries never run at once.
     */
    fun deliverQueued() {
        if (relayRequest == null) return
        synchronized(deliveryLock) {
            if (deliveryJob?.isActive == true) return
            if (runCatching { reportQueue.pending() }.getOrDefault(emptyList()).isEmpty()) {
                _state.update { it.copy(sending = false) }
                refreshQueuedCount()
                return
            }
            _state.update { it.copy(sending = true) }
            deliveryJob = viewModelScope.launch {
                withContext(Dispatchers.IO) { drain.drain() }
                _state.update { it.copy(sending = false) }
                refreshQueuedCount()
            }
        }
    }

    /**
     * Throws away the report the screen is about. The one deliberate way a
     * report leaves the queue without ever reaching the relay, so it is
     * spelled out in the interface rather than implied by leaving a screen.
     */
    fun discardCurrentReport() {
        val id = currentReportId ?: return
        runCatching { reportQueue.remove(id) }
        currentReportId = null
        _state.update {
            it.copy(
                currentReportIsQueued = false,
                deliveryNote = "Ábendingunni var eytt úr símanum og hún verður ekki send.",
            )
        }
        refreshQueuedCount()
    }

    /**
     * Throws away everything waiting, including entries the listing cannot
     * read (#227). Reached from the camera screen, where the count is the
     * only thing visible.
     */
    fun discardAllQueued() {
        runCatching { reportQueue.discardAll() }
        currentReportId = null
        _state.update { it.copy(currentReportIsQueued = false) }
        refreshQueuedCount()
    }

    /** The telemetry around one attempt's answer, shared by both send paths. */
    private fun trackSendResult(result: RelayClient.Result, elapsedMs: Int) {
        if (result.status != 0) {
            // The relay answered, whatever the status: the send completed.
            Telemetry.shared.track(TelemetryEvent.SendResult(elapsedMs, result.status, result.ok))
        } else {
            val reason = result.failure?.let {
                when (it) {
                    RelayClient.Failure.CONNECTION -> TelemetryEvent.SendFailure.CONNECTION
                    RelayClient.Failure.TIMEOUT -> TelemetryEvent.SendFailure.TIMEOUT
                    RelayClient.Failure.ENCODING -> TelemetryEvent.SendFailure.ENCODING
                    RelayClient.Failure.OTHER -> TelemetryEvent.SendFailure.OTHER
                }
            } ?: TelemetryEvent.SendFailure.OTHER
            Telemetry.shared.track(TelemetryEvent.SendFailed(elapsedMs, reason))
        }
    }

    /**
     * Writes an attempt's outcome to the screen, but only for the report the
     * screen is about. A queued report from an earlier walk finishing while
     * someone is looking at a new one must not answer for it (#227).
     */
    private fun renderAttempt(
        result: RelayClient.Result,
        disposition: RelayDisposition,
        attemptId: String,
        queuedPath: Boolean,
    ) {
        if (attemptId != currentReportId) return
        _state.update { state ->
            when (disposition) {
                RelayDisposition.SENT, RelayDisposition.REFUSED -> state.copy(
                    currentReportIsQueued = false,
                    deliveryNote = null,
                    sendOutcome = SendOutcome(
                        outcome = RelayOutcomes.sentence(result.status, result.body, relayOutcomes),
                        raw = if (result.status == 0) {
                            "${RelayClient.BASE_URL}: ${result.body}"
                        } else {
                            "HTTP ${result.status}\n${result.body}"
                        },
                        status = result.status,
                        ok = result.ok,
                    ),
                )
                RelayDisposition.WAITING -> state.copy(
                    sendOutcome = null,
                    // Only the queued path may promise that it waits. On the
                    // fallback path the report was never written down, nothing
                    // retries it, and saying otherwise is the assurance that
                    // makes somebody leave the screen and lose it.
                    deliveryNote = if (queuedPath) {
                        "Ekki náðist samband við þjónustu Borgarlands. Ábendingin bíður í símanum og fer af stað um leið og netið kemur aftur."
                    } else {
                        "Ekki náðist samband við þjónustu Borgarlands, og ekki tókst að geyma ábendinguna í símanum. Hún bíður ekki, svo ekki loka appinu: reyndu að senda aftur."
                    },
                )
            }
        }
    }

    /**
     * Re-read whether a report has become due. `init` alone was not enough
     * (#129): a ViewModel is cleared when its Activity FINISHES, not when the
     * app is backgrounded, so a phone kept in use could carry a ViewModel
     * created before the fourteenth day for days afterwards and never ask.
     * Called on every resume.
     */
    fun refreshFollowUp() {
        if (_state.value.followUp != null) return
        val pending = runCatching {
            FollowUps.due(getApplication<Application>(), System.currentTimeMillis())
        }.getOrNull() ?: return
        _state.update { it.copy(followUp = pending) }
    }

    /**
     * Whole milliseconds since the current photo was captured; 0 when there
     * is no photo, which callers only hit in paths where one exists.
     */
    private fun elapsedSincePhoto(): Int {
        val start = photoCapturedAtMs ?: return 0
        return max(0, (System.currentTimeMillis() - start).toInt())
    }

    /**
     * Whether any location provider is enabled at all — the contract's
     * timeout/unavailable split for a failed fix.
     */
    private fun locationServicesEnabled(): Boolean {
        val manager = getApplication<Application>().getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        return manager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true ||
            manager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
    }

    fun onPhotoCaptured(bytes: ByteArray, rotationDegrees: Int, captureElapsedMs: Int) {
        // The coordinate comes out of the ORIGINAL bytes, before anything
        // rewrites them (#2). Two reasons, and both are load-bearing: the EXIF
        // GPS block is what a picked photo is located by, and `PhotoUpload`
        // re-encodes through the platform's JPEG encoder, which writes none of
        // that metadata. Read it after the rescale and there is nothing there.
        val gps = ExifGps.read(bytes)

        // What goes on the wire: bounded in size, and carrying none of the
        // photograph's metadata beyond the pixels. The gallery keeps the
        // original — decision 0018 — so this is a second copy, not a
        // replacement.
        //
        // Wrapped, not merely null-checked: `prepare` answers null for bytes it
        // cannot decode, and this also catches anything it throws. A report
        // with a photograph the city might refuse for its size is a far better
        // outcome than a report with no photograph, and without this a bug in
        // the rescale would take the capture with it — on the one path where
        // the photograph cannot be taken again.
        val uploaded = runCatching {
            PhotoUpload.prepare(bytes, rotationDegrees)
        }.getOrNull() ?: bytes
        val photo = Photo(
            bytes = uploaded,
            name = "mynd.jpg",
            mime = "image/jpeg",
            // Already upright: the rescale applied the rotation, and the
            // orientation field it used to travel in has been re-encoded away.
            rotationDegrees = 0,
        )
        _state.update {
            it.copy(
                photo = photo,
                photoError = null,
                coordinate = null,
                locationSource = null,
                locating = false,
                needsLocationPermission = false,
                locationDenied = false,
                locationError = null,
            )
        }
        // The gallery's copy, from the bytes the camera produced.
        capturedBytes = bytes
        savePhotoToGalleryIfEnabled(bytes)
        photoCapturedAtMs = System.currentTimeMillis()
        Telemetry.shared.track(
            // The size reported is the one that will be uploaded, not the one
            // the camera produced: AGENTS.md cross-checks this event against
            // the row's photo_bytes, and those are the same number only if this
            // is the uploaded size.
            TelemetryEvent.PhotoCaptured(captureElapsedMs, uploaded.size, Telemetry.normalizedMime(photo.mime)),
        )
        if (gps != null && isUsableCoordinate(gps.lat, gps.lng)) {
            // EXIF carries no radius; 0 is the "no radius reported" value.
            Telemetry.shared.track(
                TelemetryEvent.LocationResolved(elapsedSincePhoto(), TelemetryEvent.LocationSource.EXIF, 0),
            )
            // The event keeps 0 because the contract's accuracyM is not
            // optional; the REPORT carries no accuracy at all, because EXIF
            // has none to give and a zero would read as a perfect fix (#223).
            locationAccuracyM = null
            Telemetry.shared.track(TelemetryEvent.ScreenLeft(TelemetryEvent.Screen.CAMERA, true))
            _state.update {
                it.copy(
                    coordinate = Coordinate(gps.lat, gps.lng),
                    locationSource = "EXIF GPS úr mynd",
                    screen = Screen.Details,
                )
            }
        } else {
            // The EXIF route yielded nothing for this photo; the flow falls
            // through to the device fix, and the failed attempt is recorded.
            Telemetry.shared.track(
                TelemetryEvent.LocationFailed(elapsedSincePhoto(), TelemetryEvent.LocationFailure.NO_EXIF),
            )
            // Photo carries no usable GPS: ask the device for a fix.
            _state.update { it.copy(needsLocationPermission = true) }
        }
    }

    fun onPhotoError(message: String) {
        _state.update { it.copy(photoError = message) }
    }

    /**
     * The gallery copy, when the person wants one (#179). Never a failure of
     * the report: the capture already happened, and the bytes are in the
     * report whatever the gallery does.
     *
     * On API 26–28 the save needs WRITE_EXTERNAL_STORAGE; when it is not
     * granted the save is skipped here and the camera screen asks, then calls
     * [saveCurrentPhotoToGallery] if the person says yes. On API 29+ there is
     * nothing to ask (manifest: maxSdkVersion=28), so the save just happens.
     */
    private fun savePhotoToGalleryIfEnabled(bytes: ByteArray) {
        val app = getApplication<Application>()
        if (!Settings.saveToGallery(app)) return
        val granted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return
        GallerySaver.save(app, bytes, System.currentTimeMillis())
    }

    /**
     * Re-save the photo the phone is holding, after the permission arrived.
     *
     * The CAPTURE's bytes, not `state.photo.bytes`: since #2 the latter is the
     * rescaled upload copy, and decision 0018 is that the gallery keeps what
     * the camera produced. This path only runs on API 26–28, where the save at
     * capture time was skipped for want of WRITE_EXTERNAL_STORAGE — so it is
     * the only save those devices ever get, and the wrong bytes here are the
     * only copy the person would have.
     */
    fun saveCurrentPhotoToGallery() {
        capturedBytes?.let { savePhotoToGalleryIfEnabled(it) }
    }

    /**
     * [permanentlyDenied] is the caller's answer to a question this view model
     * cannot ask the platform: whether the refusal can still change its mind.
     * A screen that treats the two the same offers a button that can only ever
     * return the same refusal, which is what the first field test walked into
     * on the iOS side (#76).
     */
    fun onLocationPermissionResult(granted: Boolean, permanentlyDenied: Boolean = false) {
        Telemetry.shared.track(TelemetryEvent.LocationPermission(granted))
        if (granted) {
            requestDeviceFix()
        } else {
            Telemetry.shared.track(
                TelemetryEvent.LocationFailed(elapsedSincePhoto(), TelemetryEvent.LocationFailure.PERMISSION),
            )
            _state.update {
                it.copy(
                    needsLocationPermission = false,
                    locating = false,
                    locationDenied = permanentlyDenied,
                    locationError = if (permanentlyDenied) {
                        "Staðsetningarleyfi er lokað fyrir Borgarland í stillingum símans. Ábending þarf hnit, annars getur enginn brugðist við henni, og leyfið verður ekki opnað nema í stillingunum."
                    } else {
                        "Staðsetningarleyfi vantar. Borgin samþykkir ábendingu án hnitanna, en þá getur enginn brugðist við henni."
                    },
                )
            }
        }
    }

    /**
     * Someone may have opened the permission in app settings and come back. If
     * they did, the walk carries on from where it stopped rather than making
     * them find a button (#76).
     */
    fun onLocationPermissionRechecked(granted: Boolean) {
        // The decision lives in data/Decisions.kt, where it has tests (#89).
        val stopped = if (_state.value.locationDenied) {
            LocationPermission.DENIED_FOR_GOOD
        } else {
            LocationPermission.UNANSWERED
        }
        if (!LocationPermission.shouldResume(stopped, granted)) return
        Telemetry.shared.track(TelemetryEvent.LocationPermission(true))
        _state.update { it.copy(locationDenied = false, locationError = null) }
        requestDeviceFix()
    }

    fun requestDeviceFix() {
        _state.update {
            it.copy(locating = true, locationError = null, locationDenied = false, needsLocationPermission = false)
        }
        viewModelScope.launch {
            val location = DeviceFix(getApplication()).request()
            if (location != null && isUsableCoordinate(location.latitude, location.longitude)) {
                Telemetry.shared.track(
                    TelemetryEvent.LocationResolved(
                        elapsedSincePhoto(),
                        TelemetryEvent.LocationSource.DEVICE,
                        max(0, location.accuracy.roundToInt()),
                    ),
                )
                // Not the event's clamped value: a fix with no radius reads
                // 0.0 from getAccuracy(), and the report must say nothing
                // rather than "±0 m" (#223).
                locationAccuracyM = reportedAccuracyM(location.hasAccuracy(), location.accuracy)
                Telemetry.shared.track(TelemetryEvent.ScreenLeft(TelemetryEvent.Screen.CAMERA, true))
                _state.update {
                    it.copy(
                        locating = false,
                        coordinate = Coordinate(location.latitude, location.longitude),
                        locationSource = "Tækjastaðsetning (GPS)",
                        screen = Screen.Details,
                    )
                }
            } else {
                // A null fix means either nothing answered in time or the
                // platform has location services off entirely; that is
                // exactly the contract's timeout/unavailable split.
                val reason = if (locationServicesEnabled()) {
                    TelemetryEvent.LocationFailure.TIMEOUT
                } else {
                    TelemetryEvent.LocationFailure.UNAVAILABLE
                }
                Telemetry.shared.track(TelemetryEvent.LocationFailed(elapsedSincePhoto(), reason))
                _state.update {
                    it.copy(
                        locating = false,
                        locationError = "Myndin ber enga GPS staðsetningu og tækið fékk enga staðsetningu. Ekki er hægt að halda áfram án hnitanna, enda getur enginn brugðist við ábendingu án staðsetningar.",
                    )
                }
            }
        }
    }

    fun retakePhoto() {
        photoCapturedAtMs = null
        capturedBytes = null
        locationAccuracyM = null
        currentReportId = null
        _state.update {
            it.copy(
                photo = null,
                photoError = null,
                coordinate = null,
                locationSource = null,
                locating = false,
                needsLocationPermission = false,
                locationDenied = false,
                locationError = null,
                currentReportIsQueued = false,
                deliveryNote = null,
                // A retake is a new report, so the previous one's intent
                // must not stick to it (#183) — the same clearing
                // currentReportId gets above.
                realReport = false,
            )
        }
    }

    fun selectCategory(slug: String) {
        Telemetry.shared.track(TelemetryEvent.CategoryChosen(elapsedSincePhoto(), slug))
        _state.update { it.copy(selectedSlug = slug) }
    }

    fun onDescriptionChange(text: String) {
        val max = _state.value.descriptionMaxLength
        _state.update { it.copy(description = if (text.length > max) text.take(max) else text) }
        // The LENGTH of what was typed, never the text (data/relay-events.json).
        Telemetry.shared.track(TelemetryEvent.DescriptionLength(_state.value.description.length))
    }

    /**
     * No telemetry of any kind. The event allowlist names no free-text field
     * (data/relay-events.json) and this is the most personal thing the app
     * holds, so not even its length travels — a length is a small thing to
     * know about an address and there is no question it would answer.
     */
    fun onEmailChange(text: String) {
        _state.update { it.copy(email = text, emailValid = ContactDetails.isValid(text)) }
    }

    /**
     * Leaves the one-time onboarding screen for the camera, having written the
     * address down. No telemetry: see OnboardingScreen for why the event
     * allowlist is deliberately not extended for this.
     */
    fun completeOnboarding() {
        val s = _state.value
        if (!ContactDetails.isValid(s.email)) return
        val email = ContactDetails.normalise(s.email)
        runCatching { ContactDetails.write(getApplication(), email) }
        _state.update { it.copy(email = email, screen = Screen.Camera) }
    }

    /**
     * The meant-for-real toggle (#183). State only: no telemetry (the event
     * allowlist names no such field, and the choice is made on the summary
     * screen whose screen-left event already exists) and no Settings write —
     * unlike the gallery toggle beside it in shape, this one belongs to the
     * report, not to the device.
     */
    fun onRealReportChange(real: Boolean) {
        _state.update { it.copy(realReport = real) }
    }

    /**
     * The gallery-save toggle (#179). Device state, written like the address:
     * read at save time, never sent anywhere. `galleryBlocked` recomputes with
     * it, so a toggle that cannot be honoured is shown as blocked, not as on.
     */
    fun onSaveToGalleryChange(save: Boolean) {
        val app = getApplication<Application>()
        runCatching { Settings.setSaveToGallery(app, save) }
        _state.update { it.copy(saveToGallery = save, galleryBlocked = galleryBlockedNow(save)) }
    }

    fun continueToSummary() {
        val s = _state.value
        val category = facts?.categories?.firstOrNull { it.slug == s.selectedSlug } ?: return
        val coord = s.coordinate ?: return
        if (s.description.isBlank()) return
        // Required by us, not by the city (#163). Refused here rather than at
        // the send, so nobody reaches a summary screen for a report that
        // cannot go out.
        if (!ContactDetails.isValid(s.email)) return
        val f = facts ?: return
        val outside = coord.lat < f.map.bounds.south || coord.lat > f.map.bounds.north ||
            coord.lng < f.map.bounds.west || coord.lng > f.map.bounds.east
        Telemetry.shared.track(TelemetryEvent.ScreenLeft(TelemetryEvent.Screen.DETAILS, true))
        // The report becomes a thing that could be sent here, so this is where
        // it gets its id (#88). Generated once and kept until the walk starts
        // over, so a second press carries the same one.
        currentReportId = newReportId()
        // Written down now rather than after a successful send: the address is
        // the device's, and a walk that fails to send should still not make
        // the next one retype it.
        val email = ContactDetails.normalise(s.email)
        runCatching { ContactDetails.write(getApplication(), email) }
        _state.update { it.copy(email = email, screen = Screen.Summary, outOfBounds = outside) }
    }

    fun startOver() {
        Telemetry.shared.track(TelemetryEvent.ScreenLeft(TelemetryEvent.Screen.SUMMARY, false))
        photoCapturedAtMs = null
        capturedBytes = null
        locationAccuracyM = null
        // A new report is a new id. Inheriting the last one would make the
        // relay answer this report with the previous report's row (#88).
        currentReportId = null
        _state.update {
            PocUiState(
                categories = it.categories,
                categoryDisplay = it.categoryDisplay,
                categoryHelp = it.categoryHelp,
                descriptionMaxLength = it.descriptionMaxLength,
                // The address survives a new report: it belongs to the phone,
                // not to the ábending that was just filed (#163).
                email = it.email,
                emailValid = it.emailValid,
                // What is waiting survives too, and starting over never touches
                // the queue itself (#227): a delivery in flight carries on, and
                // its result can no longer render here because the id it would
                // claim is gone.
                queuedCount = it.queuedCount,
                sending = it.sending,
                // realReport is deliberately NOT preserved (#183): this
                // constructor call is the reset, and the toggle returns to
                // its off default for the next report.
            )
        }
    }

    /**
     * Sends to OUR relay, which is the only thing this app can reach. The
     * relay decides whether anything reaches the city, and it is in dry run by
     * default. Decision 0002 put that decision on the server precisely so it
     * is one deploy away from being changed rather than an app release.
     *
     * Written down first, then sent (#227). The order is the whole point: the
     * failure this guards against arrives AFTER the decision to send, so a
     * report that exists only in memory at that moment is exactly the one
     * that gets lost.
     */
    fun sendToRelay() {
        val payload = payload() ?: return
        if (relayRequest == null) {
            _state.update {
                it.copy(
                    deliveryNote =
                        "relay-request.json vantar eða er ólæsilegt í assets. Ekki er hægt að senda.",
                )
            }
            return
        }
        _state.update { it.copy(sending = true, sendOutcome = null, deliveryNote = null) }

        // Already written down, so this press is a RETRY of that report rather
        // than a second one (#227).
        if (_state.value.currentReportIsQueued) {
            deliverQueued()
            return
        }

        viewModelScope.launch {
            val queued = try {
                withContext(Dispatchers.IO) { reportQueue.enqueue(payload) }
            } catch (e: QueueFull) {
                // The queue is at its bound (decision 0011). Say so and do NOT
                // send unqueued: a send that cannot be retried is how the
                // report was lost in the first place.
                _state.update {
                    it.copy(
                        sending = false,
                        deliveryNote = "${e.reports} ábendingar bíða sendingar og fleiri komast ekki fyrir. Sendu þær sem bíða, eða eyddu einhverri, og reyndu svo aftur.",
                    )
                }
                refreshQueuedCount()
                return@launch
            } catch (e: Exception) {
                // The report could not be written down — a full disk, or a
                // directory we cannot reach. Sending it anyway is worse than a
                // queue and better than refusing, and it is exactly the
                // behaviour the app had before the queue existed (#227).
                sendUnqueued(payload)
                return@launch
            }
            currentReportId = queued.id
            _state.update { it.copy(currentReportIsQueued = true) }
            refreshQueuedCount()
            deliverQueued()
        }
    }

    /**
     * The old send path, still the only one when the report could not be
     * written down at all. The report keeps its own id — it was generated for
     * this report and minted here only when the summary never gave it one —
     * so the one path taken on a failing disk is still deduplicable (#88).
     */
    private fun sendUnqueued(unidentified: Payload) {
        val contract = relayRequest ?: run {
            _state.update { it.copy(sending = false) }
            return
        }
        val token = unidentified.reportId ?: newReportId().also { currentReportId = it }
        val payload = if (unidentified.reportId == null) {
            unidentified.copy(reportId = token)
        } else {
            unidentified
        }
        synchronized(deliveryLock) {
            if (deliveryJob?.isActive == true) {
                _state.update {
                    it.copy(
                        sending = false,
                        deliveryNote = "Önnur ábending er í sendingu. Reyndu aftur eftir augnablik.",
                    )
                }
                return
            }
            _state.update { it.copy(sending = true) }
            deliveryJob = viewModelScope.launch {
                Telemetry.shared.track(TelemetryEvent.SendStarted)
                val startedAt = System.currentTimeMillis()
                val result = withContext(Dispatchers.IO) { RelayClient.send(payload, contract) }
                val elapsedMs = max(0, (System.currentTimeMillis() - startedAt).toInt())
                trackSendResult(result, elapsedMs)
                // A natural end point: the events around the report send go now.
                Telemetry.shared.flush()
                val disposition = RelayDisposition.of(result.status, result.ok)
                if (disposition == RelayDisposition.SENT) {
                    runCatching {
                        FollowUps.record(
                            getApplication<Application>(),
                            token,
                            payload.categorySlug,
                            System.currentTimeMillis(),
                        )
                    }
                }
                renderAttempt(result, disposition, token, queuedPath = false)
                _state.update { it.copy(sending = false) }
                refreshQueuedCount()
            }
        }
    }

    /** 32 lowercase hex, the same shape the relay generates for a report that
     * arrives without one. */
    private fun newReportId(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
    }

    fun payload(): Payload? {
        val s = _state.value
        val category = facts?.categories?.firstOrNull { it.slug == s.selectedSlug } ?: return null
        val coord = s.coordinate ?: return null
        return Payload(
            categorySlug = category.slug,
            latitude = coord.lat,
            longitude = coord.lng,
            description = s.description,
            photos = listOfNotNull(s.photo),
            email = ContactDetails.normalise(s.email).ifEmpty { null },
            reportId = currentReportId,
            session = Telemetry.shared.sessionId,
            accuracyM = locationAccuracyM,
            // The report's own intent (#183), read from this report's toggle
            // state. A queued report freezes it at enqueue time; the drain
            // never reads this state.
            intent = if (s.realReport) ReportIntent.REAL else ReportIntent.TEST,
        )
    }
}
