package app.roomeq.android.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import app.roomeq.android.AppState
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.SpotResult
import app.roomeq.android.core.analysis.SweepFlag
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedCal
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionFile
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SideCheck
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import app.roomeq.android.engine.positionsOf
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ui.kit.KitButton
import org.junit.After
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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
import java.util.TimeZone

/**
 * The Measure and Results tabs of the redesign (mockup screens 4 to 8), light and dark at 412 x 915 dp: before the first spot (checklist and
 * its sheets), during a spot (sweeps, moving mic, Individual), between spots (1, 3 and 5 spots, the spot menu, the side check), and every
 * Results tab with and without findings, the stereo Left / Right / Both state and the sheets. The curves are the example-room fixtures with
 * neutral names. Files: build/screenshots-redesign/measure/<light|dark>/ and .../results/<light|dark>/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class MeasureResultsRedesignShotsTest {
    private val controllers = ArrayList<ActivityController<*>>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    @After fun done() { controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear() }
    private val NB = "\u00A0"
    private val zone = TimeZone.getTimeZone("America/New_York")

    // ------------------------------------------------------------------------------------------------ fixtures (neutral names)

    private fun live(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", A).putExtra("name", "Speaker A")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { settle(); it.previewMic(true, Fake.cal, "calibration.txt", Fake.level); it.previewVolume(32.0); settle() }
    }

    /** The example-room session (3 spots and a fit), with a neutral speaker; [spots] spots (more than 3: copies of spots 2 and 3 under new names). */
    private fun example(spots: Int = 3): SavedSession {
        val f = File("../engine/src/test/resources/sessions/example-room-1.json")
        assertTrue("fixture not found at ${f.absoluteFile.normalize()} (run from the app module dir)", f.isFile)
        val s = SessionFile.decode(f.readText())
        val n = SavedSession(s.id, s.createdAtMs, s.updatedAtMs, s.appVersion, s.appVersionCode, A, "Speaker A", s.volumeText, s.kind, s.status, s.settings, cal = s.cal, levelCheck = s.levelCheck)
        val ps = s.positions.toMutableList()
        var k = ps.size
        while (ps.size < spots) { val src = s.positions[1 + (ps.size % 2)]; k++; ps += src.copy(name = "Spot $k", isMlp = false, compression = null, spotId = 0) }
        n.positions += ps.take(spots)
        n.compressionCheck = s.compressionCheck
        if (spots == s.positions.size) n.fits += s.fits
        return n
    }

    /** The fit of the fixture as the app shows it, worked out on the fixture as decoded (the same spots and fit as [example]'s copy). */
    private fun outcomes(s: SavedSession): Map<String, FitOutcome> {
        val f = File("../engine/src/test/resources/sessions/example-room-1.json")
        val o = SessionFile.decode(f.readText())
        return o.fits.firstOrNull()?.takeIf { fit -> s.fits.any { it.id == fit.id } }?.let { mapOf(it.id to Retune.show(o, it)) } ?: emptyMap()
    }

    /** A left and right pair measured Individual, with a neutral speaker ([spots] spots, each a left and a right block). */
    private fun stereo(spots: Int = 3, check: SideCheck? = null): SavedSession {
        val s = SavedSession("sta", FakeSession.at(9, 4), FakeSession.at(9, 30), "v0.3.1", 22, A, "Speaker A", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS,
            Fake.settings.copy(highPass = HighPass(24, 30.0)), cal = SavedCal.of(Fake.cal, "calibration.txt"), levelCheck = Fake.level)
        s.channelMode = ChannelMode.INDIVIDUAL; s.outputChannels = "stereo"; s.speakerLayout = SpeakerLayout.TWO_SIDES
        s.positions += FakeSession.stereoPositions.take(spots * 2)
        for (sd in Side.entries) s.positionsOf(sd).firstNotNullOfOrNull { p -> p.compression?.let { CompressionCheck(it, p.quietSweep, p.repeatSweep) } }?.let { s.compressionBySide[sd] = it }
        s.sideCheck = check
        return s
    }

    /**
     * The fixture's 3 spots with every quality check clean: a flat 60 dB SNR (no low-SNR range, no volume advice), harmonics 70 dB under the
     * fundamental (no distortion warning, note or headroom advice), no sweep flags; the first spot keeps its compression check (OK).
     */
    private fun cleanPositions(): List<PositionResult> = Fake.positions.map { p ->
        fun FrequencyResponse.flat() = copy(snrDb = DoubleArray(freqHz.size) { 60.0 })
        val d = p.distortion!!
        val dist = DistortionResult(d.freqHz, d.fundamentalDb, d.harmonicDb.map { h -> DoubleArray(h.size) { i -> if (h[i].isFinite()) d.fundamentalDb[i] - 70.0 else Double.NaN } }, d.noiseDb.map { it.copyOf() })
        val sp = p.spot?.let { SpotResult(it.response.flat(), it.usedIndices, it.flags.map { emptySet<SweepFlag>() }, true, emptyList()) }
        p.copy(response = p.response.flat(), sweeps = p.sweeps.map { it.flat() }, spot = sp, warnings = emptyList(), clippedSamples = 0, distortion = dist)
    }

    /** A session of [cleanPositions] with settings (the checks run), measured with a 30 Hz high-pass, a neutral speaker. */
    private fun clean(): SavedSession {
        val s = SavedSession("cln", FakeSession.at(9, 4), FakeSession.at(9, 30), "v0.3.1", 22, A, "Speaker A", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS,
            Fake.settings.copy(highPass = HighPass(24, 30.0)), cal = SavedCal.of(Fake.cal, "calibration.txt"), levelCheck = Fake.level)
        s.positions += cleanPositions()
        s.compressionCheck = s.positions.firstNotNullOfOrNull { p -> p.compression?.let { CompressionCheck(it, p.quietSweep, p.repeatSweep) } }
        return s
    }

    /** The checklist of a spot a few steps in. */
    private fun steps(plan: StepPlan, vararg msgs: String): Pair<StepChecklist, String?> {
        val m = StepChecklist(plan)
        m.speakerChecked("32$NB%")
        val ins = MeasureInstruction(); var instr: String? = null; var now = System.currentTimeMillis() - 20_000
        for (msg in msgs) { now += 700; m.onProgress(msg, now); ins.from(msg.replace(NB, " "))?.let { instr = it } }
        return m to instr
    }

    private fun capture(name: String) = arrayOf(
        "Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound",
        "Starting the test sound: https://phone.example.invalid/sweep.flac",
        "Music Assistant reports Speaker A playing after 0.9${NB}s",
        "Sound detected 1.4${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)",
        "Timing reference found 1203${NB}ms after the play command (52${NB}dB above the room noise)",
    )

    private fun sweepPlan(name: String, title: String = name) = StepPlan(name, MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, firstSpot = false, prepares = false, title = title)

    /** Puts a spot card up with a live mic reading (the meter between the room noise and clipping). */
    private fun card(a: SessionActivity, plan: StepPlan, vararg msgs: String): SpotCard {
        val (m, instr) = steps(plan, *msgs)
        val c = a.previewSpotCard(m, instr); settle()
        c.levelSource = { SpotCard.LevelReading(-38.1, -82.0) }
        a.render(); settle()
        return c
    }

    // ------------------------------------------------------------------------------------------------ drawing

    private fun out(area: String, tag: String) = File("build/screenshots-redesign/$area/$tag").apply { mkdirs() }

    /** The whole window content (the shell and any kit sheet over it), as the phone shows it. */
    private fun shot(a: Activity, area: String, name: String, tag: String) {
        settle()
        val dm = a.resources.displayMetrics
        val root = a.findViewById<ViewGroup>(android.R.id.content)
        ShotKit.layout(root, dm.widthPixels, dm.heightPixels)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(Pal.of(a).bg); root.draw(it) }
        save(bmp, area, name, tag)
    }

    /** The scrolling content of the shell, full length. */
    private fun full(a: SessionActivity, area: String, name: String, tag: String) {
        settle()
        val dm = a.resources.displayMetrics
        ShotKit.layout(a.shellView.root, dm.widthPixels, dm.heightPixels)
        val col = (ShotKit.find(a.shellView.root) { it is android.widget.ScrollView } as android.widget.ScrollView).getChildAt(0)
        col.measure(View.MeasureSpec.makeMeasureSpec(col.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)); col.layout(0, 0, col.measuredWidth, col.measuredHeight)
        val bmp = Bitmap.createBitmap(col.width, col.measuredHeight.coerceAtLeast(10), Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(Pal.of(a).bg); col.draw(it) }
        save(bmp, area, "$name-full", tag)
    }

    private fun save(bmp: Bitmap, area: String, name: String, tag: String) {
        val f = File(out(area, tag), "$name.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        assertTrue(f.length() > 1000)
    }

    private fun closeSheet(a: SessionActivity) { a.measureTab.openSheet?.dismiss(); settle() }

    // ------------------------------------------------------------------------------------------------ shots

    @Test fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private fun shots(tag: String) {
        TimeZone.setDefault(zone)
        out("measure", tag).listFiles()?.forEach { it.delete() }; out("results", tag).listFiles()?.forEach { it.delete() }
        measureShots(tag)
        resultsShots(tag)
    }

    private fun measureShots(tag: String) {
        // before the first spot: the checklist, the first-spot card, \"Measure main spot\"; then each row's sheet
        run {
            val a = live()
            a.previewOtherEq(Fake.otherEqLive, listOf("input gain +3${NB}dB"), 1 to HighPass(24, 30.0))
            shot(a, "measure", "01-before-first-spot", tag)
            for ((row, name) in listOf("mic" to "02-sheet-microphone", "vol" to "03-sheet-volume", "hp" to "04-sheet-high-pass", "oeq" to "05-sheet-other-eq", "mode" to "06-sheet-method")) {
                a.measureTab.openRow(row); shot(a, "measure", name, tag); closeSheet(a)
            }
            // Method with the moving mic chosen: the time stepper stops at 10 and 60 s
            a.modeMoving = true; a.mmSeconds = 60.0; a.render()
            a.measureTab.modeSheet(); shot(a, "measure", "07-sheet-method-moving-mic", tag); closeSheet(a)
            a.modeMoving = false; a.mmSeconds = 45.0; a.render()
        }
        // a stereo pair: the Speakers row, its sheet, the sample rate to confirm
        run {
            AppState.speakerLayouts.put(A, SpeakerLayout.TWO_SIDES)
            val a = live(); a.previewChannels("stereo", ChannelMode.INDIVIDUAL)
            a.previewRatePick = app.roomeq.android.ma.RatePick(44_100, true, "Music Assistant lists 44.1 kHz and 48 kHz and does not say which one the speaker uses", 44_100, listOf(44_100, 48_000), emptyList(),
                app.roomeq.android.ma.PlayerRates(listOf(app.roomeq.android.ma.RateBits(44_100, 16), app.roomeq.android.ma.RateBits(48_000, 16)), app.roomeq.android.ma.RatesSource.SAMPLE_RATES_SETTING))
            a.render(); shot(a, "measure", "08-before-first-spot-stereo", tag)
            a.measureTab.sweepsSheet(); shot(a, "measure", "09-sheet-speakers", tag); closeSheet(a)
            a.measureTab.rateSheet(); shot(a, "measure", "09b-sheet-sample-rate", tag); closeSheet(a)
            // the Method sheet with its Advanced group open: the test-sound sample rate to confirm
            val ms = a.measureTab.modeSheet(); settle()
            ShotKit.tagged(ms, "advanced").performClick(); settle()
            assertNotNull("the sample rate is in Advanced", ShotKit.find(ms) { it.tag == "mode-rate" || it.tag == "mode-rate-value" })
            shot(a, "measure", "09c-sheet-method-advanced", tag); closeSheet(a)
            AppState.speakerLayouts.put(A, SpeakerLayout.ONE)
        }
        // during a spot: sweep 2 of 3, the step log open, the moving mic, an Individual pair (the right side playing)
        run {
            val a = live(); a.previewSession(example(2)); a.showScreen("measure")
            card(a, sweepPlan("Spot 3"), "Spot 3: sweep 1 of 3", *capture("Spot 3"), "Capture done: 13.0${NB}s recorded", "Spot 3: nudge the mic a few inches now (next sweep in 4${NB}s)", "Spot 3: sweep 2 of 3", *capture("Spot 3"))
            shot(a, "measure", "10-during-spot-sweep", tag)
            val c = card(a, sweepPlan("Spot 3"), "Spot 3: sweep 1 of 3", *capture("Spot 3"), "Spot 3: nudge the mic a few inches now (next sweep in 4${NB}s)")
            shot(a, "measure", "11-during-spot-nudge", tag)
            c.setDetailsOpen(true); a.render(); shot(a, "measure", "12-during-spot-details", tag)
            a.previewSpotEnds(); settle()
            val mv = StepPlan("Moving mic 3", MeasureMode.MOVING_MIC, MeasureKind.RAW, movingSeconds = 45.0, title = "Moving mic 3")
            card(a, mv, "Mic started (48${NB}kHz); recording 3${NB}s of room noise before the sound", "Starting the test sound: https://phone.example.invalid/pink.flac",
                "Music Assistant reports Speaker A playing after 0.9${NB}s", "Sound detected 1.4${NB}s after the play command (-30.0${NB}dBFS; room noise -72.0${NB}dBFS)",
                "Moving mic 3: test sound heard - move the mic slowly around the listening area", "Moving mic 3: 12 of 45 s integrated")
            shot(a, "measure", "13-during-moving-mic", tag)
            a.previewSpotEnds(); settle()
        }
        run {
            val a = live(); a.previewSession(stereo(1)); a.showScreen("measure")
            val c = card(a, sweepPlan("Spot 2 \u00B7 Right"), "Spot 2 \u00B7 Right: sweep 1 of 3", *capture("Spot 2"), "Spot 2 \u00B7 Right: nudge the mic a few inches now (next sweep in 4${NB}s)", "Spot 2 \u00B7 Right: sweep 2 of 3", *capture("Spot 2"))
            assertEquals("Right speaker \u00B7 Step 3 of 5", c.progressLine)
            shot(a, "measure", "14-during-spot-individual", tag)
            a.previewSpotEnds(); settle()
        }
        // between spots: 1, 3 and 5 spots (the bar follows the data), the spot menu, the side check
        run {
            val a = live()
            for ((n, name) in listOf(1 to "20-between-1-spot", 3 to "21-between-3-spots", 5 to "22-between-5-spots")) {
                a.previewSession(example(n)); a.showScreen("measure"); shot(a, "measure", name, tag); full(a, "measure", name, tag)
            }
            ShotKit.tagged(a.shellView.root, "spot-4-more").performClick(); settle()
            shot(a, "measure", "23-spot-menu", tag); closeSheet(a)
            val b = live(); b.previewSession(stereo(1, SideCheck(SideCheck.Kind.SAME, null, -0.3, 0.6, 1.0, 200.0, 5_000.0))); b.showScreen("measure")
            shot(b, "measure", "24-between-side-check", tag)
            val c = live(); c.previewSession(stereo(3)); c.showScreen("measure")
            shot(c, "measure", "25-between-individual", tag)
        }
    }

    /** The saved example session with its curve, on Measure, and the fit's spot numbers. */
    private fun saved(): SessionActivity {
        val s = example(3)
        val a = live(); a.previewSaved(s, outcomes(s)); settle()
        a.showScreen("measure"); settle()
        return a
    }

    private fun waitFor(cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + 120_000
        while (!cond()) {
            if (System.currentTimeMillis() > end) return false
            Thread.sleep(25); settle()
        }
        return true
    }

    private fun exported(a: SessionActivity) = Json.parseToJsonElement(a.exportText()!!).jsonObject

    @Test fun `Fit again right after a delete fits the spots that are left, and an export before it has the curve`() {
        val a = saved()
        val rec = a.sessionRecord!!
        val deleted = rec.positions[1].spotId
        a.deleteSpot(deleted); settle()
        assertTrue("the export has the fit at once", "result" in exported(a))
        ShotKit.tagged(a.shellView.root, "fit-again").performClick(); settle()
        assertTrue("the fit ran", waitFor { rec.fits.size == 2 })
        assertEquals(rec.positions.map { it.spotId }, rec.fits.last().params.spotIds)
        assertFalse(deleted in rec.fits.last().params.spotIds)
    }

    @Test fun `deleting an ordinary spot keeps the user's main spot switch off, deleting the main spot turns it on`() {
        val a = saved()
        val positions = a.sessionRecord!!.positions
        a.nextIsMlp = false
        a.deleteSpot(positions[1].spotId); settle()
        assertFalse(a.nextSpotIsMainSpot)
        a.deleteSpot(positions.first { it.isMlp }.spotId); settle()
        assertTrue(a.nextSpotIsMainSpot)
    }

    @Test fun `an Individual session counts each spot once on the EQ tree and in the details`() {
        val a = live(); a.previewSession(stereo(3)); a.showScreen("measure"); settle()
        a.setSpotLeftOut(a.sessionRecord!!.positions.last().spotId, true); settle()
        a.showScreen("eq"); settle()
        val tree = ShotKit.text(a.shellView.root)
        assertTrue(tree, "2 of 3 spots used" in tree)
        a.setSpotLeftOut(a.sessionRecord!!.positions.last().spotId, false); settle()
        val back = ShotKit.text(a.shellView.root)
        assertTrue(back, "3 spots" in back && "6 spots" !in back)
    }

    @Test fun `spots light`() = spotShots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun `spots dark`() = spotShots("dark")

    /** A spot left out and deleted after the sweeps, on Measure, Results and the curve: build/screenshots-redesign/spots/<light|dark>/. */
    private fun spotShots(tag: String) {
        fun id(a: SessionActivity, i: Int) = a.sessionRecord!!.positions[i].spotId
        fun screen(a: SessionActivity) = ShotKit.text(a.shellView.root)
        // one spot recorded far below the others: its row says so, and its menu offers to leave it out or delete it
        run {
            val q = live(); val s = example(5)
            s.positions[2] = s.positions[2].copy(signalRmsDbfs = s.positions[2].signalRmsDbfs - 20)
            q.previewSession(s); q.showScreen("measure"); settle()
            assertTrue(screen(q), "quieter than the other spots" in screen(q))
            shot(q, "spots", "00-measure-quiet-spot", tag); full(q, "spots", "00-measure-quiet-spot", tag)
            ShotKit.tagged(q.shellView.root, "spot-2-more").performClick(); settle()
            shot(q, "spots", "00-quiet-spot-menu", tag); closeSheet(q)
        }
        // five spots, no curve yet
        val a = live(); a.previewSession(example(5)); a.showScreen("measure"); settle()
        ShotKit.tagged(a.shellView.root, "spot-2-more").performClick(); settle()
        shot(a, "spots", "01-spot-menu", tag); closeSheet(a)
        a.setSpotLeftOut(id(a, 2), true); settle()
        // the section label is drawn in capitals
        assertTrue(screen(a), screen(a).contains("4 of 5 used", ignoreCase = true) && "Left out of the curve" in screen(a))
        shot(a, "spots", "02-measure-left-out", tag); full(a, "spots", "02-measure-left-out", tag)
        val d = a.measureTab.askDeleteSpot(id(a, 1))!!; settle()
        val dm = a.resources.displayMetrics
        val decor = d.window!!.decorView
        decor.measure(View.MeasureSpec.makeMeasureSpec((dm.widthPixels * 0.9).toInt(), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.AT_MOST))
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        val bmp = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(Pal.of(a).bg); decor.draw(it) }
        save(bmp, "spots", "03-delete-question", tag)
        d.dismiss(); settle()
        a.showScreen("results"); settle()
        assertTrue(screen(a), "4 of 5 spots used" in screen(a))
        shot(a, "spots", "04-results-left-out", tag); full(a, "spots", "04-results-left-out", tag)
        ShotKit.tagged(a.shellView.root, "tab-1").performClick(); settle()
        ShotKit.tagged(a.shellView.root, "chip-3").performClick(); settle()
        assertNotNull(ShotKit.find(a.shellView.root) { it.tag == "spot-actions" })
        assertFalse("a left-out spot is compared with nothing: ${screen(a)}", "Spot 3 is in line" in screen(a))
        full(a, "spots", "05-results-the-left-out-spot", tag)
        // the compression check was made with the first spot: left out it still applies and says so, deleted it goes too
        a.setSpotLeftOut(id(a, 0), true); settle()
        ShotKit.tagged(a.shellView.root, "tab-3").performClick(); settle()
        assertTrue(screen(a), "Compression was checked with the main spot, which is left out of the curve" in screen(a))
        full(a, "spots", "11-compression-main-left-out", tag)
        a.deleteSpot(id(a, 0)); settle()
        ShotKit.tagged(a.shellView.root, "tab-3").performClick(); settle()
        assertTrue(screen(a), "The check was made with the first spot, which was deleted." in screen(a))
        full(a, "spots", "12-compression-main-deleted", tag)

        // a saved session with a curve: leaving a spot out says the curve's spots changed, putting it back clears that
        val s = example(3)
        val b = live(); b.previewSaved(s, outcomes(s)); settle()
        b.showScreen("measure"); settle()
        b.setSpotLeftOut(id(b, 1), true); settle()
        assertNotNull(ShotKit.find(b.shellView.root) { it.tag == "spots-changed" })
        shot(b, "spots", "06-saved-measure-spots-changed", tag); full(b, "spots", "06-saved-measure-spots-changed", tag)
        val node = b.sessionRecord!!.curves.first().id
        b.showScreen("eq"); settle()
        assertTrue(screen(b), "2 of 3 spots used" in screen(b) && "spots changed" in screen(b))
        shot(b, "spots", "07-eq-tree", tag)
        b.curves.openNode(node); settle()
        assertNotNull(ShotKit.find(b.shellView.root) { it.tag == "spots-changed" })
        shot(b, "spots", "08-curve-spots-changed", tag); full(b, "spots", "08-curve-spots-changed", tag)
        b.setSpotLeftOut(id(b, 1), false); settle()
        assertNull(ShotKit.find(b.shellView.root) { it.tag == "spots-changed" })
        // the main spot left out: the curve screen says all spots count equally
        b.setSpotLeftOut(id(b, 0), true); settle()
        assertTrue(screen(b), "a new fit gives all spots the same weight" in screen(b))
        full(b, "spots", "09-curve-main-left-out", tag)
        b.setSpotLeftOut(id(b, 0), false); settle()
        // a middle spot deleted: the curve keeps its filters and says so
        val bands = b.sessionRecord!!.fits.map { it.bands }
        b.deleteSpot(id(b, 1)); settle()
        // the dropped curves are worked out again in the background
        repeat(200) { if (b.ui.busy) { Thread.sleep(50); settle() } }
        assertEquals(2, b.sessionRecord!!.positions.size)
        assertEquals(bands, b.sessionRecord!!.fits.map { it.bands })
        full(b, "spots", "10-curve-spot-deleted", tag)
    }

    private fun resultsShots(tag: String) {
        // the example room (findings: bass distortion): every tab, the target, a spot, the sheets
        run {
            val a = live(); val s = example(3); a.previewSession(s, outcomes(s)); a.showScreen("results")
            val r = a.resultsScreen
            val tabs = listOf("response", "noise", "distortion", "compression")
            for (t in 0..3) { r.tab = t; r.spot = 0; a.render(); shot(a, "results", "0${t + 1}-${tabs[t]}", tag); full(a, "results", "0${t + 1}-${tabs[t]}", tag) }
            r.tab = 0; r.showTarget = true; a.render(); shot(a, "results", "05-response-target", tag); r.showTarget = false
            r.tab = 1; r.spot = 2; a.render(); shot(a, "results", "06-noise-spot-2", tag)
            r.tab = 2; r.spot = 1; a.render(); shot(a, "results", "07-distortion-main-spot", tag)
            r.spot = 0; a.render()
            ShotKit.tagged(a.shellView.root, "dist-limits").performClick(); settle(); shot(a, "results", "08-sheet-distortion-limits", tag); r.sheet?.dismiss(); settle()
            r.tab = 0; a.render()
            ShotKit.tagged(a.shellView.root, "quality-table").performClick(); settle(); shot(a, "results", "09-sheet-quality-table", tag); r.sheet?.dismiss(); settle()
        }
        // no findings: a session with settings and clean spots, through the activity like 01-07 (the green line only, on every tab)
        run {
            val a = live(); a.previewSession(clean()); a.showScreen("results")
            val r = a.resultsScreen
            val tabs = listOf("response", "noise", "distortion", "compression")
            for (t in 0..3) { r.tab = t; r.spot = 0; a.render(); shot(a, "results", "1${t}-no-findings-${tabs[t]}", tag); full(a, "results", "1${t}-no-findings-${tabs[t]}", tag) }
            r.tab = 0; a.render()
        }
        run {
            val a = Robolectric.buildActivity(Activity::class.java).setup().get()
            val ui = Ui(a); val shell = Shell(a, ui); val screen = ResultsScreen(a, ui)
            shell.header("Speaker A", "Session 9:04 AM", null)
            // the Compression tab with a curve that crosses its limit (the red mark), and one that stays inside it
            // 14: under the limit where judging starts (no crossing inside the range); 16: crosses it inside the range
            for ((name, comp) in listOf("14-compression-crosses" to Fake.compFlagged(), "15-compression-ok" to Fake.compOk(), "16-compression-crosses-inside" to Fake.compCrossesInside())) {
                val one = ResultsState(Fake.positions.take(1), null, SessionMath.rangeHz(Fake.cal), "Speaker A", null, null, CompressionCheck(comp, null, null), null, emptyList())
                screen.tab = 3; screen.spot = 0; screen.bind(one, ResultsActions())
                shell.show()
                assertNotNull("$name: a chart", ShotKit.find(ui.root) { it is CurveView })
                shot(a, "results", name, tag)
            }
        }
        // Individual: Left, Right and Both on one level axis
        run {
            val a = live(); a.previewSession(stereo(3)); a.showScreen("results")
            for ((i, name) in listOf("left", "right", "both").withIndex()) { a.resultsSide = i; a.render(); shot(a, "results", "2$i-stereo-$name", tag); full(a, "results", "2$i-stereo-$name", tag) }
            // Left and Right of the other tabs, full length: each pair on one axis
            for ((t, tn) in listOf(1 to "noise", 2 to "distortion", 3 to "compression")) for ((i, side) in listOf("left", "right").withIndex()) {
                a.resultsSide = i; a.resultsScreen.tab = t; a.resultsScreen.spot = 0; a.render()
                full(a, "results", "2${2 + t}-stereo-$side-$tn", tag)
            }
            a.resultsSide = 0; a.resultsScreen.tab = 0; a.render()
        }
    }

    // ------------------------------------------------------------------------------------------------ behaviour of the new screens

    @Test fun `the moving-mic time stays inside the engine's 10 to 60 s`() {
        val a = live()
        a.modeMoving = true; a.mmSeconds = 45.0
        val sh = a.measureTab.modeSheet(); settle()
        val plus = ShotKit.find(sh) { it.contentDescription == "Increase Moving-mic time" }!!
        repeat(20) { plus.performClick(); settle() }
        assertFalse("+ stops at 60 s", ShotKit.find(a.measureTab.openSheet!!) { it.contentDescription == "Increase Moving-mic time" }!!.isEnabled)
        ShotKit.tagged(a.measureTab.openSheet!!, "done").performClick(); settle()
        assertEquals(60.0, a.mmSeconds, 0.0)
        a.measureTab.modeSheet(); settle()
        repeat(30) { ShotKit.find(a.measureTab.openSheet!!) { it.contentDescription == "Decrease Moving-mic time" }!!.performClick(); settle() }
        ShotKit.tagged(a.measureTab.openSheet!!, "done").performClick(); settle()
        assertEquals(10.0, a.mmSeconds, 0.0)
        // a value from before the fix (outside the range) is shown inside it and written back inside it on Done
        a.mmSeconds = 300.0
        a.measureTab.modeSheet(); settle(); ShotKit.tagged(a.measureTab.openSheet!!, "done").performClick(); settle()
        assertEquals(60.0, a.mmSeconds, 0.0)
    }

    @Test fun `while a spot runs its card lies over the screen with Stop and Details in one row, and the screen has no bar`() {
        val a = live(); a.previewSession(example(2)); a.showScreen("measure")
        val c = card(a, sweepPlan("Spot 3"), "Spot 3: sweep 1 of 3", *capture("Spot 3"))
        val dm = a.resources.displayMetrics
        ShotKit.layout(a.findViewById<ViewGroup>(android.R.id.content), dm.widthPixels, dm.heightPixels)
        assertEquals("no bar under the dimmed screen", View.GONE, a.shellView.footer.visibility)
        assertTrue("the card is drawn: ${c.root.height}", c.root.height > a.dp(200) && c.root.isShown)
        val stop = ShotKit.tagged(c.root, "stop"); val details = ShotKit.tagged(c.root, "spot-card-details")
        assertTrue("one row of buttons: ${c.root.foot.height}", c.root.foot.height < a.dp(140))
        assertTrue("Stop at the start, Details at the end", stop.right < details.left)
        a.previewSpotEnds(); settle()
    }

    @Test fun `the main spot's weight badge sits after its name on one line`() {
        val a = live()
        val s = example(3)
        val w = s.settings.copy(combineMode = app.roomeq.android.core.analysis.CombineMode.SEAT, mlpWeight = 2.0)
        val t = SavedSession(s.id, s.createdAtMs, s.updatedAtMs, s.appVersion, s.appVersionCode, A, "Speaker A", s.volumeText, s.kind, s.status, w, cal = s.cal, levelCheck = s.levelCheck)
        t.positions += s.positions
        a.previewSession(t); a.showScreen("measure")
        val dm = a.resources.displayMetrics
        ShotKit.layout(a.findViewById<ViewGroup>(android.R.id.content), dm.widthPixels, dm.heightPixels)
        val row = ShotKit.tagged(a.shellView.root, "spot-0")
        val badge = ShotKit.find(row) { it is app.roomeq.android.ui.kit.Badge }
        assertNotNull("the main spot of a seat-weighted session carries its weight badge", badge)
        assertTrue("one line high: ${badge!!.height}", badge.height in 1 until a.dp(30))
        assertTrue("wide enough for its text: ${badge.width}", badge.width > a.dp(30))
        assertTrue("the row stays a row: ${row.height}", row.height < a.dp(110))
    }

    @Test fun `the spot menu is a small sheet with its two choices and Cancel`() {
        val a = live(); a.previewSession(example(5)); a.showScreen("measure"); settle()
        ShotKit.tagged(a.shellView.root, "spot-4-more").performClick(); settle()
        val sh = a.measureTab.openSheet!!
        val dm = a.resources.displayMetrics
        ShotKit.layout(a.findViewById<ViewGroup>(android.R.id.content), dm.widthPixels, dm.heightPixels)
        assertTrue("the bar is one row of buttons: ${sh.bar.height}", sh.bar.height in 1 until a.dp(120))
        assertTrue("the sheet is not the whole screen: ${sh.height} of ${dm.heightPixels}", sh.height < dm.heightPixels * 2 / 3)
        for (t in listOf("spot-leave-out", "spot-delete", "cancel")) assertTrue(t, ShotKit.tagged(sh, t).let { it.isShown && it.height > 0 })
    }

    @Test fun `the High-pass row keeps its non-breaking spaces`() {
        val a = live()
        a.highPassView.set(HighPass(24, 30.0)); a.render(); settle()
        val row = ShotKit.text(ShotKit.tagged(a.shellView.root, "row-hp"))
        assertTrue(row, row.contains("24${NB}dB/oct Butterworth"))
        assertTrue(row, row.contains("30${NB}Hz"))
        assertFalse("no plain space between a number and its unit: $row", Regex("\\d (dB|Hz)").containsMatchIn(row))
    }

    @Test fun `the bar follows the data and never blocks`() {
        val a = live()
        fun kind(t: String) = (ShotKit.tagged(a.shellView.root, t) as KitButton).kind
        a.previewSession(example(1)); a.showScreen("measure"); settle()
        assertEquals("under 3 spots: Measure next spot is filled", KitButton.Kind.FILLED, kind("measure"))
        assertEquals(KitButton.Kind.OUTLINE, kind("done")); assertTrue((ShotKit.tagged(a.shellView.root, "done") as Button).isEnabled)
        assertEquals("Measure next spot", (ShotKit.tagged(a.shellView.root, "measure") as Button).text.toString())
        a.previewSession(example(3)); a.showScreen("measure"); settle()
        assertEquals("from 3 spots: Done \u2192 Results is filled", KitButton.Kind.FILLED, kind("done"))
        assertEquals(KitButton.Kind.OUTLINE, kind("measure")); assertEquals("Measure spot 4", (ShotKit.tagged(a.shellView.root, "measure") as Button).text.toString())
        a.previewSession(example(5)); a.showScreen("measure"); settle()
        assertEquals("Measure spot 6", (ShotKit.tagged(a.shellView.root, "measure") as Button).text.toString())
    }

    @Test fun `each spot row names its numbers with units and the compression once`() {
        val a = live(); a.previewSession(example(3)); a.showScreen("measure"); settle()
        val rows = (0..2).map { ShotKit.text(ShotKit.tagged(a.shellView.root, "spot-$it")) }
        rows.forEach { assertTrue(it, it.contains("Lowest SNR") && it.contains("${NB}dB")) }
        assertEquals("compression shows once, on the spot it was measured with: $rows", 1, rows.count { it.contains("Compression:") })
        assertTrue(rows[0], rows[0].startsWith("Main spot"))
    }

    @Test fun `a spot row with a low-SNR finding gives that finding's lowest, not the judged range's, and keeps the other findings`() {
        val a = live(); a.previewSession(example(5)); a.showScreen("measure"); settle()
        val r = a.resultsScreen
        // precondition: the fixture has spots whose finding is a low SNR below the judged range (before the fix: "Lowest SNR 34.0 dB … SNR low 20 Hz")
        val flagged = (0..4).filter { i -> r.verdict(i).second.split(" \u00B7 ").any { it.startsWith("SNR low") } }
        assertTrue("example(5) has a spot with an SNR finding", flagged.isNotEmpty())
        val num = Regex("Lowest SNR (\\d+\\.\\d)${NB}dB")
        for (i in flagged) {
            val row = ShotKit.text(ShotKit.tagged(a.shellView.root, "spot-$i"))
            val db = num.find(row)?.groupValues?.get(1)?.toDouble()
            assertNotNull(row, db)
            assertTrue("the row's lowest is the finding's (under the 20 dB limit, never printed as it): $row", db!! < 20.0)
            assertFalse("the number shows the SNR problem, so it is not named twice: $row", row.contains("SNR low"))
            // what the numbers do not show (the volume) is still named
            for (short in r.verdict(i).second.split(" \u00B7 ").filter { !it.startsWith("SNR low") && !it.startsWith("+") })
                assertTrue("'$short' in: $row", row.contains(short))
        }
    }

    @Test fun `an SNR just under a limit never prints as the limit, in the finding and in the spot row`() {
        // one spot's SNR is 19.97 dB (or 9.97 dB, the red limit) from 60 to 80 Hz: one decimal would round it to the limit it is under
        for ((snr, shown, limit) in listOf(Triple(19.97, "19.9", "20"), Triple(9.97, "9.9", "10"))) {
            fun FrequencyResponse.dip() = copy(snrDb = DoubleArray(freqHz.size) { j -> if (freqHz[j] in 60.0..80.0) snr else snrDb!![j] })
            val s = clean()
            val p = s.positions[0]
            assertTrue("precondition: the fixture has points at 60-80 Hz", p.response.freqHz.any { it in 60.0..80.0 })
            s.positions[0] = p.copy(response = p.response.dip(), sweeps = p.sweeps.map { it.dip() }, spot = p.spot?.let { sp -> SpotResult(sp.response.dip(), sp.usedIndices, sp.flags, sp.usable, sp.warnings) })
            val a = live(); a.previewSession(s); a.showScreen("results")
            a.resultsScreen.tab = 1; a.resultsScreen.spot = 0; a.render(); settle()
            val all = ShotKit.text(a.shellView.root)
            assertTrue("the finding is listed ($snr dB): $all", all.contains("Low SNR at") || all.contains("Very low SNR at"))
            assertTrue("the finding's lowest is under its limit: $all", all.contains("lowest $shown${NB}dB (limit $limit${NB}dB)"))
            assertFalse("never the limit itself: $all", all.contains("lowest $limit.0${NB}dB"))
            a.showScreen("measure"); settle()
            val row = ShotKit.text(ShotKit.tagged(a.shellView.root, "spot-0"))
            assertTrue("the spot row gives the same number: $row", row.contains("Lowest SNR $shown${NB}dB"))
        }
    }

    @Test fun `the Noise facts give the low-SNR finding's lowest, the same number as the finding below them`() {
        // the facts' Lowest SNR used the judged range only, while the finding looks from the fit range's start: the stereo fixture's left side
        // read "Lowest SNR 21.5 dB at 32.2 Hz" over "Low SNR at 30 Hz: Spot 3 · lowest 19.9 dB (limit 20 dB)"
        val fact = Regex("Lowest SNR\\n(\\d+\\.\\d)${NB}dB at ")
        val finding = Regex("lowest (\\d+\\.\\d)${NB}dB \\(limit ")
        var compared = 0
        for (s in listOf(stereo(3), example(5))) {
            val a = live(); a.previewSession(s); a.showScreen("results"); settle()
            for (side in if (s.channelMode == ChannelMode.INDIVIDUAL) listOf(0, 1) else listOf(0)) for (chip in 0..s.positions.size) {
                a.resultsSide = side; a.resultsScreen.tab = 1; a.resultsScreen.spot = chip; a.render(); settle()
                val facts = ShotKit.find(a.shellView.root) { it.tag == "noise-facts" } ?: continue
                val shown = fact.find(ShotKit.text(facts))?.groupValues?.get(1) ?: continue
                // the tab's own findings list (the rows under the facts, for the chosen spots), not the attention box at the top: that one is
                // for the whole session and names its spot, so with one other spot chosen it rightly gives that spot's number
                val listed = finding.find(belowFacts(a))?.groupValues?.get(1)
                if (listed == null) continue
                assertEquals("side $side, chip $chip: the fact and the finding give one lowest SNR", listed, shown)
                compared++
            }
        }
        assertTrue("the fixtures list a low-SNR finding beside the facts", compared > 0)
        // the case the screenshot showed: stereo, left, all spots
        val a = live(); a.previewSession(stereo(3)); a.showScreen("results")
        a.resultsSide = 0; a.resultsScreen.tab = 1; a.resultsScreen.spot = 0; a.render(); settle()
        val all = belowFacts(a)
        assertNotNull("stereo left, all spots: a low-SNR finding is listed: $all", finding.find(all))
        assertEquals(finding.find(all)!!.groupValues[1], fact.find(ShotKit.text(ShotKit.tagged(a.shellView.root, "noise-facts")))!!.groupValues[1])
    }

    /** The text of the current tab's findings list (the "find-N" rows). */
    private fun belowFacts(a: SessionActivity): String =
        ShotKit.findAll(a.shellView.root, { (it.tag as? String)?.startsWith("find-") == true }).joinToString("") { ShotKit.text(it) }

    @Test fun `the compression mark says under the limit when the line is already under it where judging starts`() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val ui = Ui(a); val shell = Shell(a, ui); val screen = ResultsScreen(a, ui)
        shell.header("Speaker A", "Session 9:04 AM", null)
        val start = screen.crossingOf(Fake.compFlagged())!!
        assertTrue("under the limit at the first judged point", start.fromStart)
        assertEquals("Under the limit", start.label)
        assertTrue("the range start (29.97 Hz): ${start.hz}", start.hz in 29.97..32.0)
        // the fixture's line is under the limit only below 90 Hz: the run ends at the last point under 90 Hz, and the next point is over the limit
        val flagged = Fake.compFlagged()
        assertTrue("the first run ends just under 90 Hz: ${start.toHz}", start.toHz in 80.0..90.0)
        val next = flagged.freqHz.indexOfFirst { it > start.toHz }
        assertTrue("over the limit right after the run", flagged.diffDb[next] >= -flagged.limitDb)
        val inside = screen.crossingOf(Fake.compCrossesInside())!!
        assertFalse(inside.fromStart); assertEquals("Crosses the limit", inside.label)
        assertTrue("crosses at 60 Hz: ${inside.hz}", inside.hz in 60.0..63.0)
        assertNull("never under the limit", screen.crossingOf(Fake.compOk()))
        val cases = listOf(
            // where the first run under the limit ends, not an open-ended "from 30.4 Hz"
            listOf(Fake.compFlagged(), "Under the limit\n" + DisplayFmt.hzSpan(start.hz, start.toHz), "from ", "The red mark is where judging starts: the line is already under the limit there."),
            listOf(Fake.compCrossesInside(), "Crosses the limit\nat ${Fmt.hzU(inside.hz)}", "Under the limit", "The red mark is where the line first crosses the limit."),
        )
        for ((comp, want, not, caption) in cases) {
            val one = ResultsState(Fake.positions.take(1), null, SessionMath.rangeHz(Fake.cal), "Speaker A", null, null, CompressionCheck(comp as CompressionResult, null, null), null, emptyList())
            screen.tab = 3; screen.spot = 0; screen.bind(one, ResultsActions()); shell.show()
            val card = ShotKit.text(ShotKit.tagged(ui.root, "comp-numbers"))
            assertTrue(card, card.contains(want as String)); assertFalse(card, card.contains(not as String))
            val all = ShotKit.text(ui.root)
            assertTrue(all, all.contains(caption as String))
        }
    }

    @Test fun `Results lists each finding as one sentence with what it means for the fit`() {
        val a = live(); val s = example(3); a.previewSession(s, outcomes(s)); a.showScreen("results"); settle()
        val r = a.resultsScreen
        val lines = r.attentionLines()
        assertTrue("the example room has things to look at", lines.size >= 2)
        val items = ShotKit.findAll(a.shellView.root, { (it.tag as? String)?.startsWith("attention-item-") == true })
        assertEquals("one row per finding", lines.size, items.size)
        assertEquals("${lines.size} things to look at", ShotKit.text(ShotKit.tagged(a.shellView.root, "attention-title")).trim())
        lines.forEachIndexed { i, (title, sentence) ->
            val shown = ShotKit.text(ShotKit.tagged(a.shellView.root, "attention-text-$i")).trim()
            assertEquals("row $i is its title and its sentence", "$title: $sentence", shown)
            assertFalse("row $i: no '.;' run-on: $shown", shown.contains(".;"))
            assertTrue("row $i ends a sentence: $shown", shown.last() in ".!?")
            val meaning = r.meaningOf(title.substringAfter(": "))
            if (meaning.isNotEmpty()) assertTrue("row $i ends with what it means for the fit ($meaning): $shown", shown.endsWith(meaning))
            // a range of one point reads "20 Hz", never "20-20 Hz"
            assertFalse("row $i: $title", Regex("(\\d+)-\\1\u00A0Hz").containsMatchIn(title))
        }
        assertTrue("every finding of the fixture says what it means for the fit: $lines", lines.all { r.meaningOf(it.first.substringAfter(": ")).isNotEmpty() })
        assertNotNull("Fit a curve is the forward button", ShotKit.find(a.shellView.footer) { it.tag == "fit-a-curve" })
        assertEquals(KitButton.Kind.FILLED, (ShotKit.tagged(a.shellView.footer, "fit-a-curve") as KitButton).kind)
    }

    @Test fun `a clean session has no things to look at and the green line names every passed check`() {
        val a = live(); a.previewSession(clean()); a.showScreen("results"); settle()
        val r = a.resultsScreen
        for (t in 0..3) {
            r.tab = t; r.spot = 0; a.render(); settle()
            assertTrue("tab $t: nothing to look at: ${r.attentionLines()}", r.attentionLines().isEmpty())
            assertNull("tab $t: no card", ShotKit.find(a.shellView.root) { it.tag == "attention-box-0" })
            val ok = ShotKit.text(ShotKit.tagged(a.shellView.root, "ok-line"))
            for (part in listOf("No compression", "lowest SNR", "no clipping", "distortion within limits")) assertTrue("tab $t: '$part' in $ok", ok.contains(part))
        }
        assertNotNull("Fit a curve is still the forward button", ShotKit.find(a.shellView.footer) { it.tag == "fit-a-curve" })
    }

    @Test fun `the green line leaves out the SNR and the distortion when a finding above says otherwise`() {
        val a = live(); val s = example(3); a.previewSession(s, outcomes(s)); a.showScreen("results"); settle()
        val titles = a.resultsScreen.attentionLines().map { it.first }
        assertTrue("the fixture has a low-SNR finding: $titles", titles.any { it.startsWith("Low SNR") || it.startsWith("Very low SNR") })
        val ok = ShotKit.find(a.shellView.root) { it.tag == "ok-line" }?.let { ShotKit.text(it) } ?: ""
        assertFalse("no SNR figure next to a low-SNR finding: $ok", ok.contains("SNR"))
        // the stereo fixture's volume advice names the third harmonic over its limit: no "distortion within limits" beside it
        val b = live(); b.previewSession(stereo(3)); b.showScreen("results"); settle()
        val bl = b.resultsScreen.attentionLines()
        assertTrue("the stereo fixture's volume advice names a harmonic over its limit: $bl", bl.any { it.second.contains("harmonic") && it.second.contains("over its limit") })
        // its H3 is over the limit over less than 1/3 octave (no warning, "H3 over its limit: none" on the Distortion tab): the advice says so
        assertTrue("the advice says the span is too narrow for a warning: $bl", bl.any { it.second.contains("goes over its limit ${app.roomeq.android.engine.SpotQuality.NARROW_TEXT}") })
        assertFalse("no distortion warning in the stereo fixture: $bl", bl.any { it.first.endsWith("Distortion over its limit") })
        // and the example room's advice says its harmonic is BELOW the limit: there the green line keeps it
        assertTrue(ok, ok.contains("distortion within limits"))
        val okB = ShotKit.find(b.shellView.root) { it.tag == "ok-line" }?.let { ShotKit.text(it) } ?: ""
        assertFalse(okB, okB.contains("distortion within limits"))
    }

    @Test fun `spots that did not combine are all drawn on Response, with no Average`() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val ui = Ui(a); val shell = Shell(a, ui); val screen = ResultsScreen(a, ui)
        val st = ResultsState(Fake.positions, Fake.settings, SessionMath.rangeHz(Fake.cal), "Speaker A", null, "The spots could not be combined.", null, null, emptyList())
        screen.tab = 0; screen.bind(st, ResultsActions()); shell.header("Speaker A", null, ""); shell.show()
        val chart = ShotKit.findAll(ui.root, { it is CurveView }).map { it as CurveView }.single()
        assertEquals("one line per spot: ${chart.series.map { it.name }}", Fake.positions.size, chart.series.size)
        assertNull("no Average without a combined response", ShotKit.find(ui.root) { it.tag == "series-average" })
        assertNotNull("the Spots chip", ShotKit.find(ui.root) { it.tag == "series-spots" })
        assertTrue(screen.attentionLines().any { it.first == "Combining the spots failed" })
    }

    @Test fun `once a spot is kept the volume button names the session the finding asks for`() {
        val a = live(); val s = example(3); a.previewSession(s, outcomes(s)); a.showScreen("results"); settle()
        assertEquals(ResultsActions.VOLUME_NEW_SESSION, a.resultsTab.actions().volumeText)
        val lines = a.resultsScreen.attentionLines()
        assertTrue("the example room asks for a louder sweep: $lines", lines.any { it.first.endsWith("Turn the volume up") })
        assertFalse(lines.toString(), lines.any { it.first.endsWith("Turn the volume down") || it.first.endsWith("Compression found") })
        val btn = ShotKit.findAll(a.shellView.root, { (it.tag as? String)?.startsWith("attention-volume-") == true })
        assertEquals(1, btn.size)
        assertEquals(ResultsActions.VOLUME_NEW_SESSION_UP, (btn[0] as android.widget.TextView).text.toString())
        // the stereo fixture asks for a quieter one
        val b = live(); b.previewSession(stereo(3)); b.showScreen("results"); settle()
        assertTrue(b.resultsScreen.attentionLines().any { it.first.endsWith("Turn the volume down") })
        val bb = ShotKit.findAll(b.shellView.root, { (it.tag as? String)?.startsWith("attention-volume-") == true })
        assertEquals(ResultsActions.VOLUME_NEW_SESSION, (bb[0] as android.widget.TextView).text.toString())
    }

    companion object { const val A = "player_a" }
}
