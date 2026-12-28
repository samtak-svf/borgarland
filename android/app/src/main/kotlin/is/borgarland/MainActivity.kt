package `is`.borgarland

import android.Manifest
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import `is`.borgarland.ui.BorgarlandPocTheme
import `is`.borgarland.capture.WalkCapture
import `is`.borgarland.ui.CameraScreen
import `is`.borgarland.ui.FollowUpDialog
import `is`.borgarland.ui.OnboardingScreen
import `is`.borgarland.ui.DetailsScreen
import `is`.borgarland.ui.SummaryScreen
import `is`.borgarland.net.Telemetry

class MainActivity : ComponentActivity() {

    /** The network-back trigger for the offline queue (#227); null while unregistered. */
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BorgarlandPocTheme {
                val viewModel: PocViewModel = viewModel()
                val state by viewModel.state.collectAsStateWithLifecycle()

                // A ViewModel is cleared when its Activity FINISHES, not when
                // the app is backgrounded, so init alone could carry a
                // ViewModel created before the fourteenth day for days
                // afterwards and never ask (#129). Re-checked on every resume.
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    viewModel.refreshFollowUp()
                    viewModel.deliverOutcomes()
                    // A report filed out of coverage goes out when the app
                    // comes back to the foreground (#227).
                    viewModel.deliverQueued()
                }

                // enableEdgeToEdge() draws under the status and navigation
                // bars, so something has to consume the insets or the title
                // sits under the clock and the buttons under the gesture bar.
                // Padding the whole tree once is the POC-sized fix; a
                // full-bleed preview with only its controls inset is a
                // refinement for the real screen, not a correctness change.
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
                        // The follow-up question, asked once about one report
                        // this phone filed a fortnight ago (#57, decision
                        // 0013). It sits over whatever screen is showing
                        // because it is not part of filing a report; it is a
                        // different conversation that happens to start when
                        // the app opens.
                        //
                        // ABOVE the factsError early return, deliberately
                        // (#129). Below it, a missing or unreadable facts file
                        // swallowed the question entirely: the app ran, the
                        // report was due, and nothing was asked.
                        state.followUp?.let { pending ->
                            FollowUpDialog(
                                categoryLabel = state.categoryDisplay[pending.categorySlug]
                                    ?: pending.categorySlug,
                                onAnswer = viewModel::answerFollowUp,
                                onDismiss = viewModel::dismissFollowUp,
                            )
                        }

                        state.factsError?.let { error ->
                            Text(
                                error,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(16.dp),
                            )
                            return@Box
                        }

                        // The gallery-save permission launcher lives HERE,
                        // above the screen switch, and not in CameraScreen
                        // (#201). A capture navigates to Details in the same
                        // frame that fires the request, so a launcher
                        // remembered inside CameraScreen is disposed before
                        // the person answers and the ActivityResultRegistry
                        // has nobody to deliver to.
                        //
                        // That one fact explains both halves of what was
                        // observed. A denial never reached the model, so the
                        // Details caption went on claiming the photograph was
                        // saved. And an ALLOW never reached it either, which
                        // is the #179 walk's unexplained anomaly: the grant
                        // callback that was supposed to re-save the photo it
                        // was holding wrote no file.
                        val storagePermissionLauncher = rememberLauncherForActivityResult(
                            ActivityResultContracts.RequestPermission(),
                        ) { granted ->
                            if (granted) viewModel.saveCurrentPhotoToGallery()
                            viewModel.onStoragePermissionResult()
                        }

                        when (state.screen) {
                            Screen.Onboarding -> OnboardingScreen(
                                state = state,
                                onEmailChange = viewModel::onEmailChange,
                                onDone = viewModel::completeOnboarding,
                            )

                            Screen.Camera -> CameraScreen(
                                state = state,
                                onPhotoCaptured = viewModel::onPhotoCaptured,
                                onPhotoError = viewModel::onPhotoError,
                                onRetakePhoto = viewModel::retakePhoto,
                                onLocationPermissionResult = viewModel::onLocationPermissionResult,
                                onLocationPermissionRechecked = viewModel::onLocationPermissionRechecked,
                                onRequestDeviceFix = viewModel::requestDeviceFix,
                                onRequestStoragePermission = {
                                    storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                },
                                onDeliverQueued = viewModel::deliverQueued,
                                onDiscardAllQueued = viewModel::discardAllQueued,
                            )

                            Screen.Details -> DetailsScreen(
                                state = state,
                                onSelectCategory = viewModel::selectCategory,
                                onDescriptionChange = viewModel::onDescriptionChange,
                                onEmailChange = viewModel::onEmailChange,
                                onContinue = viewModel::continueToSummary,
                                saveToGallery = state.saveToGallery,
                                onSaveToGalleryChange = viewModel::onSaveToGalleryChange,
                                galleryBlocked = state.galleryBlocked,
                            )

                            Screen.Summary -> {
                                val payload = viewModel.payload()
                                if (payload != null) {
                                    SummaryScreen(
                                        state = state,
                                        payload = payload,
                                        onStartOver = viewModel::startOver,
                                        onSend = viewModel::sendToRelay,
                                        onDiscardCurrent = viewModel::discardCurrentReport,
                                        onRealReportChange = viewModel::onRealReportChange,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // #164: in a test build the walk photographs itself, one image per
        // telemetry moment, into filesDir/walk-captures/<session id>/.
        //
        // This is the only place a capture is wired, and the flag it is gated
        // on is BuildConfig.DEBUG — WalkCaptureTest asserts both of those over
        // this source rather than trusting the comment.
        //
        // After setContent, because the window has to exist before anything can
        // be copied out of it, and app-opened was already emitted from
        // Application.onCreate where no window existed yet. So a walk's images
        // begin at the first event after the UI is up, and the numbering makes
        // that visible rather than silent.
        Telemetry.shared.onTrack =
            WalkCapture.fromActivity(this, enabled = BuildConfig.DEBUG)::record
    }

    /**
     * The second retry trigger for the offline queue (#227): the network
     * coming back while the app is in the foreground. Registered here rather
     * than in the composition so it is unregistered with the lifecycle, in
     * [onStop], instead of living for the process.
     */
    override fun onStart() {
        super.onStart()
        if (networkCallback != null) return
        val model = ViewModelProvider(this)[PocViewModel::class.java]
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                model.deliverQueued()
            }
        }
        networkCallback = callback
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                ?.registerNetworkCallback(request, callback)
        }
    }

    override fun onStop() {
        networkCallback?.let { callback ->
            runCatching {
                getSystemService(ConnectivityManager::class.java)
                    ?.unregisterNetworkCallback(callback)
            }
        }
        networkCallback = null
        super.onStop()
        // One of the telemetry channel's natural flush points: the buffer
        // goes out when the app leaves the foreground, so a session that ends
        // in the background is not lost (data/relay-events.json). The flush
        // never blocks: the network send runs on its own IO dispatcher.
        Telemetry.shared.flush()
    }
}
