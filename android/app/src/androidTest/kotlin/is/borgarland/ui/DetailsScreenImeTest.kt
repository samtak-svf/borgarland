package `is`.borgarland.ui

import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import `is`.borgarland.PocUiState
import `is`.borgarland.data.Category
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #231: the first Android check that can see a rendered layout. #110 was the
 * soft keyboard covering the Áfram button: it compiled everywhere, passed
 * every JVM unit test, and was found by a person holding a phone. No JVM test
 * can raise a real IME window, so this one runs on a device (an emulator in
 * CI) against the real thing.
 *
 * The assertion is geometry, not behaviour: with the keyboard up, scroll the
 * submit control as far as the scroll range allows and require its bottom
 * edge to end at or above the keyboard's top edge. Before #110's fix
 * (`Modifier.imePadding()` before `verticalScroll()`) the scroll range did
 * not grow past the keyboard, so the button's bottom stayed behind it and
 * this fails; the fix's whole effect is that the range grows, and the
 * geometry is where it shows.
 */
@RunWith(AndroidJUnit4::class)
class DetailsScreenImeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    // CamelCase rather than the sentence names the JVM tests use: a dexed
    // method name cannot hold spaces, and this source set is dexed for a
    // device. The sentence lives in the class comment above.
    @Test
    fun submitControlCanBeScrolledClearOfTheKeyboard() {
        // MainActivity calls enableEdgeToEdge(), and the test activity has to
        // match it or the window resizes for the keyboard instead of the
        // layout owning the inset — which would hide #110 rather than
        // reproduce it. Same call, before setContent, for the same reason.
        composeRule.activity.runOnUiThread { composeRule.activity.enableEdgeToEdge() }

        // Fourteen categories put Áfram far below the fold, the way the real
        // twelve-category picker does. The state is otherwise complete
        // (selected, described, valid address) so Áfram is enabled and no
        // explanatory text sits between it and the bottom of the scroll.
        val state = PocUiState(
            categories = (1..14).map { index ->
                Category(
                    slug = "category-$index",
                    type = "specific",
                    category = "Flokkur $index",
                )
            },
            selectedSlug = "category-1",
            description = "Lýsing á því sem sést hér",
            email = "a@b.is",
            emailValid = true,
        )
        composeRule.setContent {
            BorgarlandPocTheme {
                DetailsScreen(
                    state = state,
                    onSelectCategory = {},
                    onDescriptionChange = {},
                    onEmailChange = {},
                    onContinue = {},
                    saveToGallery = true,
                    onSaveToGalleryChange = {},
                    galleryBlocked = false,
                )
            }
        }

        // Raise the real keyboard: focus the first text field (Lýsing). It is
        // below the fold, so scroll it in first; clicking it is what brings
        // the IME window up. The wait then fails loudly if no keyboard ever
        // appears (a hardware keyboard attached to the emulator suppresses
        // the software one) rather than letting the geometry below pass
        // against a keyboard that was never there.
        // The first editable field in tree order is Lýsing; the second is
        // Netfang, which this test never needs.
        val descriptionField = composeRule.onAllNodes(hasSetTextAction(), useUnmergedTree = true)[0]
        descriptionField.performScrollTo()
        // Tap, then poll the inset itself rather than waitUntil's condition, so
        // a keyboard that never appears fails with that sentence attached
        // instead of a bare timeout. The tap retries: measured on runs
        // 52389815066 and 52391551507, a single tap right after boot can take
        // focus while the IME service is not yet ready to show, and the
        // keyboard simply never comes — a person taps again, so the test does
        // too, up to four times, six seconds of polling between taps.
        var taps = 0
        while (imeBottomPx() == 0 && taps < 4) {
            descriptionField.performClick()
            composeRule.waitForIdle()
            taps++
            val deadlineNanos = System.nanoTime() + 6_000L * 1_000_000
            while (imeBottomPx() == 0 && System.nanoTime() < deadlineNanos) {
                Thread.sleep(100)
            }
        }
        composeRule.waitForIdle()
        assertTrue(
            "the software keyboard never appeared: the IME bottom inset stayed " +
                "0 px through $taps taps on the description field (a hardware " +
                "keyboard attached to the emulator suppresses the software one)",
            imeBottomPx() > 0,
        )

        // Scroll Áfram as far as the scroll range reaches. Semantics'
        // performScrollTo stops there — it cannot scroll past the end of the
        // range — so whatever position the button ends in is the best a
        // person standing here could reach.
        composeRule.onNodeWithText("Áfram").performScrollTo()
        composeRule.waitForIdle()

        // The geometry: the button's bottom edge in root coordinates against
        // the top edge of the IME window (window height minus IME inset).
        // Behind the keyboard is a failure even though the node still exists
        // in the tree — that is the shape #110 was reported in.
        val buttonBottom = composeRule.onNodeWithText("Áfram")
            .fetchSemanticsNode().boundsInRoot.bottom
        // The decor view's height, not onRoot(): this screen grows a second
        // semantics root (a popup layer) and onRoot() then matches both —
        // measured on run 52390743291. The decor height is the window height
        // the root bounds are measured against, by construction.
        val keyboardTop = composeRule.activity.window.decorView.height - imeBottomPx()
        assertTrue(
            "Áfram bottom ($buttonBottom px) must end at or above the keyboard " +
                "top ($keyboardTop px) with the keyboard up; behind it means the " +
                "scroll range did not grow past the IME (#110)",
            buttonBottom <= keyboardTop,
        )
        composeRule.onNodeWithText("Áfram").assertIsDisplayed()
    }

    /**
     * The IME window's height in pixels, read off the activity's root insets —
     * the same value `imePadding()` consumes. Zero until the keyboard is up.
     */
    private fun imeBottomPx(): Int {
        val insets = ViewCompat.getRootWindowInsets(composeRule.activity.window.decorView)
        return insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
    }
}
