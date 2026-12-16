package app.roomeq.android.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.SettingsActivity
import app.roomeq.android.SpeakerActivity
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.FitParams
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedCal
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionEvent
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.engine.syncTree
import app.roomeq.android.ma.DspSnapshot
import app.roomeq.android.ma.MaPlayer
import app.roomeq.android.ma.OurFingerprint
import app.roomeq.android.ui.kit.BottomSheetView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * The redesign's navigation structure (2026-12): the speakers list, a speaker's page, Settings, and the session's three tabs (Measure, Results,
 * EQ) with a curve pushed over EQ. Checks the Back order (curve → EQ tab → speaker page → speakers list), that Results and EQ wait for the first
 * spot, Forget token, and the speakers list's state lines; draws every new screen light and dark at 412 x 915 dp into
 * build/screenshots-redesign/structure/<light|dark>/. Neutral fixtures (Speaker A ...); nothing reaches Music Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class RedesignStructureTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private val controllers = ArrayList<ActivityController<*>>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun done() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()
        listOf(A, B).forEach { id -> while (AppState.snapshots.pop(id) != null) { } }
    }
    private val zone: TimeZone = TimeZone.getTimeZone("America/New_York")
    private fun at(h: Int, m: Int, day: Int = 5): Long = Calendar.getInstance(zone).apply { clear(); set(2026, Calendar.DECEMBER, day, h, m, 0) }.timeInMillis
    private val now get() = at(9, 41)
    private fun preview(cls: Class<*>) = Intent(RuntimeEnvironment.getApplication(), cls).putExtra(HomeActivity.EXTRA_PREVIEW, true)
    private fun tap(root: View, tag: String) { lay(root); ShotKit.tagged(root, tag).performClick(); settle() }
    private fun lay(root: View) { val dm = RuntimeEnvironment.getApplication().resources.displayMetrics; ShotKit.layout(root, dm.widthPixels, dm.heightPixels) }
    private fun plain(s: String) = s.replace('\u00A0', ' ').replace('\u202F', ' ')
    private fun text(v: View): String = (if (v is android.widget.TextView) v.text.toString() + "\n" else "") + ((v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).joinToString("") { text(g.getChildAt(it)) } } ?: "")

    // ------------------------------------------------------------------------------------------------ neutral fixtures

    private fun players(): List<MaPlayer> = Fake.players()[2].let { p ->
        listOf(p.copy(playerId = A, name = "Speaker A", playbackState = "idle"), p.copy(playerId = B, name = "Speaker B", playbackState = "idle"),
            p.copy(playerId = "up_speaker_c", name = "Speaker C", playbackState = "idle"))
    }

    private fun summaries(): List<SessionSummary> = listOf(
        SessionSummary("sa1", at(18, 58, 4), at(19, 10, 4), "Speaker A", A, MeasureKind.RAW, SessionStatus.ENDED, 3, "Harman", true, 2, "v0.3.8",
            appliedOption = SessionMath.OPTION_ACCURATE, appliedLabel = "Most accurate (15 filters)", curves = 1, appliedAtMs = at(9, 14)),
        SessionSummary("sa2", at(16, 2, 4), at(16, 20, 4), "Speaker A", A, MeasureKind.RAW, SessionStatus.ENDED, 1, "Flat", false, 2, "v0.3.8", curves = 2),
        SessionSummary("sb1", at(21, 40, 3), at(21, 55, 3), "Speaker B", B, MeasureKind.RAW, SessionStatus.ENDED, 2, "Flat", false, 1, "v0.3.8", curves = 1),
    )

    /** A measured session of Speaker A: 3 spots, one fit applied (the curve tree is built from it). */
    private fun saved(): Pair<SavedSession, Map<String, FitOutcome>> {
        val st = Fake.settings.copy(playerId = A, speakerName = "Speaker A", highPass = app.roomeq.android.ma.HighPass(24, 30.0))
        val s = SavedSession("struct1", at(18, 58, 4), at(19, 10, 4), "v0.3.8", 40, A, "Speaker A", "32", MeasureKind.RAW, SessionStatus.ENDED, st,
            cal = SavedCal.of(Fake.cal, "calibration.txt"), levelCheck = Fake.level)
        s.positions += Fake.positions
        val out = HashMap<String, FitOutcome>()
        val p = FitParams(st, listOf(0, 1, 2))
        val o = Retune.fit(s, p); s.fits += Retune.toStored("fit-1", at(19, 2, 4), p, o); out["fit-1"] = o
        val f = s.fits.first()
        s.events += SessionEvent(at(19, 4, 4), SavedSession.EVENT_APPLY, "fit-1", "applied: ${f.bands.size} bands at filter 1", f.option)
        s.syncTree()
        return s to out
    }

    private fun <T : android.app.Activity> build(cls: Class<T>, i: Intent): T {
        val c = Robolectric.buildActivity(cls, i); controllers += c
        return c.setup().get().also { settle() }
    }

    private fun home(): HomeActivity = build(HomeActivity::class.java, preview(HomeActivity::class.java)).also {
        it.nowMs = { now }; it.showPlayers("2.7.0", players()); it.previewSessions(summaries()); settle()
    }

    private fun speaker(id: String = A, name: String = "Speaker A"): SpeakerActivity =
        build(SpeakerActivity::class.java, SpeakerActivity.intent(RuntimeEnvironment.getApplication(), id, name).putExtra(HomeActivity.EXTRA_PREVIEW, true)).also {
            it.nowMs = { now }; it.previewSessions(summaries()); settle()
        }

    private fun settings(): SettingsActivity = build(SettingsActivity::class.java, preview(SettingsActivity::class.java)).also { it.nowMs = { now } }

    private fun newSession(id: String = B, name: String = "Speaker B"): SessionActivity =
        build(SessionActivity::class.java, preview(SessionActivity::class.java).putExtra("player_id", id).putExtra("name", name))

    private fun savedSession(): SessionActivity {
        val (s, out) = saved()
        return build(SessionActivity::class.java, preview(SessionActivity::class.java).putExtra("id", s.id)).also { it.previewSaved(s, out); settle() }
    }

    private fun undoEntry(id: String = A) = AppState.snapshots.push(DspSnapshot(id, "apply Harman (saved session)", at(9, 14), Fake.dsp()))

    // ------------------------------------------------------------------------------------------------ navigation

    @Test fun `Back goes curve, EQ tab, speaker page, speakers list, one level at a time`() {
        TimeZone.setDefault(zone)
        // speakers list → speaker page
        val h = home()
        tap(h.shellView.root, "speaker-$A")
        val toSpeaker = shadowOf(h).nextStartedActivity
        assertEquals(SpeakerActivity::class.java.name, toSpeaker.component!!.className)
        assertEquals(A, toSpeaker.getStringExtra(SpeakerActivity.EXTRA_PLAYER))
        // speaker page → a new session (filled New measurement) and a saved one (its row)
        val sp = speaker()
        tap(sp.shellView.root, "new-measurement")
        val toSession = shadowOf(sp).nextStartedActivity
        assertEquals(SessionActivity::class.java.name, toSession.component!!.className)
        assertEquals(A, toSession.getStringExtra("player_id"))
        tap(sp.shellView.root, "session-sa1")
        assertEquals("sa1", shadowOf(sp).nextStartedActivity.getStringExtra("id"))
        // in the session: a curve is pushed over the EQ tab; Back returns to the tab, then leaves the session (to the speaker page that started it)
        val a = savedSession()
        assertEquals("a saved session with a fit opens on EQ", "eq", a.screenKey)
        val curveId = a.sessionRecord!!.curves.first().id
        a.curvesScreen.openNode(curveId); settle()
        assertEquals(curveId, a.openCurveId)
        lay(a.shellView.root)
        assertNull("no bar inside a curve", ShotKit.find(a.shellView.root) { it.tag == "bar-eq" })
        @Suppress("DEPRECATION") a.onBackPressed(); settle()
        assertNull(a.curvesScreen.openNodeId); assertEquals("eq", a.screenKey); assertFalse(a.isFinishing)
        lay(a.shellView.root)
        assertNotNull("the bar is back on the tab", ShotKit.find(a.shellView.root) { it.tag == "bar-eq" })
        assertEquals("Back to the speaker", ShotKit.tagged(a.shellView.root, "header-back").contentDescription)
        @Suppress("DEPRECATION") a.onBackPressed(); settle()
        assertTrue("Back on a tab closes the session (the speaker page is under it)", a.isFinishing)
        assertNull("nothing else is opened: Back never jumps to the speakers list", shadowOf(a).nextStartedActivity)
        // the header arrow follows the same order
        val b = savedSession()
        b.curvesScreen.openNode(curveId); settle()
        assertEquals("Back to all curves", ShotKit.tagged(b.shellView.root, "header-back").contentDescription)
        tap(b.shellView.root, "header-back")
        assertNull(b.curvesScreen.openNodeId); assertFalse(b.isFinishing)
        b.showScreen("results"); settle()
        tap(b.shellView.root, "header-back")
        assertTrue("from Results the arrow closes the session too", b.isFinishing)
        // speaker page → speakers list
        tap(sp.shellView.root, "header-back")
        assertTrue(sp.isFinishing)
        assertEquals("Back to the speakers", ShotKit.tagged(sp.shellView.root, "header-back").contentDescription)
        // Settings is one level under the speakers list
        val h2 = home()
        tap(h2.shellView.root, "header-settings")
        assertEquals(SettingsActivity::class.java.name, shadowOf(h2).nextStartedActivity.component!!.className)
        done()
    }

    @Test fun `Results and EQ wait for the first spot`() {
        val a = newSession()
        lay(a.shellView.root)
        val results = ShotKit.tagged(a.shellView.root, "bar-results"); val eq = ShotKit.tagged(a.shellView.root, "bar-eq")
        assertFalse(results.isEnabled); assertFalse(eq.isEnabled)
        results.performClick(); settle()
        assertEquals("measure", a.screenKey)
        a.showScreen("eq"); settle()
        assertEquals("a tab with nothing yet falls back to Measure", "measure", a.screenKey)
        assertNotNull("the checklist is on Measure", ShotKit.find(a.shellView.root) { it.tag == "row-vol" })
        a.previewSession(Fake.liveSession()); settle()
        lay(a.shellView.root)
        assertTrue(ShotKit.tagged(a.shellView.root, "bar-results").isEnabled)
        tap(a.shellView.root, "bar-results")
        assertEquals("results", a.screenKey)
        a.showScreen("measure"); settle(); lay(a.shellView.root)
        assertNull("the checklist is gone once a spot is kept", ShotKit.find(a.shellView.root) { it.tag == "row-vol" })
        assertNotNull(ShotKit.find(a.shellView.root) { it.tag == "measured-with" })
        done()
    }

    @Test fun `the session menu holds Export, Export to, Session details and Delete, and no Compare`() {
        val a = savedSession()
        a.showScreen("results"); settle()
        val sh = a.sessionMenu(); settle()
        val tags = ShotKit.findAll(sh.root, { (it.tag as? String)?.let { t -> t.startsWith("menu-") && !t.endsWith("-label") } == true }).map { it.tag as String }
        assertEquals(listOf("menu-export", "menu-export-to", "menu-session-details", "menu-delete-session"), tags)
        sh.dismiss(); settle()
        val d = a.sessionDetails(); settle()
        val text = plain(ShotKit.findAll(d.root, { it is android.widget.TextView }).joinToString("\n") { (it as android.widget.TextView).text })
        assertTrue(text, text.contains("Speaker A") && text.contains("Volume") && text.contains("High-pass"))
        done()
    }

    @Test fun `Forget token asks with a red outline and a quiet Keep, then removes the token`() {
        AppState.init(RuntimeEnvironment.getApplication())
        // a stored token without the keystore (the store only looks for its ciphertext), as HeapDumpSaveUiTest does
        val f = app.roomeq.android.SecureStore::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        (f.get(AppState.secure) as android.content.SharedPreferences).edit().putString("iv", "bm90LWFuLWl2").putString("ct", "bm90LWEtdG9rZW4=").commit()
        assertTrue(AppState.secure.hasToken())
        val s = settings()
        val before = AppState.credentialsVersion
        val d = s.askForgetToken()!!; settle()
        assertEquals("Forget token", d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals("Keep", d.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle()
        assertTrue("Keep keeps it", AppState.secure.hasToken())
        val d2 = s.askForgetToken()!!; settle()
        d2.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertFalse(AppState.secure.hasToken())
        assertEquals(before + 1, AppState.credentialsVersion)
        done()
    }

    @Test fun `the new-curve defaults rows open their sheets`() {
        val s = settings()
        val content = s.findViewById<FrameLayout>(android.R.id.content)
        // Fit defaults: the fit settings sheet in its defaults mode, titled "Fit defaults", saved with its own button
        tap(s.shellView.root, "row-fit-defaults")
        val fit = ShotKit.tagged(content, "sheet-fit-settings")
        assertNotNull("a title text 'Fit defaults'", ShotKit.find(fit) { it is android.widget.TextView && it.text.toString() == "Fit defaults" })
        assertEquals("the title is the first text of the sheet", "Fit defaults", text(fit).lineSequence().first())
        assertEquals("Save", (ShotKit.tagged(fit, "defaults-save") as android.widget.TextView).text.toString())
        assertNull("not the curve's button", ShotKit.find(fit) { it.tag == "fit-again" })
        (fit as BottomSheetView).dismiss(); settle()
        assertNull("closed", ShotKit.find(content) { it.tag == "sheet-fit-settings" })
        // Distortion limits: the small editor of H2, H3 and H4-H5
        tap(s.shellView.root, "row-distortion-limits")
        val dist = ShotKit.tagged(content, "sheet-distortion-defaults")
        assertEquals("Distortion limits", text(dist).lineSequence().first())
        listOf("dist-0", "dist-1", "dist-2", "dist-save", "dist-reset").forEach { assertNotNull(it, ShotKit.find(dist) { v -> v.tag == it }) }
        (dist as BottomSheetView).dismiss(); settle()
        done()
    }

    @Test fun `the speaker page never settles a pending save from a config it read earlier`() {
        AppState.init(RuntimeEnvironment.getApplication())
        // a save whose answer was lost: its record waits for the next fresh read; the page's config is older and does not have it
        val pending = OurFingerprint(A, 0, "a-save-not-in-this-config")
        AppState.fingerprints.remove(A); AppState.fingerprints.putPending(pending)
        val sp = speaker()
        sp.previewDsp(Fake.dsp()); settle()
        sp.render(); sp.dspSheet(); settle()
        assertEquals("still pending after the state card and the DSP sheet", pending.hash, AppState.fingerprints.getPending(A)?.hash)
        assertNull("nothing committed from the old config", AppState.fingerprints.get(A))
        AppState.fingerprints.clearPending(A)
        done()
    }

    @Test fun `the speakers of stored sessions stay listed when Music Assistant is down or does not list them`() {
        TimeZone.setDefault(zone)
        AppState.init(RuntimeEnvironment.getApplication())
        val store = AppState.sessionStore
        val id = "20261204-185804-struct-0001"
        store.save(SavedSession(id, at(18, 58, 4), at(19, 10, 4), "v0.3.8", 40, A, "Speaker A", "32", MeasureKind.RAW, SessionStatus.ENDED,
            app.roomeq.android.engine.SessionSettings(A, "Speaker A")))
        try {
            // Music Assistant down: the speaker of the stored session is a row, marked not connected
            val h = build(HomeActivity::class.java, preview(HomeActivity::class.java)).also { it.nowMs = { now } }
            h.previewConnectError(); h.previewSessions(store.list().filter { it.id == id }); settle(); lay(h.shellView.root)
            val row = text(ShotKit.tagged(h.shellView.root, "speaker-$A"))
            assertTrue(row, row.contains("Speaker A") && row.contains("Not connected"))
            assertNotNull("the banner offers Reconnect", ShotKit.find(h.shellView.root) { it.tag == "reconnect" })
            tap(h.shellView.root, "speaker-$A")
            val toPage = shadowOf(h).nextStartedActivity
            assertEquals(SpeakerActivity::class.java.name, toPage.component!!.className)
            assertEquals(A, toPage.getStringExtra(SpeakerActivity.EXTRA_PLAYER))
            // connected, but Music Assistant no longer lists that speaker (renamed, removed or imported): the row says so
            h.showPlayers("2.7.0", players().filter { it.playerId != A }); settle(); lay(h.shellView.root)
            assertTrue(text(ShotKit.tagged(h.shellView.root, "speaker-$A")).contains("Not in Music Assistant"))
            // its page needs no Music Assistant: the session opens, exports and deletes
            val sp = build(SpeakerActivity::class.java, toPage.putExtra(HomeActivity.EXTRA_PREVIEW, true)).also { it.nowMs = { now } }
            val mine = store.list().filter { it.id == id }
            sp.previewSessions(mine); settle()
            tap(sp.shellView.root, "session-$id")
            assertEquals(id, shadowOf(sp).nextStartedActivity.getStringExtra("id"))
            val menu = sp.sessionMenu(mine.single()); settle()
            ShotKit.tagged(menu.root, "menu-export").performClick(); settle()
            val export = shadowOf(sp).nextStartedActivity
            assertEquals(id, export.getStringExtra("id")); assertEquals(SessionActivity.THEN_EXPORT, export.getStringExtra(SessionActivity.EXTRA_THEN))
            val ask = sp.askDelete(mine.single())!!; settle()
            ask.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
            assertTrue("deleted", store.list().none { it.id == id })
        } finally { store.delete(id); done() }
    }

    @Test fun `the Method sheet changes the sample rate only while Music Assistant leaves it open`() {
        fun pick(open: Boolean) = app.roomeq.android.ma.RatePick(44_100, open, "reason", 44_100, if (open) listOf(44_100, 48_000) else listOf(44_100), emptyList(),
            app.roomeq.android.ma.PlayerRates(listOf(app.roomeq.android.ma.RateBits(44_100, 16)) + if (open) listOf(app.roomeq.android.ma.RateBits(48_000, 16)) else emptyList(),
                app.roomeq.android.ma.RatesSource.SAMPLE_RATES_SETTING))
        val n = newSession()
        n.previewRatePick = pick(open = false)
        val fixed = n.measureTab.modeSheet(); settle()
        assertNull("a settled rate is not offered for change", ShotKit.find(fixed.root) { it.tag == "mode-rate" })
        assertTrue(plain((ShotKit.tagged(fixed.root, "mode-rate-value") as android.widget.TextView).text.toString()).startsWith("Test-sound sample rate: "))
        fixed.dismiss(); settle()
        n.previewRatePick = pick(open = true)
        val open = n.measureTab.modeSheet(); settle()
        assertNotNull("an open rate is confirmed here or on the checklist", ShotKit.find(open.root) { it.tag == "mode-rate" })
        n.previewRatePick = pick(open = true).confirmed()
        open.dismiss(); settle()
        val confirmed = n.measureTab.modeSheet(); settle()
        assertNull("once confirmed it is read only", ShotKit.find(confirmed.root) { it.tag == "mode-rate" })
        confirmed.dismiss(); settle()
        done()
    }

    @Test fun `the speakers list states what is on each speaker from this phone's records`() {
        val list = summaries()
        val on = HomeText.speakerState(A, list, "apply Harman (saved session)", now, zone = zone)
        assertEquals("Room EQ on · Harman · 15 filters", plain(on.state))
        assertEquals("Applied 9:14 AM · measured yesterday", plain(on.measured!!))
        assertTrue(on.onSpeaker)
        val off = HomeText.speakerState(B, list, null, now, stereoPair = true, zone = zone)
        assertEquals("No Room EQ on the speaker", off.state)
        assertEquals("Stereo pair · measured Dec 3", plain(off.measured!!))
        val never = HomeText.speakerState("up_speaker_c", list, null, now, zone = zone)
        assertEquals("Not measured yet", never.state); assertNull(never.measured)
        // without an undo entry naming the curve, the session's target names it
        assertEquals("Room EQ on · Harman · 15 filters", plain(HomeText.speakerState(A, list, null, now, zone = zone).state))
        assertEquals(15, HomeText.filterCount("Most accurate (15\u00A0filters)"))
        assertEquals("Harman", HomeText.appliedCurve("apply Harman (raw)"))
        assertNull(HomeText.appliedCurve("disable ours (refine)"))
        assertEquals("today", HomeText.dayText(at(8, 0), now, zone))
        assertEquals("yesterday", HomeText.dayText(at(8, 0, 4), now, zone))
    }

    // ------------------------------------------------------------------------------------------------ screenshots

    private fun dir(tag: String) = File("build/screenshots-redesign/structure/$tag").apply { mkdirs() }

    private fun save(bmp: Bitmap, name: String, tag: String) {
        val f = File(dir(tag), "$name.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        assertTrue(f.length() > 1000)
    }

    private fun screen(a: android.app.Activity, shell: Shell, name: String, tag: String) {
        settle()
        val dm = a.resources.displayMetrics
        ShotKit.layout(shell.root, dm.widthPixels, dm.heightPixels)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(shell.pal.bg); shell.root.draw(it) }
        save(bmp, name, tag)
    }

    private fun sheet(a: android.app.Activity, shell: Shell, sh: Sheet, name: String, tag: String) {
        settle()
        val dm = a.resources.displayMetrics
        ShotKit.layout(shell.root, dm.widthPixels, dm.heightPixels)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(shell.pal.bg); shell.root.draw(c); c.drawColor(Color.argb(115, 0, 0, 0))
        val v = sh.root
        v.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec((dm.heightPixels * 0.78).toInt(), MeasureSpec.AT_MOST))
        v.layout(0, 0, v.measuredWidth, v.measuredHeight)
        c.save(); c.translate(0f, (dm.heightPixels - v.measuredHeight).toFloat()); v.draw(c); c.restore()
        save(bmp, name, tag)
        sh.dismiss(); settle()
    }

    private fun shots(tag: String) {
        TimeZone.setDefault(zone)
        undoEntry()
        // the speakers list, connected and with the connection down
        val h = home()
        screen(h, h.shellView, "01-home-speakers", tag)
        h.previewConnectError(); screen(h, h.shellView, "02-home-reconnect", tag)
        // a speaker's page, its menus and the DSP view
        val sp = speaker()
        sp.previewDsp(Fake.dsp()); screen(sp, sp.shellView, "03-speaker", tag)
        sheet(sp, sp.shellView, sp.speakerMenu(), "04-speaker-menu", tag)
        sheet(sp, sp.shellView, sp.sessionMenu(summaries()[0]), "05-speaker-session-menu", tag)
        sheet(sp, sp.shellView, sp.dspSheet(), "06-speaker-dsp", tag)
        sheet(sp, sp.shellView, sp.speakerTypeSheet(), "07-speaker-type", tag)
        // Settings and its sheets
        val st = settings()
        st.previewSounds("Test sounds OK: made and fetched over https", at(9, 12))
        screen(st, st.shellView, "08-settings", tag)
        sheet(st, st.shellView, st.maSheet(), "09-settings-music-assistant", tag)
        sheet(st, st.shellView, st.soundsSheet(), "10-settings-test-sounds", tag)
        sheet(st, st.shellView, st.diagnosticsSheet(), "11-settings-diagnostics", tag)
        // a new session of a left and right pair: the Before you measure checklist
        AppState.speakerLayouts.put(B, SpeakerLayout.TWO_SIDES)
        val n = newSession()
        n.previewChannels("stereo", ChannelMode.INDIVIDUAL)
        n.previewMic(true, Fake.cal, "calibration.txt", Fake.level)
        n.previewVolume(32.0)
        screen(n, n.shellView, "12-measure-before-you-measure", tag)
        sheet(n, n.shellView, n.measureTab.modeSheet(), "13-sheet-method", tag)
        sheet(n, n.shellView, n.measureTab.sweepsSheet(), "14-sheet-speakers", tag)
        // a measured session: Measure with its Measured with line, Results, the EQ tab, the pushed curve, the session menu
        val a = savedSession()
        a.showScreen("measure"); screen(a, a.shellView, "15-measure-measured-with", tag)
        a.showScreen("results"); screen(a, a.shellView, "16-results", tag)
        a.showScreen("eq"); screen(a, a.shellView, "17-eq-tab", tag)
        sheet(a, a.shellView, a.sessionMenu(), "18-session-menu", tag)
        sheet(a, a.shellView, a.sessionDetails(), "19-session-details", tag)
        a.curvesScreen.openNode(a.sessionRecord!!.curves.first().id); settle()
        screen(a, a.shellView, "20-curve", tag)
        done()
    }

    companion object {
        const val A = "up_speaker_a"
        const val B = "up_speaker_b"
    }
}
