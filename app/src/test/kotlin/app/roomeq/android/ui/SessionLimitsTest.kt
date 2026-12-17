package app.roomeq.android.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.FitParams
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedCal
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionFile
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.KitButton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

/**
 * A session's own distortion limits, edited on Results › Distortion › Limits: Save writes them into the session (its settings and its file),
 * Results judges the spots with them at once (findings, green line, numbers, spot rows, the chart's limit lines), and nothing else in the session
 * file changes. A refused value saves nothing; "Use the defaults from Settings" fills in without saving. Screenshots of the editor, light and dark,
 * at 412 x 915 dp: build/screenshots-redesign/results/<light|dark>/26-28-limits-editor-*.png. Neutral names; nothing reaches Music Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class SessionLimitsTest {
    private val controllers = ArrayList<ActivityController<*>>()
    private val app get() = RuntimeEnvironment.getApplication()
    private val ids = ArrayList<String>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    @After fun done() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()
        DefaultsStore.of(app).clear()
        ids.forEach { id -> runCatching { AppState.sessionStore.delete(id) } }
    }

    // ------------------------------------------------------------------------------------------------ fixture (neutral names)

    /**
     * The example-room spots with their harmonics set against the 1-octave smoothed fundamental (what the warnings judge): H3 at [H3_PCT] (1.5 %)
     * at every frequency, between the built-in 1 % and the 2 % the tests save, and H2, H4 and H5 far under their limits.
     */
    private fun positions(): List<PositionResult> = Fake.positions.map { p ->
        val d = p.distortion!!
        val ref = d.fundamentalRefDb
        fun harmonic(k: Int, pct: Double) = DoubleArray(d.freqHz.size) { i -> if (d.harmonicDb[k - 2][i].isFinite()) ref[i] + DistortionResult.db(pct) else Double.NaN }
        p.copy(distortion = DistortionResult(d.freqHz, d.fundamentalDb, listOf(harmonic(2, 0.03), harmonic(3, H3_PCT), harmonic(4, 0.03), harmonic(5, 0.03)), d.noiseDb.map { it.copyOf() }))
    }

    /** [positions] with one fitted curve, measured on "Speaker A" with the built-in limits (H2 3 %, H3 1 %, H4-H5 0.5 %). */
    private fun session(id: String = "limits1"): Pair<SavedSession, Map<String, FitOutcome>> {
        val st = Fake.settings.copy(playerId = A, speakerName = "Speaker A")
        val s = SavedSession(id, FakeSession.at(9, 4), FakeSession.at(9, 30), "v0.3.1", 22, A, "Speaker A", "40", MeasureKind.RAW, SessionStatus.ENDED, st,
            cal = SavedCal.of(Fake.cal, "calibration.txt"), levelCheck = Fake.level)
        s.positions += positions()
        s.compressionCheck = s.positions.firstNotNullOfOrNull { p -> p.compression?.let { CompressionCheck(it, p.quietSweep, p.repeatSweep) } }
        val p = FitParams(st, listOf(0, 1, 2))
        val o = Retune.fit(s, p)
        s.fits += Retune.toStored("fit-1", FakeSession.at(9, 20), p, o)
        ids += id
        return s to mapOf("fit-1" to o)
    }

    /** Opens [s] as a saved session on Results › Distortion (all spots). */
    private fun open(s: SavedSession, out: Map<String, FitOutcome>): SessionActivity {
        val i = Intent(app, SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("id", s.id)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get()
        a.previewSaved(s, out); settle()
        a.showScreen("results"); a.resultsScreen.tab = 2; a.resultsScreen.spot = 0; a.render(); settle()
        return a
    }

    private fun layout(a: SessionActivity) = ShotKit.layout(a.findViewById<ViewGroup>(android.R.id.content), a.resources.displayMetrics.widthPixels, a.resources.displayMetrics.heightPixels)

    /** Taps the Limits row of the Distortion numbers card: the editor sheet. */
    private fun openLimits(a: SessionActivity): BottomSheetView {
        layout(a)
        ShotKit.tagged(a.shellView.root, "dist-limits").performClick(); settle()
        val sh = a.resultsScreen.sheet!!
        assertTrue("the Limits sheet is open", sh.isShowing)
        assertEquals("sheet-dist-limits", sh.tag)
        return sh
    }

    private fun field(sh: BottomSheetView, i: Int) = ShotKit.tagged(sh, "dist-$i") as EditText
    private fun type(sh: BottomSheetView, h2: String? = null, h3: String? = null, h45: String? = null) {
        h2?.let { field(sh, 0).setText(it) }; h3?.let { field(sh, 1).setText(it) }; h45?.let { field(sh, 2).setText(it) }
    }
    private fun tap(sh: BottomSheetView, tag: String) { ShotKit.tagged(sh, tag).performClick(); settle() }
    private fun limitsOf(a: SessionActivity) = DistortionDefaults.of(a.sessionRecord!!.settings)

    /** The highest H3 of [s]'s spots (% of the 1-octave smoothed fundamental, what the warnings judge). */
    private fun worstH3(s: SavedSession): Double = s.positions.maxOf { p -> p.distortion!!.judgedRelativeDb(3).filter { it.isFinite() }.maxOf { DistortionResult.percent(it) } }

    /** The spot rows' lines of numbers (the Measure list), judged with the session's limits. */
    private fun rows(a: SessionActivity): List<String> = a.sessionRecord!!.positions.indices.map { a.resultsScreen.spotSummary(it).second }
    private fun screen(a: SessionActivity): String { layout(a); return ShotKit.text(a.shellView.root) }
    private fun h3Finding(a: SessionActivity) = "Third harmonic (H3) over its limit" in screen(a)
    private fun h3Limit(a: SessionActivity): Double {
        layout(a)
        val charts = ShotKit.findAll(a.shellView.root, { it is CurveView }).map { it as CurveView }
        val line = charts.flatMap { it.series }.firstOrNull { it.name.startsWith("H3 limit") }
        assertNotNull("the Distortion chart draws the H3 limit line", line)
        return line!!.db[0]
    }

    // ------------------------------------------------------------------------------------------------ behaviour

    @Test fun `Save makes the limits the session's own and Results judges the spots with them at once`() {
        val (s, out) = session()
        val a = open(s, out)
        val worst = worstH3(s)
        val loose = 2.0
        assertTrue("precondition: the fixture's H3 is between the built-in 1 % and $loose % ($worst %)", worst > 1.0 && worst < loose)
        // with the limits the session was measured with: the H3 warning on the Distortion tab, on a spot row and in the numbers card
        assertEquals(DistortionDefaults.BUILT_IN, limitsOf(a))
        assertTrue("an H3 finding with the built-in limits", h3Finding(a))
        assertTrue("a spot row names H3 over its limit", rows(a).any { "H3 up to" in it })
        assertEquals(1.0, h3Limit(a), 1e-9)

        // H3 above every H3 point of the spots: the H3 finding goes, and every place that judges follows
        var sh = openLimits(a)
        type(sh, h3 = "2"); tap(sh, "limits-save")
        assertFalse("the sheet closes after Save", sh.isShowing)
        assertEquals(DistortionDefaults(3.0, loose, 0.5), limitsOf(a))
        assertFalse("no H3 finding once its limit is above the spots' H3", h3Finding(a))
        assertTrue(screen(a), screen(a).contains("H3 over its limit\nnone"))
        assertTrue("no spot row names H3 over its limit", rows(a).none { "H3 up to" in it })
        assertEquals("the H3 limit line moves", loose, h3Limit(a), 1e-9)

        // back to 1 %: the finding comes back
        sh = openLimits(a)
        assertEquals("the editor opens with the session's limits", "2", field(sh, 1).text.toString())
        type(sh, h3 = "1"); tap(sh, "limits-save")
        assertTrue("the H3 finding is back at 1 %", h3Finding(a))
        assertEquals(1.0, h3Limit(a), 1e-9)

        // every limit at 30 %: no distortion warning anywhere, and the green line says so
        sh = openLimits(a)
        type(sh, "30", "30", "30"); tap(sh, "limits-save")
        val things = a.resultsScreen.attentionLines()
        assertTrue(things.toString(), things.none { (t, x) -> "over its limit" in t || "over its limit" in x })
        layout(a)
        val ok = ShotKit.text(ShotKit.tagged(a.shellView.root, "ok-line"))
        assertTrue(ok, ok.contains("distortion within limits"))
        assertTrue(rows(a).toString(), rows(a).all { "distortion within limits" in it })
    }

    @Test fun `the editor has the three fields, a filled Save, a quiet Cancel and a quiet defaults action`() {
        val (s, out) = session()
        val a = open(s, out)
        val sh = openLimits(a)
        val text = ShotKit.text(sh)
        assertTrue(text, text.contains("Changes this session's warnings only. The measurements and fits stay the same."))
        for (l in listOf("Distortion limit H2 (%)", "Distortion limit H3 (%)", "Distortion limit H4 and H5 (%)")) assertTrue(l, text.contains(l))
        assertEquals(listOf("3", "1", "0.5"), (0..2).map { field(sh, it).text.toString() })
        assertEquals(KitButton.Kind.FILLED, (ShotKit.tagged(sh, "limits-save") as KitButton).kind)
        assertEquals(KitButton.Kind.TEXT, (ShotKit.tagged(sh, "limits-cancel") as KitButton).kind)
        val defaults = ShotKit.tagged(sh, "limits-defaults") as KitButton
        assertEquals(KitButton.Kind.TEXT, defaults.kind)
        assertEquals("Use the defaults from Settings", defaults.text.toString())
        // Cancel keeps what the session has
        type(sh, h2 = "5"); tap(sh, "limits-cancel")
        assertFalse(sh.isShowing)
        assertEquals(DistortionDefaults.BUILT_IN, limitsOf(a))
    }

    @Test fun `a refused value says why and saves nothing`() {
        val (s, out) = session()
        val a = open(s, out)
        val fileBefore = AppState.sessionStore.text(s.id)
        val sh = openLimits(a)
        val err = ShotKit.tagged(sh, "dist-error") as TextView
        assertEquals(View.GONE, err.visibility)
        for ((typed, why) in listOf("40" to "Distortion limits must be", "0.05" to "Distortion limits must be", "" to "H3 limit: enter a number")) {
            type(sh, h3 = typed); tap(sh, "limits-save")
            assertTrue("'$typed' keeps the sheet open", sh.isShowing)
            assertEquals(View.VISIBLE, err.visibility)
            assertTrue("'$typed': ${err.text}", err.text.toString().startsWith(why))
            assertEquals("'$typed' changes nothing", DistortionDefaults.BUILT_IN, limitsOf(a))
            assertEquals("'$typed' writes nothing", fileBefore, AppState.sessionStore.text(s.id))
            // the same check as SessionSettings and Settings: a value out of range is told the range, with its unit
            if (why.startsWith("Distortion")) assertTrue(err.text.toString(), err.text.toString().contains("30\u00A0%"))
        }
    }

    @Test fun `Use the defaults from Settings fills in the saved defaults without saving them`() {
        val saved = DistortionDefaults(4.0, 2.5, 0.8)
        DefaultsStore.of(app).saveDistortion(saved)
        val (s, out) = session()
        val a = open(s, out)
        val fileBefore = AppState.sessionStore.text(s.id)
        val sh = openLimits(a)
        assertEquals("the editor starts from the session's own limits, not the defaults", listOf("3", "1", "0.5"), (0..2).map { field(sh, it).text.toString() })
        tap(sh, "limits-defaults")
        assertEquals(listOf("4", "2.5", "0.8"), (0..2).map { field(sh, it).text.toString() })
        assertTrue("the sheet stays open", sh.isShowing)
        assertEquals("filling in saves nothing", DistortionDefaults.BUILT_IN, limitsOf(a))
        assertEquals("and writes nothing", fileBefore, AppState.sessionStore.text(s.id))
        tap(sh, "limits-cancel")
        assertEquals(DistortionDefaults.BUILT_IN, limitsOf(a))
        assertEquals("the defaults themselves are untouched", saved, DefaultsStore.of(app).distortion())
    }

    @Test fun `the saved limits are in the session file, a reload keeps them and the export has them`() {
        val (s, out) = session()
        val a = open(s, out)
        val sh = openLimits(a)
        type(sh, "4", "2", "0.7"); tap(sh, "limits-save")
        val want = DistortionDefaults(4.0, 2.0, 0.7)
        // a restart: the file read again
        val back = AppState.sessionStore.load(s.id)
        assertNotNull("the session file was written", back)
        assertEquals(want, DistortionDefaults.of(back!!.settings))
        // opened again, the Results screen judges with them
        val b = open(back, out)
        assertEquals(want, limitsOf(b))
        assertEquals(2.0, h3Limit(b), 1e-9)
        assertEquals(listOf("4", "2", "0.7"), openLimits(b).let { e -> (0..2).map { field(e, it).text.toString() } })
        // the export's settings name them
        val export = Json.parseToJsonElement(b.exportText()!!).jsonObject
        val lim = export["settings"]?.jsonObject?.get("distortion_limits_pct")?.jsonObject
        assertNotNull("the export's settings have distortion_limits_pct", lim)
        assertEquals(4.0, lim!!["h2"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(2.0, lim["h3"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(0.7, lim["h4_h5"]!!.jsonPrimitive.double, 1e-9)
    }

    @Test fun `Save changes nothing in the session file but the limits`() {
        val (s, out) = session()
        val a = open(s, out)
        // what the file would hold for this session before the change (the store writes SessionFile.encode of it)
        val before = Json.parseToJsonElement(SessionFile.encode(a.sessionRecord!!)).jsonObject
        val sh = openLimits(a)
        type(sh, "4", "2", "0.7"); tap(sh, "limits-save")
        val after = Json.parseToJsonElement(AppState.sessionStore.text(s.id)!!).jsonObject
        // the spots, curves, fits, events and applied state: byte for byte the same. Left out: the settings block (the change), the time of the
        // save, and each spot's "quality" list, which the file writes from the limits (the warnings; never read back, Results judges again)
        assertEquals(sameParts(before).toString(), sameParts(after).toString())
        // the settings block: only the three limits differ
        val sb = before["settings"]!!.jsonObject; val sa = after["settings"]!!.jsonObject
        assertEquals(JsonObject(sb - DIST_KEYS).toString(), JsonObject(sa - DIST_KEYS).toString())
        assertEquals(listOf(4.0, 2.0, 0.7), DIST_KEYS.map { sa[it]!!.jsonPrimitive.double })
        // the spots' quality lists are the ones of the new limits
        val ps = after["root"]!!.jsonObject["positions"]!!.jsonArray
        a.sessionRecord!!.positions.forEachIndexed { i, p ->
            assertEquals(SessionFile.qualityJson(p, a.sessionRecord!!.settings.distortionLimits).toString(), ps[i].jsonObject["quality"].toString())
        }
        // the curve and its fit keep the limits they were made with
        val curve = after["curves"]!!.jsonArray[0].jsonObject
        assertEquals(1.0, curve["settings"]!!.jsonObject["dist_h3_pct"]!!.jsonPrimitive.double, 1e-9)
    }

    @Test fun `a fit made after the change keeps the session's limits and leaves the earlier fit as it was`() {
        val (s, out) = session()
        val a = open(s, out)
        val sh = openLimits(a)
        type(sh, h3 = "2"); tap(sh, "limits-save")
        val rec = a.sessionRecord!!
        val curve = rec.curves.first()
        assertEquals("precondition: the curve kept the limits it was added with", 1.0, curve.settings.distH3Pct, 1e-9)
        a.fitNode(curve.id, a.curvesScreen.settingsOf(curve.id))
        assertTrue("the fit finished", waitFor(120_000) { rec.fits.size == 2 })
        settle()
        assertEquals("a fit stores its settings as the session's: they carry the session's limits", 2.0, rec.settings.distH3Pct, 1e-9)
        assertEquals(2.0, rec.fits.last().params.settings.distH3Pct, 1e-9)
        assertEquals("the earlier fit is untouched", 1.0, rec.fits.first().params.settings.distH3Pct, 1e-9)
    }

    // ------------------------------------------------------------------------------------------------ screenshots

    @Test fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private fun shots(tag: String) {
        val (s, out) = session("limits-$tag")
        val a = open(s, out)
        val sh = openLimits(a)
        shot(a, "26-limits-editor", tag)
        type(sh, "4", "2", "0.7")
        shot(a, "27-limits-editor-edited", tag)
        type(sh, h3 = "40"); tap(sh, "limits-save")
        assertEquals(View.VISIBLE, ShotKit.tagged(sh, "dist-error").visibility)
        shot(a, "28-limits-editor-refused", tag)
    }

    /** The window content (the shell and the sheet over it), as the phone shows it. */
    private fun shot(a: Activity, name: String, tag: String) {
        settle()
        val dm = a.resources.displayMetrics
        val root = a.findViewById<ViewGroup>(android.R.id.content)
        ShotKit.layout(root, dm.widthPixels, dm.heightPixels)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(Pal.of(a).bg); root.draw(it) }
        val f = File(File("build/screenshots-redesign/results/$tag").apply { mkdirs() }, "$name.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        assertTrue(f.length() > 1000)
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** Pumps the main looper (the fit reports back from its worker thread through it) until [cond] holds or [ms] passed. */
    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > end) return false
            Thread.sleep(25); settle()
        }
        return true
    }

    /** The session file without its settings block, its save time and the spots' quality lists. */
    private fun sameParts(o: JsonObject): JsonElement = noQuality(JsonObject(o - setOf("settings", "updated_ms")))

    private fun noQuality(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.filterKeys { it != "quality" }.mapValues { noQuality(it.value) })
        is JsonArray -> JsonArray(e.map { noQuality(it) })
        else -> e
    }

    private companion object {
        const val A = "player_a"
        const val H3_PCT = 1.5
        val DIST_KEYS = listOf("dist_h2_pct", "dist_h3_pct", "dist_h45_pct")
    }
}
