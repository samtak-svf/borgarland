package `is`.borgarland

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The meant-for-real toggle (#183, decision 0017), at the seams a JVM unit
 * test can actually reach: the state default and the resets are in a
 * ViewModel that needs an Application, so — the [GallerySaveBytesTest]
 * precedent — the reset shapes are source-asserted over the stripped source,
 * and the summary wording is asserted as text because a wrong sentence here
 * is the defect (a toggle that promises the city, when it decides nothing).
 */
class ReportIntentTest {

    private val viewModel = File("src/main/kotlin/is/borgarland/PocViewModel.kt")
    private val summary = File("src/main/kotlin/is/borgarland/ui/SummaryScreen.kt")

    private fun stripped(file: File): String {
        assertTrue("expected ${file.absolutePath} to exist", file.isFile)
        return KotlinSource.stripComments(file.readText())
    }

    private fun bodyOf(signature: String): String {
        val source = stripped(viewModel)
        val start = source.indexOf(signature)
        assertTrue("$signature is gone from PocViewModel", start >= 0)
        val end = source.indexOf("\n    }", start)
        assertTrue("could not find the end of $signature", end > start)
        return source.substring(start, end)
    }

    @Test
    fun `the toggle defaults off, per report`() {
        assertFalse(PocUiState().realReport)
    }

    @Test
    fun `retake clears the intent explicitly`() {
        val body = bodyOf("fun retakePhoto()")
        assertTrue(
            "retakePhoto must reset realReport so a new report is not marked with the old one's intent; it reads:\n$body",
            body.contains("realReport = false"),
        )
    }

    @Test
    fun `start over does not preserve the intent`() {
        val body = bodyOf("fun startOver()")
        // The reset is structural: a fresh PocUiState whose only carried
        // fields are named. Carrying realReport across would mark the next
        // report with this one's intent.
        assertFalse(
            "startOver must not carry realReport into the next report; it reads:\n$body",
            body.contains("realReport = it.realReport"),
        )
    }

    @Test
    fun `the setter is state only, with no telemetry and no settings write`() {
        val body = bodyOf("fun onRealReportChange(")
        assertTrue(body.contains("realReport = real"))
        assertFalse("the toggle must not enter the event stream; it reads:\n$body", body.contains("Telemetry"))
        assertFalse(
            "the toggle is per-report state, not device state; it reads:\n$body",
            body.contains("Settings"),
        )
    }

    @Test
    fun `the summary toggle carries the exact label and no city-send promise`() {
        val code = stripped(summary)
        assertTrue(
            "the toggle label is the ruled wording and nothing more (#183)",
            code.contains("\"Þetta er alvöru ábending\""),
        )
        // Never a promise that the report goes to the city: the toggle
        // decides nothing (decision 0017), including in the existing copy
        // that tells the person nothing reaches the city from the app.
        assertFalse(code.contains("senda til borgarinnar"))
        assertFalse(code.contains("send to the city"))
    }

    @Test
    fun `the payload intent comes from the per-report state`() {
        val body = bodyOf("fun payload()")
        assertEquals(
            true,
            body.contains("ReportIntent.REAL") && body.contains("ReportIntent.TEST"),
        )
    }
}
