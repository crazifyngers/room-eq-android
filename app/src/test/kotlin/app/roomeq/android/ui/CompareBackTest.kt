package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import app.roomeq.android.CompareActivity
import app.roomeq.android.HomeActivity
import app.roomeq.android.engine.ComparisonMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.Executor

/** Compare in the session shell: the header's back arrow does what [CompareBack] says, on every screen and from either origin. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CompareBackTest {
    private val fx = CompareFixtures
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    // ---------------------------------------------------------------- the pure table

    @Test fun `back target for each screen and each origin`() {
        val origins = listOf(CompareBack.ORIGIN_HOME, CompareBack.ORIGIN_SESSION, CompareBack.ORIGIN_SPEAKER, null)
        // (screen, action, description) ; the hub's description names the origin
        val fixed = mapOf(
            "ab" to (CompareBack.Action.STOP_AB to "Stop and restore"),
            "noMusic" to (CompareBack.Action.TO_HUB to "Back to Compare"),
            "blind" to (CompareBack.Action.ASK_STOP_BLIND to "Stop the test"),
            "match" to (CompareBack.Action.ASK_STOP_MATCH to "Stop the level match"),
            "blindResult" to (CompareBack.Action.TO_HUB to "Back to Compare"),
        )
        for ((screen, want) in fixed) for (o in origins) {
            val t = CompareBack.target(screen, o)
            assertEquals("$screen from $o", want.first, t.action); assertEquals("$screen from $o", want.second, t.description)
        }
        assertEquals("Back to Home", CompareBack.target("hub", CompareBack.ORIGIN_HOME).description)
        assertEquals("Back to the session", CompareBack.target("hub", CompareBack.ORIGIN_SESSION).description)
        assertEquals("Back to the speaker", CompareBack.target("hub", CompareBack.ORIGIN_SPEAKER).description)
        assertEquals("Back", CompareBack.target("hub", null).description)
        for (o in origins) assertEquals(CompareBack.Action.LEAVE, CompareBack.target("hub", o).action)
    }

    // ---------------------------------------------------------------- the activity

    private fun compare(origin: String?): CompareActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), CompareActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", "up_speaker_a").putExtra("name", "Speaker A").also { if (origin != null) it.putExtra(CompareActivity.EXTRA_ORIGIN, origin) }
        return Robolectric.buildActivity(CompareActivity::class.java, i).setup().get().also { it.exec = Executor { r -> r.run() } }
    }

    private fun back(a: CompareActivity) = ShotKit.tagged(a.screenView.root, "header-back")
    /** The header's two texts: the title, then the line under it. */
    private fun headerTexts(a: CompareActivity) =
        listOf("header-title", "header-sub").map { (ShotKit.tagged(a.screenView.root, it) as TextView).text.toString().replace('\u00A0', ' ') }
    private fun latest(): AlertDialog = ShadowDialog.getLatestDialog() as AlertDialog

    @Test fun `every screen has the header with the arrow and the title, and only the hub has the menu`() {
        data class Case(val name: String, val menu: Boolean, val title: String, val sub: String, val show: (CompareActivity) -> Unit)
        val cases = listOf(
            Case("hub", true, "Listen and compare", "Speaker A") { it.previewHub(fx.matched(), fx.entries) },
            Case("match", false, "Matching levels", "Speaker A") { it.showMatchState(MatchProgressState("Speaker A", 3, "35\u00A0%", emptyList(), 5, null)) },
            Case("ab", false, "A/B comparison", "Speaker A") { it.previewAb(AbState("Speaker A", "Uncorrected", "Curve 2", "A", busy = false)) },
            Case("noMusic", false, "A/B comparison", "Speaker A") { it.previewNoMusic() },
            Case("blind", false, "Blind test", "Speaker A \u00b7 trial 1 of 16") { it.previewBlind(BlindState(1, 16, 0, true, true, true, false, false)) },
            Case("blindResult", false, "Blind test finished", "A is Uncorrected; B is Curve 2") { it.previewBlindResult(CompareText.blindResult(fx.outcome(12, 16), "Uncorrected", "Curve 2")) },
        )
        for (c in cases) {
            val a = compare(CompareBack.ORIGIN_HOME); c.show(a); settle()
            assertEquals(c.name, c.name, a.screen)
            assertEquals(c.name, View.VISIBLE, back(a).visibility)
            assertEquals(c.name, listOf(c.title, c.sub), headerTexts(a))
            val menu = ShotKit.tagged(a.screenView.root, "header-menu")
            assertEquals("${c.name}: menu visible only on the hub", if (c.menu) View.VISIBLE else View.GONE, menu.visibility)
            val col = ShotKit.findAll(a.screenView.content, { it is TextView }).map { (it as TextView).text.toString() }
            assertFalse("${c.name}: the title is not repeated in the column: $col", col.any { it == c.title || it == c.sub })
        }
    }

    @Test fun `the arrow on the hub names where it goes and finishes Compare`() {
        for ((origin, desc) in listOf(CompareBack.ORIGIN_HOME to "Back to Home", CompareBack.ORIGIN_SESSION to "Back to the session", CompareBack.ORIGIN_SPEAKER to "Back to the speaker", null to "Back")) {
            val a = compare(origin); a.previewHub(fx.matched(), fx.entries); settle()
            assertEquals(desc, back(a).contentDescription)
            back(a).performClick(); settle()
            assertTrue("hub back finishes ($origin)", a.isFinishing)
        }
    }

    @Test fun `the description follows the screen`() {
        val a = compare(CompareBack.ORIGIN_SESSION)
        a.previewAb(AbState("Speaker A", "Uncorrected", "Curve 2", "A", busy = false)); settle()
        assertEquals("Stop and restore", back(a).contentDescription)
        a.previewBlind(BlindState(1, 16, 0, true, true, true, false, false)); settle()
        assertEquals("Stop the test", back(a).contentDescription)
        a.previewBlindResult(CompareText.blindResult(fx.outcome(12, 16), "Uncorrected", "Curve 2")); settle()
        assertEquals("Back to Compare", back(a).contentDescription)
        a.previewHub(fx.matched(), fx.entries); settle()
        assertEquals("Back to the session", back(a).contentDescription)
    }

    @Test fun `the arrow on A-B stops and restores, like the system back`() {
        for (viaHeader in listOf(true, false)) {
            val a = compare(CompareBack.ORIGIN_HOME)
            val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "B"))
            a.injectRunner(r, ComparisonMode.SIGHTED, "Uncorrected", "Curve 2"); settle()
            if (viaHeader) back(a).performClick() else @Suppress("DEPRECATION") a.onBackPressed()
            settle()
            assertEquals("via header=$viaHeader", 1, r.calls.count { it == "stop" })
            assertFalse(a.isFinishing)
        }
    }

    @Test fun `the arrow on the blind test asks first and nothing stops until Stop`() {
        for (viaHeader in listOf(true, false)) {
            val a = compare(CompareBack.ORIGIN_HOME)
            val r = CompareFixtures.FakeRunner(fx.view(ComparisonMode.BLIND_ABX, trial = 4, trials = 16, answered = 3))
            a.injectRunner(r, ComparisonMode.BLIND_ABX, "Uncorrected", "Curve 2"); settle()
            if (viaHeader) back(a).performClick() else @Suppress("DEPRECATION") a.onBackPressed()
            settle()
            val d = latest(); assertTrue("via header=$viaHeader", d.isShowing)
            assertTrue(r.calls.toString(), r.calls.none { it == "stop" })
            d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()   // Keep going
            assertTrue(r.calls.none { it == "stop" })
        }
    }

    @Test fun `the arrow during the level match asks first`() {
        for (viaHeader in listOf(true, false)) {
            val a = compare(CompareBack.ORIGIN_SESSION)
            a.showMatchState(MatchProgressState("Speaker A", 3, "35\u00A0%", emptyList(), 5, null)); settle()
            if (viaHeader) back(a).performClick() else @Suppress("DEPRECATION") a.onBackPressed()
            settle()
            val d = latest(); assertTrue("via header=$viaHeader", d.isShowing)
            val t = ShotKit.findAll(d.window!!.decorView, { it is TextView }).joinToString("\n") { (it as TextView).text.toString() }
            assertTrue(t, "Stop the level match?" in t)
            assertFalse(a.isFinishing)
        }
    }

    @Test fun `the arrow on the blind result and on the empty-queue screen goes to the hub`() {
        val a = compare(CompareBack.ORIGIN_HOME)
        a.previewHub(fx.matched(), fx.entries); settle()
        a.previewBlindResult(CompareText.blindResult(fx.outcome(12, 16), "Uncorrected", "Curve 2")); settle()
        back(a).performClick(); settle()
        assertEquals("hub", a.screen); assertFalse(a.isFinishing)
        a.previewNoMusic(); settle()
        back(a).performClick(); settle()
        assertEquals("hub", a.screen); assertFalse(a.isFinishing)
    }

    // ---------------------------------------------------------------- the origin extra

    @Test fun `the intent carries the origin and the speaker and session call sites set it`() {
        val ctx = RuntimeEnvironment.getApplication()
        assertEquals(CompareBack.ORIGIN_HOME, CompareActivity.intent(ctx, "p", "S", null, null, origin = CompareBack.ORIGIN_HOME).getStringExtra(CompareActivity.EXTRA_ORIGIN))
        assertEquals(CompareBack.ORIGIN_SPEAKER, CompareActivity.intent(ctx, "p", "S", null, null, origin = CompareBack.ORIGIN_SPEAKER).getStringExtra(CompareActivity.EXTRA_ORIGIN))
        assertEquals(null, CompareActivity.intent(ctx, "p", "S", null, null).getStringExtra(CompareActivity.EXTRA_ORIGIN))
        val src = java.io.File("src/main/kotlin/app/roomeq/android")
        // Listen and compare lives on the speaker's page and (the automatic re-match) in the session; the speakers list never opens Compare
        for ((file, origin) in listOf("SpeakerActivity.kt" to "ORIGIN_SPEAKER", "SessionActivity.kt" to "ORIGIN_SESSION")) {
            val calls = java.io.File(src, file).readLines().filter { "CompareActivity.intent(" in it }
            assertTrue("$file builds the Compare intent", calls.isNotEmpty())
            assertTrue("$file sets the origin: $calls", calls.all { "CompareBack.$origin" in it })
        }
        assertTrue("HomeActivity.kt no longer builds a Compare intent", java.io.File(src, "HomeActivity.kt").readLines().none { "CompareActivity.intent(" in it })
    }
}
