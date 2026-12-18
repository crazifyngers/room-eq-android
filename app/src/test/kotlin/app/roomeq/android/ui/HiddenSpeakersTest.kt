package app.roomeq.android.ui

import android.content.Intent
import android.os.Looper
import android.view.View
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SettingsActivity
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.ma.MaPlayer
import app.roomeq.android.ui.kit.KitSwitch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Calendar
import java.util.TimeZone

/**
 * Speakers Music Assistant disables or hides (players/all `enabled` false, `hide_in_ui` or `private` true) are left out of the speakers list
 * unless Settings › Show hidden speakers is on; then each is listed with a muted "Disabled in Music Assistant" or "Hidden in Music Assistant"
 * line. A speaker Music Assistant does not list that has sessions on this phone keeps its row either way. Screenshots 19, 20 (speakers list,
 * switch off and on) and 47, 48 (Settings, switch off and on), light and dark, into app/build/screenshots-redesign/app/<light|dark>/.
 * Neutral fixtures; nothing reaches Music Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class HiddenSpeakersTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private val ctx get() = RuntimeEnvironment.getApplication()
    private val controllers = ArrayList<ActivityController<*>>()
    private val savedZone: TimeZone = TimeZone.getDefault()
    private val zone: TimeZone = TimeZone.getTimeZone("America/New_York")

    private fun switchOff() = AppState.prefs.edit().remove("show_hidden_speakers").commit()

    @Before fun setUp() { TimeZone.setDefault(zone); AppState.init(ctx); switchOff() }
    @After fun cleanUp() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()
        switchOff()
        TimeZone.setDefault(savedZone)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun at(h: Int, m: Int, day: Int = 5): Long = Calendar.getInstance(zone).apply { clear(); set(2026, Calendar.DECEMBER, day, h, m, 0) }.timeInMillis
    private fun preview(cls: Class<*>) = Intent(ctx, cls).putExtra(HomeActivity.EXTRA_PREVIEW, true)
    private fun lay(root: View) { val dm = ctx.resources.displayMetrics; ShotKit.layout(root, dm.widthPixels, dm.heightPixels) }
    private fun tap(root: View, tag: String) { lay(root); ShotKit.tagged(root, tag).performClick(); settle() }
    private fun find(root: View, tag: String): View? = ShotKit.find(root) { it.tag == tag }
    private fun text(root: View, tag: String): String = AppShots.text(ShotKit.tagged(root, tag))

    // ------------------------------------------------------------------------------------------------ neutral fixtures

    /** Speaker A normal, B disabled, C hidden in the UI, D private, E normal but unavailable (sorted by name, as the list gets them). */
    private fun players(): List<MaPlayer> = Fake.players()[2].let { p ->
        listOf(
            p.copy(playerId = A, name = "Speaker A", playbackState = "idle"),
            p.copy(playerId = B, name = "Speaker B", playbackState = "idle", enabled = false),
            p.copy(playerId = C, name = "Speaker C", playbackState = "idle", hideInUi = true),
            p.copy(playerId = D, name = "Speaker D", playbackState = "idle", isPrivate = true),
            p.copy(playerId = E, name = "Speaker E", playbackState = "idle", available = false),
        )
    }

    /** Speaker C (hidden) has Room EQ on it; Speaker F has a session on this phone but is not in Music Assistant. */
    private fun summaries(): List<SessionSummary> = listOf(
        SessionSummary("sc1", at(18, 58, 4), at(19, 10, 4), "Speaker C", C, MeasureKind.RAW, SessionStatus.ENDED, 3, "Harman", true, 2, "v0.4.0",
            appliedOption = SessionMath.OPTION_ACCURATE, appliedLabel = "Most accurate (4 filters)", curves = 1, appliedAtMs = at(9, 14)),
        SessionSummary("sf1", at(20, 10, 2), at(20, 30, 2), "Speaker F", F, MeasureKind.RAW, SessionStatus.ENDED, 2, "Flat", false, 1, "v0.4.0", curves = 1),
    )

    private fun homeController(list: List<MaPlayer> = players(), sessions: List<SessionSummary> = summaries()): ActivityController<HomeActivity> {
        val c = Robolectric.buildActivity(HomeActivity::class.java, preview(HomeActivity::class.java)); controllers += c
        c.setup(); settle()
        c.get().nowMs = { at(9, 41) }
        c.get().showPlayers("2.10.14", list)
        c.get().previewSessions(sessions); settle()
        return c
    }

    private fun home(list: List<MaPlayer> = players(), sessions: List<SessionSummary> = summaries()): HomeActivity = homeController(list, sessions).get()

    private fun settings(): SettingsActivity {
        val c = Robolectric.buildActivity(SettingsActivity::class.java, preview(SettingsActivity::class.java)); controllers += c
        return c.setup().get().also { settle(); it.nowMs = { at(9, 41) }; it.previewMa(true, "2.10.14") }
    }

    private fun switchOf(s: SettingsActivity): KitSwitch {
        lay(s.screenView.root)
        return ShotKit.find(ShotKit.tagged(s.screenView.root, "row-show-hidden")) { it is KitSwitch } as KitSwitch
    }

    // ------------------------------------------------------------------------------------------------ screenshots

    private fun shots(tag: String) {
        val off = home()
        AppShots.screen(off, off.screenView, "19-home-hidden-speakers-off", tag)
        AppState.showHiddenSpeakers = true
        val on = home()
        AppShots.screen(on, on.screenView, "20-home-hidden-speakers-on", tag)
        switchOff()
        val s = settings()
        AppShots.screen(s, s.screenView, "47-settings-show-hidden-off", tag)
        tap(s.screenView.root, "row-show-hidden")
        AppShots.screen(s, s.screenView, "48-settings-show-hidden-on", tag)
    }

    // ------------------------------------------------------------------------------------------------ the speakers list

    @Test fun `switch off lists only the speakers Music Assistant lists itself, unavailable included`() {
        val h = home(); val root = h.screenView.root; lay(root)
        assertNotNull(find(root, "speaker-$A"))
        assertTrue(text(root, "speaker-$E").contains("Unavailable"))
        for (id in listOf(B, C, D)) assertNull("$id is left out", find(root, "speaker-$id"))
        val all = AppShots.text(root)
        assertFalse(all, all.contains(HomeText.HIDDEN_IN_MA) || all.contains(HomeText.DISABLED_IN_MA))
        assertEquals("2 speakers from Music Assistant · 3 hidden · connected", text(root, "conn-line").trim())
    }

    @Test fun `switch on lists all five, each disabled or hidden one with its line`() {
        AppState.showHiddenSpeakers = true
        val h = home(); val root = h.screenView.root; lay(root)
        val a = text(root, "speaker-$A"); val b = text(root, "speaker-$B"); val c = text(root, "speaker-$C"); val d = text(root, "speaker-$D"); val e = text(root, "speaker-$E")
        assertTrue(b, b.contains("Speaker B") && b.contains("Disabled in Music Assistant"))
        assertTrue(c, c.contains("Speaker C") && c.contains("Hidden in Music Assistant") && c.contains("Room EQ on"))
        assertTrue(d, d.contains("Speaker D") && d.contains("Hidden in Music Assistant"))
        for (t in listOf(a, e)) assertFalse(t, t.contains(HomeText.HIDDEN_IN_MA) || t.contains(HomeText.DISABLED_IN_MA))
        assertTrue(e, e.contains("Unavailable"))
        assertEquals("5 speakers from Music Assistant · connected", text(root, "conn-line").trim())
        // a hidden speaker's row opens its page, so it can still be measured or its EQ undone
        tap(root, "speaker-$C")
        assertEquals(C, shadowOf(h).nextStartedActivity.getStringExtra(app.roomeq.android.SpeakerActivity.EXTRA_PLAYER))
    }

    @Test fun `a speaker that is not in Music Assistant keeps its row with the switch off and on`() {
        for (show in listOf(false, true)) {
            AppState.showHiddenSpeakers = show
            val h = home(); val root = h.screenView.root; lay(root)
            val f = text(root, "speaker-$F")
            assertTrue(f, f.contains("Speaker F") && f.contains("Not in Music Assistant"))
            // a hidden speaker is in Music Assistant's list: never a Not in Music Assistant row of its own
            val c = find(root, "speaker-$C")
            if (show) assertFalse(AppShots.text(c!!).contains("Not in Music Assistant")) else assertNull(c)
        }
    }

    @Test fun `when Music Assistant hides every speaker the empty row says how to list them`() {
        val h = home(players().filter { it.hiddenInMa }, emptyList()); val root = h.screenView.root; lay(root)
        val none = text(root, "no-speakers")
        assertTrue(none, none.contains("No speakers") && none.contains(HomeText.allHidden(3)))
        assertEquals("0 speakers from Music Assistant · 3 hidden · connected", text(root, "conn-line").trim())
    }

    @Test fun `the list draws again on its return from Settings when the switch changed`() {
        val c = homeController(); val root = c.get().screenView.root
        assertNull(find(root, "speaker-$B"))
        c.pause()
        val s = settings(); tap(s.screenView.root, "row-show-hidden")
        assertTrue(AppState.showHiddenSpeakers)
        c.resume(); settle(); lay(root)
        assertTrue(text(root, "speaker-$B").contains("Disabled in Music Assistant"))
        c.pause(); AppState.showHiddenSpeakers = false; c.resume(); settle(); lay(root)
        assertNull(find(root, "speaker-$B"))
    }

    // ------------------------------------------------------------------------------------------------ Settings

    @Test fun `the Settings switch is off by default, persists, and reads back`() {
        val s = settings()
        assertFalse(switchOf(s).checked)
        assertTrue(text(s.screenView.root, "row-show-hidden").contains("Show hidden speakers"))
        tap(s.screenView.root, "row-show-hidden")
        assertTrue(switchOf(s).checked)
        assertTrue(AppState.showHiddenSpeakers)
        assertTrue(AppState.prefs.getBoolean("show_hidden_speakers", false))
        // a new Settings screen shows it on; tapping again turns it off
        val again = settings()
        assertTrue(switchOf(again).checked)
        tap(again.screenView.root, "row-show-hidden")
        assertFalse(AppState.prefs.getBoolean("show_hidden_speakers", true))
        assertFalse(settings().let { switchOf(it).checked })
    }

    // ------------------------------------------------------------------------------------------------ the rules

    @Test fun `the filter and the line follow each flag, disabled first`() {
        val l = players()
        assertEquals(listOf(A, E), HomeText.listed(l, showHidden = false).map { it.playerId })
        assertEquals(l, HomeText.listed(l, showHidden = true))
        assertEquals(listOf(null, HomeText.DISABLED_IN_MA, HomeText.HIDDEN_IN_MA, HomeText.HIDDEN_IN_MA, null), l.map { HomeText.hiddenNote(it) })
        assertEquals(HomeText.DISABLED_IN_MA, HomeText.hiddenNote(l[0].copy(enabled = false, hideInUi = true, isPrivate = true)))
    }

    private companion object {
        const val A = "player_a"; const val B = "player_b"; const val C = "player_c"; const val D = "player_d"; const val E = "player_e"; const val F = "player_f"
    }
}
