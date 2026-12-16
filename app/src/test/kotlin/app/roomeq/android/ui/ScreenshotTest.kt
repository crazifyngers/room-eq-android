package app.roomeq.android.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.MainActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.SettingsActivity
import app.roomeq.android.SpeakerActivity
import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.FitChoices
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.FitParams
import app.roomeq.android.engine.LevelCheck
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedCal
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionEvent
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import app.roomeq.android.engine.SweepTiming
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.MaPlayer
import app.roomeq.android.ma.OurFingerprint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.os.Looper
import java.io.File
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin

/**
 * Renders every screen to PNG at a 412 x 915 dp phone size (at 420 dpi = 1081 x 2401 px), light and dark, with realistic fake
 * data. Nothing here talks to Music Assistant: every screen is opened with the preview extra (no connect, no player read, no mic)
 * and filled through the same functions the live screens use. Output: app/build/screenshots/<light|dark>/.
 * "-screen" files are what the phone shows (scrolled to the part named); "-full" files are the whole scrolling column.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ScreenshotTest {
    private lateinit var out: File

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi")
    fun light() = all("light")

    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi")
    fun dark() = all("dark")

    private fun all(tag: String) {
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        out = File("build/screenshots/$tag").apply { deleteRecursively(); mkdirs() }
        println("FAKE choices: " + FitChoices.toggle(Fake.fit).joinToString { "${it.optionLabel()} rms %.2f max %+.2f".format(it.residualRmsDb, it.residualMaxDb) } + " | picks " + Fake.fit.picks.keys + " | same-case " + FitChoices.columns(Fake.sameFit).size)
        home(); micCheck(); sessions(); stepSheets()
        sheets(tag)
    }

    /** A contact sheet of every phone screen (4 across, one third size) and 2-up pairs at full size for review. */
    private fun sheets(tag: String) {
        val files = out.listFiles()!!.filter { it.name.endsWith("-screen.png") }.sortedBy { it.name }
        // one bitmap at a time: they are native memory (about 10 MB each), and all of them together were what pushed the test JVM over the memory cap
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { android.graphics.BitmapFactory.decodeFile(files[0].path, it) }
        val w = bounds.outWidth / 3; val h = bounds.outHeight / 3; val gap = 24; val label = 48
        val cols = 4; val rows = (files.size + cols - 1) / cols
        val sheet = Bitmap.createBitmap(cols * (w + gap) + gap, rows * (h + gap + label) + gap, Bitmap.Config.ARGB_8888)
        val c = Canvas(sheet); c.drawColor(if (tag == "dark") Color.rgb(40, 40, 40) else Color.rgb(200, 200, 200))
        val p = android.graphics.Paint().apply { isAntiAlias = true; textSize = 28f; color = if (tag == "dark") Color.WHITE else Color.BLACK; isFilterBitmap = true }
        files.forEachIndexed { i, f ->
            val b = android.graphics.BitmapFactory.decodeFile(f.path)
            val x = gap + (i % cols) * (w + gap); val y = gap + (i / cols) * (h + gap + label)
            c.drawText(f.name.removeSuffix("-screen.png"), x.toFloat(), (y + 34).toFloat(), p)
            c.drawBitmap(b, null, android.graphics.Rect(x, y + label, x + w, y + label + h), p)
            b.recycle()
        }
        File(out, "../contact-sheet-$tag.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
        sheet.recycle()
        val rev = File(out, "../review-$tag").apply { deleteRecursively(); mkdirs() }
        files.chunked(2).forEachIndexed { k, pair ->
            val imgs = pair.map { android.graphics.BitmapFactory.decodeFile(it.path) }
            val bw = imgs.sumOf { it.width } + 20
            val bmp = Bitmap.createBitmap(bw, imgs[0].height, Bitmap.Config.ARGB_8888)
            val cc = Canvas(bmp); cc.drawColor(Color.MAGENTA)
            var x = 0f; imgs.forEach { cc.drawBitmap(it, x, 0f, null); x += it.width + 20 }
            File(rev, "pair-%02d.png".format(k)).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()   // bitmaps are native memory here (the heap is small, so the collector would not free them in time)
            imgs.forEach { it.recycle() }
        }
    }

    // ---------------------------------------------------------------- screens

    private fun preview(cls: Class<out Activity>) = Intent(org.robolectric.RuntimeEnvironment.getApplication(), cls).putExtra(HomeActivity.EXTRA_PREVIEW, true)

    private fun home() {
        val a = Robolectric.buildActivity(HomeActivity::class.java, preview(HomeActivity::class.java)).setup().get()
        val dsp = Fake.dsp()
        AppState.prefs.edit().putString("last_player", "up_living").commit()
        AppState.fingerprints.put(OurFingerprint("up_living", 0, DspEditor.hashOf(dsp["filters"]!!.jsonArray[0].jsonObject)))
        a.showPlayers("2.10.14", Fake.players())
        a.previewSessions(Fake.summaries())
        settle()
        shoot(a, "01-home", null)
        full(a, "01-home")   // the speakers list has no sheets; the speaker page's and Settings' sheets are shot by ScreensTest
    }

    private fun micCheck() {
        val a = Robolectric.buildActivity(MainActivity::class.java, preview(MainActivity::class.java)).setup().get()
        a.previewCal(Fake.CAL_TEXT, "calibration.txt")
        val centers = DoubleArray(31) { 10.0.pow((it + 13) / 10.0) }
        val levels = DoubleArray(31) { i -> -62.0 + 8 * sin(i * 0.7) - i * 0.6 }
        a.showMeter(-38.2, -21.5, 0L, -39.1 to -37.6, levels, centers)
                settle()
        a.previewCapturing("Dayton UMM-6 (USB)")
        shoot(a, "03-mic-check", null)
        full(a, "03-mic-check")
    }

    private val controllers = HashMap<Activity, org.robolectric.android.controller.ActivityController<*>>()
    private fun sessionActivity(): SessionActivity {
        val i = preview(SessionActivity::class.java).putExtra("player_id", "up_living").putExtra("name", "Living Room").putExtra("kind", "RAW")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i)
        return c.setup().get().also { controllers[it] = c }
    }
    /** An activity that is not shot again is destroyed, so its views and graphs are freed before the next screens render. */
    private fun done(vararg a: Activity) { a.forEach { controllers.remove(it)?.let { c -> c.pause().stop().destroy() } } }

    // ---------------------------------------------------------------- the step sheet

    private val NBSP = "\u00A0"
    private val T0 = 1_800_000_000_000L

    /** Feeds [msgs] (the engine's own lines, in its order) to a checklist and the big instruction; returns both and the time of the last one. */
    private class Run(val m: StepChecklist, val ins: MeasureInstruction, var now: Long) {
        var instruction: String? = null
        fun ev(msg: String, afterMs: Long = 400): Run {
            now += afterMs; m.onProgress(msg, now)
            ins.from(msg.replace(NB, " "))?.let { instruction = it }
            return this
        }
        companion object { const val NB = "\u00A0" }
    }

    private fun newRun(plan: StepPlan, volume: String = "32$NBSP%"): Run = Run(StepChecklist(plan), MeasureInstruction(), T0).also { it.m.speakerChecked(volume) }

    private fun capture(r: Run, play: String = "0.8${NBSP}s", detect: String = "1.2${NBSP}s", upTo: String = "stop", refFound: Boolean = true): Run {
        r.ev("Reading Living Room and its DSP before the capture").ev("Before the capture: volume 32$NBSP%, idle")
            .ev("Mic started (48${NBSP}kHz); recording 3${NBSP}s of room noise before the sound")
        if (upTo == "listen") return r
        r.ev("Starting the test sound: https://ha.example.invalid/local/room-eq/sweep.flac", 3000)
            .ev("Waiting for Music Assistant to report Living Room playing the test sound")
        if (upTo == "play") return r
        r.ev("Music Assistant reports Living Room playing after $play")
        if (upTo == "detect") return r
        r.ev("Sound detected $detect after the play command (-30.0${NBSP}dBFS; room noise -72.0${NBSP}dBFS)")
            .ev("Waiting for the timing reference (5${NBSP}kHz to 20${NBSP}kHz chirp)")
        if (upTo == "ref") return r
        if (refFound) r.ev("Timing reference found 1203${NBSP}ms after the play command (52${NBSP}dB above the room noise)", 1600)
        else r.ev("Timing reference not found within 2${NBSP}s of the sound: placing the sweep by the sound level instead (less exact; clock offset not measured). Check that the speaker plays 5${NBSP}kHz to 20${NBSP}kHz.", 1600)
        if (upTo == "record") return r
        r.ev("Capture done: 13.0${NBSP}s recorded", 6800).ev("Stopping playback and clearing the queue")
        if (upTo == "stopping") return r
        return r.ev("Queue stopped and cleared")
    }

    private fun prepare(r: Run, none: Boolean = true): Run {
        r.ev("Reading the DSP config of Living Room")
        r.ev(if (none) "No fit of this app is switched on for Living Room: nothing to switch off" else "Switched this app's fit off on Living Room for the raw measurement (other filters kept)")
        return r.ev("Settling for 2${NBSP}s (a DSP change restarts playback)").ev("Reading the DSP config after settling", 2000)
    }

    private fun firstSpot(): Run {
        val r = newRun(StepPlan("Spot 1 (MLP)", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, firstSpot = true, prepares = true, title = "Spot 1 (main spot)"))
        prepare(r)
        r.ev("Spot 1 (MLP): hold the mic still for the next 3 sweeps (about 40${NBSP}s)")
        r.ev("Spot 1 (MLP): sweep 1 of 3"); capture(r); r.ev("Spot 1 (MLP): analyzing sweep 1")
        r.ev("Spot 1 (MLP): sweep 1b - the same again at full level, mic not moved (repeat reference)"); capture(r)
        r.ev(timingLine("1", 41.7)).ev("Spot 1 (MLP): analyzed sweep 1 in 1.0${NBSP}s").ev("Spot 1 (MLP): analyzing sweep 1b")
        r.ev("Spot 1 (MLP): sweep 1c - 6${NBSP}dB quieter, mic not moved")
        return r
    }

    /** The whole first spot measured (1, 1b, 1c, 2, 3), each analysis finished, up to the compression line. */
    private fun fullFirstSpot(): Run {
        val r = firstSpot(); capture(r)
        r.ev(timingLine("1b", 41.6)).ev("Spot 1 (MLP): analyzed sweep 1b in 1.0${NBSP}s").ev("Spot 1 (MLP): analyzing sweep 1c").ev("Spot 1 (MLP): nudge the mic a few inches now (next sweep in 4${NBSP}s)")
        r.ev(timingLine("1c", 41.8)).ev("Spot 1 (MLP): analyzed sweep 1c in 1.1${NBSP}s")
        for (k in 2..3) {
            r.ev("Spot 1 (MLP): sweep $k of 3", 4000); capture(r); r.ev("Spot 1 (MLP): analyzing sweep $k").ev(timingLine("$k", 41.5 + 0.1 * k)).ev("Spot 1 (MLP): analyzed sweep $k in 1.0${NBSP}s")
            if (k < 3) r.ev("Spot 1 (MLP): nudge the mic a few inches now (next sweep in 4${NBSP}s)")
        }
        return r
    }

    private fun stepShot(a: SessionActivity, name: String, r: Run) {
        val card = a.previewSteps(r.m, r.instruction)
        card.update(r.m, r.instruction, r.now + 1200)
        val dm = a.resources.displayMetrics
        layout(card.root, dm.widthPixels, dm.heightPixels)
        save(card.root, dm.widthPixels, card.root.measuredHeight, "$name-screen", Pal.of(a).bg)
        // the step log opened, for reading every line
        card.setDetailsOpen(true)
        layout(card.root, dm.widthPixels, 0)
        save(card.root, card.root.width, card.root.height, "$name-full", Pal.of(a).bg)
    }

    private fun timingLine(label: String, ppm: Double, spot: String = "Spot 1 (MLP)") =
        "$spot: timing of sweep $label: " + SweepTiming(label, SweepTiming.REFERENCE, 1203.0 + 7 * label.length, 52.0, ppm, true).text()

    private fun stepSheets() {
        val a = sessionActivity()
        // the capture is waiting for the timing reference (sweep 1 of a later spot)
        scenario {
            val r = newRun(StepPlan("Spot 2", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, recordSec = 7.4, title = "Spot 2"))
            r.ev("Spot 2: sweep 1 of 3"); capture(r, upTo = "ref")
            stepShot(a, "21h-steps-waiting-for-timing-reference", r)
        }
        // a speaker that does not play the reference: the step warns, the sweep is placed by the sound level
        scenario {
            val r = newRun(StepPlan("Spot 2", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, recordSec = 7.4, title = "Spot 2"))
            r.ev("Spot 2: sweep 1 of 3"); capture(r, refFound = false, upTo = "record")
            stepShot(a, "21i-steps-timing-reference-not-found", r)
        }
        // 1: first spot, sweeps 1 and 1b done and being analyzed in the background, 1c recording with a countdown
        scenario { val r = firstSpot(); capture(r, upTo = "record"); stepShot(a, "21a-steps-first-spot-running", r) }
        // 2: the same spot later: 2 and 3 measured, the analysis of 2 failed, the spot's analysis still busy, a nudge, then the late redo of 2 running
        scenario {
            val r = firstSpot(); capture(r)
            val n = "Spot 1 (MLP): nudge the mic a few inches now (next sweep in 4${NBSP}s)"
            r.ev("Spot 1 (MLP): analyzed sweep 1b in 1.0${NBSP}s").ev("Spot 1 (MLP): analyzing sweep 1c")
            r.ev(n, 1000).ev("Spot 1 (MLP): analyzed sweep 1c in 1.1${NBSP}s").ev("Spot 1 (MLP): sweep 2 of 3", 4000); capture(r); r.ev("Spot 1 (MLP): analyzing sweep 2")
            r.ev(n, 1000).ev("Spot 1 (MLP): analyzing sweep 2 failed (IllegalStateException: no usable impulse response)").ev("Spot 1 (MLP): sweep 3 of 3", 4000); capture(r)
            r.ev("Spot 1 (MLP): analyzing sweep 3").ev("Spot 1 (MLP): analyzed sweep 3 in 1.0${NBSP}s").ev("Spot 1 (MLP): analyzing spot\u2026")
            r.ev(n, 1000).ev("Spot 1 (MLP): redo sweep 2 of 3").ev("Spot 1 (MLP): sweep 2 of 3", 4000)
            capture(r, upTo = "detect")
            stepShot(a, "21b-steps-first-spot-late-redo", r)
        }
        // 3: finished, all fine: every sweep is one line
        scenario {
            val r = fullFirstSpot()
            r.ev("Spot 1 (MLP): compression check: No compression found; largest shape change 0.3${NBSP}dB at 45${NBSP}Hz over 310 points (limit 0.5${NBSP}dB), repeat sweep differs by up to 0.2${NBSP}dB")
            r.m.finish(emptyList(), 5200)
            stepShot(a, "21c-steps-done-ok", r)
        }
        // 4: finished with warnings and a compression result that needs a look
        scenario {
            val r = fullFirstSpot()
            r.ev("Spot 1 (MLP): compression check: Compresses; largest shape change 2.1${NBSP}dB at 45${NBSP}Hz over 310 points (limit 0.5${NBSP}dB), repeat sweep differs by up to 0.4${NBSP}dB")
            r.m.finish(listOf("The mic clipped (12 samples) in this spot: lower the volume or the mic gain and measure the spot again.", "Sweep 3 is 4.2${NBSP}dB lower than the others between 80${NBSP}Hz and 200${NBSP}Hz."), 5200)
            stepShot(a, "21d-steps-done-warnings", r)
        }
        // 5: failed: the sound never reached the mic
        scenario {
            val r = newRun(StepPlan("Spot 2", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, title = "Spot 2"))
            r.ev("Spot 2: sweep 1 of 3"); capture(r); r.ev("Spot 2: analyzing sweep 1").ev("Spot 2: analyzed sweep 1 in 1.0${NBSP}s").ev("Spot 2: nudge the mic a few inches now (next sweep in 4${NBSP}s)")
            r.ev("Spot 2: sweep 2 of 3", 4000); capture(r, upTo = "detect")
            r.ev("No sound within 12${NBSP}s after the play command (room noise -72.0${NBSP}dBFS, detection threshold -60.0${NBSP}dBFS)", 12000)
            r.ev("Stopping playback and clearing the queue").ev("Queue stopped and cleared")
            r.m.failed("NoSignalException: No sound reached the mic within 12 s. Check the mic and that the speaker is playing.")
            stepShot(a, "21e-steps-failed", r)
        }
        // 6: moving mic, pink noise running with its countdown
        scenario {
            val r = newRun(StepPlan("Moving mic 1", MeasureMode.MOVING_MIC, MeasureKind.RAW, movingSeconds = 45.0, prepares = true, title = "Moving mic 1"))
            prepare(r, none = false)
            r.ev("Mic started (48${NBSP}kHz); recording 3${NBSP}s of room noise before the sound").ev("Starting the test sound: https://ha.example.invalid/local/room-eq/pink.flac", 3000)
            r.ev("Music Assistant reports Living Room playing after 0.9${NBSP}s").ev("Sound detected 1.4${NBSP}s after the play command (-30.0${NBSP}dBFS; room noise -72.0${NBSP}dBFS)")
            r.ev("Moving mic 1: test sound heard - move the mic slowly around the listening area").ev("Moving mic 1: 12 of 45 s integrated", 12000)
            stepShot(a, "21f-steps-moving-mic", r)
        }
        // the preparation row names the other EQ that is switched off
        scenario {
            val r = newRun(StepPlan("Spot 1 (MLP)", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, firstSpot = true, prepares = true, title = "Spot 1 (main spot)",
                highPass = app.roomeq.android.ma.HighPass(24, 30.0), otherEq = app.roomeq.android.ma.OtherEqMode.OFF,
                otherEqFilters = listOf("parametric EQ with 5 bands", "convolution (room correction, DRC-living.wav)")))
            r.ev("Reading the DSP config of Living Room")
            stepShot(a, "21g-steps-other-eq-off", r)
        }
        // 7: refine, the compression check skipped
        scenario {
            val r = newRun(StepPlan("Spot 1", MeasureMode.SWEEP_SPOTS, MeasureKind.REFINE, 3, firstSpot = true, prepares = true, title = "Spot 1 (main spot)"))
            r.ev("Reading the DSP config of Living Room").ev("This app's fit is on for Living Room").ev("Settling for 2${NBSP}s (a DSP change restarts playback)").ev("Reading the DSP config after settling", 2000)
            r.ev("Spot 1: ${app.roomeq.android.core.analysis.CompressionResult.SKIPPED_TEXT}")
            r.ev("Spot 1: sweep 1 of 3"); capture(r); r.ev("Spot 1: analyzing sweep 1").ev("Spot 1: nudge the mic a few inches now (next sweep in 4${NBSP}s)").ev("Spot 1: analyzed sweep 1 in 1.0${NBSP}s")
            r.ev("Spot 1: sweep 2 of 3", 4000); capture(r, upTo = "listen")
            stepShot(a, "21g-steps-refine", r)
        }
    }

    private fun scenario(f: () -> Unit) = f()

    /** The speaker page: what is on the speaker now with Undo, the speaker's sessions, the tools and New measurement. */
    private fun sessions() {
        val i = preview(SpeakerActivity::class.java).putExtra("player_id", FakeSession.NEUTRAL_ID).putExtra("name", FakeSession.NEUTRAL_NAME)
        val a = Robolectric.buildActivity(SpeakerActivity::class.java, i).setup().get()
        a.previewSessions(FakeSession.summariesOf())
        settle()
        shoot(a, "14-sessions", null)
        // Settings
        val s = Robolectric.buildActivity(SettingsActivity::class.java, preview(SettingsActivity::class.java)).setup().get()
        settle()
        shoot(s, "15-settings", null)
    }

    // ---------------------------------------------------------------- rendering

    private fun section(a: Activity, title: String): Section =
        find(root(a)) { it is Section && find(it) { t -> t is TextView && t.text.toString() == title } != null && it.collapsible } as Section

    private fun expand(a: Activity, title: String) { section(a, title).expanded = true }
    private fun collapse(a: Activity, title: String) { section(a, title).expanded = false }

    private fun settle() { shadowOf(Looper.getMainLooper()).idle() }

    private fun call(o: Any, name: String, vararg args: Any?): Any? {
        val m = o.javaClass.declaredMethods.first { it.name == name || it.name.startsWith("$name\$") }
        m.isAccessible = true
        return m.invoke(o, *args)
    }

    private fun statusOf(a: Activity): BannerView? = find(a.findViewById(android.R.id.content)) { it is BannerView } as BannerView?

    private fun find(v: View, pred: (View) -> Boolean): View? {
        if (pred(v)) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i), pred)?.let { return it }
        return null
    }

    private fun root(a: Activity): View = (a.findViewById<ViewGroup>(android.R.id.content)).getChildAt(0)

    private fun layout(v: View, w: Int, h: Int) {
        v.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), if (h > 0) MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY) else MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        v.layout(0, 0, v.measuredWidth, v.measuredHeight)
    }

    /** The phone screen, scrolled so the text [anchor] (a card or table title) is near the top. */
    private fun shoot(a: Activity, name: String, anchor: String?, above: Int = 40) {
        val dm = a.resources.displayMetrics
        val r = root(a)
        layout(r, dm.widthPixels, dm.heightPixels)
        val sv = find(r) { it is ScrollView } as ScrollView
        if (anchor == null) sv.scrollTo(0, 0) else {
            val t = find(sv) { ((it is TextView && it.text.toString().startsWith(anchor) && it.contentDescription?.startsWith("Go to") != true) || (it is CurveView && it.title == anchor)) && it.isShown } ?: error("$name: no '$anchor' on screen")
            var y = 0; var v: View = t
            while (v !== sv) { y += v.top; v = v.parent as View }
            sv.scrollTo(0, (y - (above * dm.density).toInt()).coerceAtLeast(0))   // the status banner is pinned above the scroll area (Ui.root), so cards scroll under its lower edge, never under the banner
        }
        save(r, dm.widthPixels, dm.heightPixels, name + "-screen", Pal.of(a).bg)
    }

    /** The whole scrolling column. */
    private fun full(a: Activity, name: String) {
        val dm = a.resources.displayMetrics
        val r = root(a); layout(r, dm.widthPixels, dm.heightPixels)
        val col = (find(r) { it is ScrollView } as ScrollView).getChildAt(0)
        save(col, col.width, col.height, "$name-full", Pal.of(a).bg)
    }

    private fun save(v: View, w: Int, h: Int, name: String, bg: Int, pre: ((Canvas) -> Unit)? = null) {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(bg); pre?.invoke(c)
        v.draw(c)
        val f = File(out, "$name.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        assertTrue(f.length() > 1000)
    }

    /** The dialog over the dimmed screen, as the phone shows it. */
    private fun dialog(a: Activity, d: AlertDialog, name: String) {
        val dm = a.resources.displayMetrics
        val r = root(a); layout(r, dm.widthPixels, dm.heightPixels)
        val screen = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        Canvas(screen).also { it.drawColor(Pal.of(a).bg); r.draw(it) }
        settle()   // the show listener (button styling) runs on the looper
        val dv = d.window!!.decorView
        val dw = (dm.widthPixels * 0.9).toInt()
        layout(dv, dw, 0)
        val out2 = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(out2)
        c.drawBitmap(screen, 0f, 0f, null); c.drawColor(Color.argb(150, 0, 0, 0))
        c.save(); c.translate(((dm.widthPixels - dv.measuredWidth) / 2).toFloat(), ((dm.heightPixels - dv.measuredHeight) / 2).toFloat()); dv.draw(c); c.restore()
        val f = File(out, "$name-screen.png")
        f.outputStream().use { out2.compress(Bitmap.CompressFormat.PNG, 100, it) }
        out2.recycle(); screen.recycle()
        assertTrue(f.length() > 1000)
    }
}

/** Realistic fake measurement data (a living room with a 48 Hz mode, a 120 Hz bump and a 2.4 kHz dip). */
internal object Fake {
    val grid: DoubleArray = LogGrid.forSampleRate(48000)
    private fun res(f: Double, f0: Double, g: Double, q: Double) = g / (1 + (q * (f / f0 - f0 / f)).pow(2))

    /** Extra modes, so the fewest-filters fits and the most accurate one use different numbers of filters. */
    private val extra = listOf(Triple(30.0, 5.0, 6.0), Triple(80.0, 7.0, 9.0), Triple(150.0, 3.5, 6.0), Triple(55.0, -4.0, 9.0), Triple(110.0, -5.0, 5.0), Triple(200.0, 4.0, 8.0), Triple(340.0, 3.0, 6.0))
    private fun room(shift: Double, f: Double) = -30.0 + res(f, 48.0 * (1 + 0.03 * shift), 9.0, 6.0) + res(f, 120.0, 5.0, 4.0) + extra.sumOf { (f0, g, q) -> res(f, f0 * (1 + 0.01 * shift), g, q) } +
        res(f, 2400.0 * (1 - 0.02 * shift), -4.0, 3.0) - 10 * log10(1 + (30.0 / f).pow(4)) - 10 * log10(1 + (f / 16000.0).pow(4)) +
        0.6 * sin(7.3 * ln(f) + shift) - 2.0 * log2(f / 1000.0).coerceAtLeast(0.0) * 0.5

    private fun snr(f: Double, extra: Double, hole: Double = 0.0) = 48.0 - extra - hole * exp(-(log2(f / 70.0)).pow(2) / 0.04) - 40.0 * exp(-(log2(f / 20.0)).pow(2) / 0.15) - 14.0 * exp(-(log2(f / 32.0)).pow(2) / 0.4) * (extra / 8.0)

    private fun spot(name: String, mlp: Boolean, shift: Double, snrLoss: Double, first: Boolean, hole: Double = 0.0): PositionResult {
        val sweeps = (0 until 3).map { k ->
            val l = DoubleArray(grid.size) { room(shift, grid[it]) + 0.2 * sin(3.1 * ln(grid[it]) + k + shift) }
            SweepResult(FrequencyResponse(grid, l, DoubleArray(grid.size) { snr(grid[it], snrLoss, hole) }), 48_000, 0, 0.3, 100)
        }
        val sp = SpotAverage.average(sweeps)
        val fund = sp.response.levelDb
        fun rel(k: Int, i: Int): Double {
            val f = grid[i]; if (k * f > 19_000 || f < 20) return Double.NaN
            return when (k) {
                2 -> -40.0 + 14.0 * exp(-(log2(f / 35.0)).pow(2) / 0.5)
                3 -> -48.0 + 9.0 * exp(-(log2(f / 40.0)).pow(2) / 0.5)
                4 -> -62.0 + 4.0 * exp(-(log2(f / 40.0)).pow(2) / 0.5)
                else -> -66.0
            } + 0.5 * sin(5 * ln(f) + shift)
        }
        val dist = DistortionResult(grid, fund, (2..5).map { k -> DoubleArray(grid.size) { i -> fund[i] + rel(k, i) } }, (2..5).map { DoubleArray(grid.size) { i -> fund[i] - 85.0 } })
        val comp = if (first) compOk() else null
        val labels = if (first) listOf("1", "1b", "1c", "2", "3") else listOf("1", "2", "3")
        val timing = labels.mapIndexed { k, l ->
            SweepTiming(l, SweepTiming.REFERENCE, 1180.0 + 37 * k + 11 * shift, 54.0 - shift, if (shift == 2.0 && k == 1) 0.3 else 41.6 + 0.1 * k - shift * 0.05, !(shift == 2.0 && k == 1), 53.0)
        }
        return PositionResult(
            name, mlp, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings,
            -9.8 - shift * 0.4, 0, -71.2 + shift * 0.3, -24.5 - shift * 0.5, 42L,
            distortion = dist, compression = comp, preRollSec = 3.0, timing = timing,
        )
    }

    private fun compGrid(v: (Double) -> Double) = DoubleArray(grid.size) { i -> if (grid[i] in 25.0..18000.0) v(grid[i]) else Double.NaN }
    internal fun compOk() = CompressionResult(grid, compGrid { 0.12 * sin(ln(it)) }, 0.31, 45.0, 310, 6.0, 0.5, compGrid { 0.15 }, CompressionStatus.OK, null, 0.21,
        judgedLoHz = 29.97, judgedHiHz = 14_482.0, lfMinus6Hz = 21.19, hfMinus6Hz = 20_480.0, marginAtWorstDb = -0.29, worstMarginDb = -0.29, fitLowHz = 20.0, fitHighHz = 20_000.0)
    internal fun compFlagged() = CompressionResult(grid, compGrid { if (it < 90.0) -2.1 else 0.1 }, 2.1, 45.0, 310, 6.0, 0.5, compGrid { 0.3 }, CompressionStatus.COMPRESSES, null, 0.4,
        judgedLoHz = 29.97, judgedHiHz = 14_482.0, lfMinus6Hz = 21.19, hfMinus6Hz = 20_480.0, marginAtWorstDb = 1.3, worstMarginDb = 1.3, fitLowHz = 20.0, fitHighHz = 20_000.0)
    /** Over its limit at 60-90 Hz only: the line crosses the limit inside the judged range (29.97 Hz up), not at its start. */
    internal fun compCrossesInside() = CompressionResult(grid, compGrid { if (it in 60.0..90.0) -2.1 else 0.1 }, 2.1, 70.0, 310, 6.0, 0.5, compGrid { 0.3 }, CompressionStatus.COMPRESSES, null, 0.4,
        judgedLoHz = 29.97, judgedHiHz = 14_482.0, lfMinus6Hz = 21.19, hfMinus6Hz = 20_480.0, marginAtWorstDb = 1.3, worstMarginDb = 1.3, fitLowHz = 20.0, fitHighHz = 20_000.0)
    internal fun compShaky() = CompressionResult(grid, compGrid { if (it in 600.0..900.0) -1.1 else 0.1 }, 1.1, 739.0, 310, 6.0, 0.5, compGrid { if (it in 400.0..2000.0) 1.6 else 0.3 }, CompressionStatus.NOT_RELIABLE, null, 1.6)

    /** Each result the compression check can give, one per spot (a real session only has one on its first spot). */
    val compressionVariants: List<PositionResult> by lazy {
        fun withComp(p: PositionResult, name: String, c: CompressionResult, levelOnly: Boolean = false) = PositionResult(
            // one main spot only (two would be an impossible session: combining refuses it)
            name, name.contains("MLP"), p.mode, p.response, p.sweeps, p.spot,
            p.warnings + (if (levelOnly) listOf("The timing reference was not heard in sweeps 1, 2, 3: placed by the sound level instead (less exact), clock offset not measured. Check that the speaker plays 5\u00A0kHz to 20\u00A0kHz.") else emptyList()),
            p.peakDbfs, p.clippedSamples, p.noiseRmsDbfs, p.signalRmsDbfs, p.latencyMs,
            distortion = p.distortion, compression = c, preRollSec = p.preRollSec,
            // the last variant is a speaker that does not play the timing reference (placed by the sound level)
            timing = if (levelOnly) listOf("1", "2", "3").mapIndexed { k, l -> SweepTiming(l, SweepTiming.LEVEL, 1240.0 + 20 * k) } else p.timing,
        )
        val base = positions[0]
        listOf(
            withComp(base, "Spot 1 (MLP)", compOk()), withComp(positions[1], "Spot 2", compFlagged()), withComp(positions[2], "Spot 3", compShaky()),
            withComp(base, "Spot 4", CompressionResult.notRun(CompressionStatus.SKIPPED, CompressionResult.SKIPPED_TEXT), levelOnly = true),
            withComp(base, "Spot 5", CompressionResult.notRun(CompressionStatus.NOT_JUDGED)),
        )
    }

    val positions: List<PositionResult> = listOf(
        spot("Spot 1 (MLP)", true, 0.0, 0.0, true),
        spot("Spot 2", false, 1.0, 3.0, false),
        spot("Spot 3", false, 2.0, 9.0, false),
    )

    /** The same room with a narrow low-SNR notch near 70 Hz in every spot, inside the fit range: the fit leaves it out. */
    val lowSnrPositions: List<PositionResult> = listOf(
        spot("Spot 1 (MLP)", true, 0.0, 0.0, true, hole = 60.0),
        spot("Spot 2", false, 1.0, 3.0, false, hole = 60.0),
        spot("Spot 3", false, 2.0, 9.0, false, hole = 60.0),
    )
    val lowSnrFit: FitOutcome by lazy { SessionMath.fit(SessionMath.combine(lowSnrPositions, settings, cal), settings, cal) }
    /** Both shelves switched off in Advanced: the fit says which filter layouts it left out. */
    val noShelfSettings: SessionSettings by lazy { settings.copy(allowLowShelf = false, allowHighShelf = false) }
    val noShelfFit: FitOutcome by lazy { SessionMath.fit(SessionMath.combine(positions, noShelfSettings, cal), noShelfSettings, cal) }

    const val CAL_TEXT = "\"Sens Factor =-1.2dB, SERNO: 0000000\"\n" +
        "10 -2.1\n20 -0.8\n50 -0.2\n100 0.0\n1000 0.0\n5000 0.6\n10000 1.4\n15000 2.2\n20000 3.1\n"
    val cal: MicCal = MicCal.parse(CAL_TEXT)
    val level = LevelCheck(-71.4, -52.3, 0, 48000, emptyList())
    val settings = SessionSettings("up_living", "Living Room", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)
    /** Both peak limits 1.5 dB: the two fewest-filters fits are the same. */
    val sameSettings: SessionSettings by lazy { settings.copy(peakAllowDb = 1.5, peakAllowGoalDb = 1.5) }
    val sameFit: FitOutcome by lazy { SessionMath.fit(SessionMath.combine(positions, sameSettings, cal), sameSettings, cal) }
    /** A filter count that is none of the three choices, for the "picked" screenshots. */
    val pickN: Int get() = (fit.searchTable.map { it.n }.filter { it >= 1 && fit.picks.containsKey(it) } - FitChoices.toggle(fit).map { it.bands.size }.toSet()).let { it.getOrNull(it.size / 2) ?: 1 }
    /** A real fit ended early: "Use the best fit so far" pressed as soon as 3 filters are being fitted. */
    val stoppedFit: FitOutcome by lazy {
        val ctl = app.roomeq.android.core.fit.FitControl()
        SessionMath.fit(SessionMath.combine(positions, settings, cal), settings, cal, ctl) { p -> if (p.n >= 3) ctl.finishNow() }
    }
    val fit: FitOutcome by lazy { SessionMath.fit(SessionMath.combine(positions, settings, cal), settings, cal) }

    fun players(): List<MaPlayer> = listOf(
        MaPlayer("up_living_room", "Living Room", "universal_player", true, "idle", null, emptyList(), emptyList(), "player", "native", null, JsonObject(emptyMap()), true, 28.0, false),
        MaPlayer("up_living", "Living Room", "universal_player", true, "idle", null, emptyList(), emptyList(), "player", "native", null, JsonObject(emptyMap()), true, 32.0, false),
        MaPlayer("up_speaker_1", "Speaker 1", "universal_player", true, "playing", null, emptyList(), emptyList(), "player", "native", null, JsonObject(emptyMap()), true, 40.0, false),
    )

    fun dsp(): JsonObject = Json.parseToJsonElement("""
        {"enabled": true, "input_gain": 0, "output_gain": 0, "filters": [
          {"type": "parametric_eq", "enabled": true, "preamp": 0, "bands": [
            {"frequency": 47.5, "q": 6.2, "gain": -8.4, "type": "peak", "enabled": true},
            {"frequency": 121.0, "q": 3.8, "gain": -4.6, "type": "peak", "enabled": true},
            {"frequency": 2350.0, "q": 2.9, "gain": 2.5, "type": "peak", "enabled": true},
            {"frequency": 9000.0, "q": 0.71, "gain": -1.5, "type": "high_shelf", "enabled": true}]},
          {"type": "tone_control", "enabled": false, "bass_level": 0, "mid_level": 0, "treble_level": 0},
          {"type": "parametric_eq", "enabled": true, "preamp": 0, "bands": [
            {"frequency": 80.0, "q": 0.71, "gain": -3.0, "type": "low_shelf", "enabled": true}]}
        ]}""").jsonObject

    private fun at(h: Int, m: Int, s: Int, day: Int = 3): Long = Calendar.getInstance(TimeZone.getTimeZone("America/New_York")).apply {
        clear(); set(2026, Calendar.DECEMBER, day, h, m, s)
    }.timeInMillis

    fun summaries(): List<SessionSummary> = listOf(
        SessionSummary("s3", at(18, 58, 47), at(19, 10, 0), "Living Room", "up_living", MeasureKind.RAW, SessionStatus.ENDED, 3, "Harman", true, 2, "v0.2.6", appliedOption = SessionMath.OPTION_TIGHT, appliedLabel = "Fewest filters, peaks within 1.0 dB (7 filters)"),
        SessionSummary("s2", at(7, 12, 5), at(7, 30, 0), "Living Room", "up_living_room", MeasureKind.REFINE, SessionStatus.ENDED, 4, "Flat", true, 1, "v0.2.5", appliedOption = "best"),
        SessionSummary("s1", at(21, 4, 0, 2), at(21, 9, 0, 2), "Speaker 1", "up_speaker_1", MeasureKind.RAW, SessionStatus.IN_PROGRESS, 1, "Room curve", false, 0, "v0.2.5"),
    )

    /** The speaker's other EQ as the app reads it (one high-pass of its own, a parametric EQ, a tone control already off). */
    val otherEqLive = listOf(
        app.roomeq.android.ma.OtherEqFilter(1, "high_low_pass", "h1", true, "high-pass 24 dB/oct Butterworth at 30\u00A0Hz"),
        app.roomeq.android.ma.OtherEqFilter(2, "parametric_eq", "h2", true, "parametric EQ with 5 bands"),
        app.roomeq.android.ma.OtherEqFilter(3, "tone_control", "h3", false, "tone control (bass +2 dB, treble 0 dB)"),
    )
    val otherEqState = app.roomeq.android.engine.OtherEqState(
        app.roomeq.android.ma.OtherEqMode.OFF,
        switchedOff = listOf(
            app.roomeq.android.ma.SwitchedOffFilter(2, "parametric_eq", "h2", "parametric EQ with 5 bands"),
            app.roomeq.android.ma.SwitchedOffFilter(4, "convolution", "h4", "convolution (room correction, DRC-living.wav)"),
        ),
        activeChain = listOf("high-pass 24 dB/oct Butterworth at 30\u00A0Hz (this app)"), gains = listOf("input gain +3 dB"),
    )
    val otherEqPlan = app.roomeq.android.ma.SetupPlan(
        true, false, listOf("high-pass 24 dB/oct Butterworth at 30\u00A0Hz (this app)", "safety limiter"), emptyList(),
        switchedOff = listOf("parametric EQ with 5 bands", "convolution (room correction, DRC-living.wav)"),
        keptOther = emptyList(), gainsReported = listOf("input gain +3 dB"),
        adopted = "your high-pass 24 dB/oct Butterworth at 30\u00A0Hz (filter 2)",
        notes = listOf("The speaker's other EQ changed since this session recorded it: the tone control that was off is on now."),
    )

    /** A new session in progress with [pos] kept (RAW, the app's EQ switched off, nothing fitted). */
    fun liveSession(pos: List<PositionResult> = positions): SavedSession {
        val s = SavedSession("live1", at(14, 5, 0), at(14, 20, 0), "v0.2.9", 19, "up_living", "Living Room", "85", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings.copy(highPass = app.roomeq.android.ma.HighPass(24, 30.0)),
            cal = SavedCal.of(cal, "calibration.txt"), dspDuring = dsp(), ourIndexDuring = 0, ourFilterSwitchedOff = true, levelCheck = level)
        s.otherEqState = otherEqState
        s.positions += pos
        s.compressionCheck = pos.firstNotNullOfOrNull { p -> p.compression?.let { c -> app.roomeq.android.engine.CompressionCheck(c, p.quietSweep, p.repeatSweep) } }
        return s
    }

    fun savedSession(): Pair<SavedSession, Map<String, FitOutcome>> {
        val s = SavedSession("s3", at(18, 58, 47), at(19, 10, 0), "v0.2.6", 8, "up_living", "Living Room", "32", MeasureKind.RAW, SessionStatus.ENDED, settings,
            cal = SavedCal.of(cal, "calibration.txt"), dspDuring = dsp(), ourIndexDuring = 0, ourFilterSwitchedOff = true, levelCheck = level)
        s.otherEqRecorded = false
        s.captureInfo = "USB-Audio - UMM-6; 48000 Hz PCM16; source UNPROCESSED; mono; effects none"   // a raw rate, as v0.2.6 files stored it
        s.positions += positions
        s.log = listOf("6:58:47 PM session opened: Living Room (up_living), RAW, app v0.2.6 (code 8), screen kept on", "6:58:52 PM level check: noise -71.4 dBFS, peak -52.3 dBFS, clipped 0, 48000 Hz", "7:01:10 PM Spot 1 (MLP) done: signal -24.5 dBFS, noise -71.2 dBFS, peak -9.8 dBFS, clipped 0")
        val outcomes = HashMap<String, FitOutcome>()
        val p1 = FitParams(settings, listOf(0, 1, 2))
        val o1 = Retune.fit(s, p1); s.fits += Retune.toStored("fit-1", at(19, 2, 30), p1, o1); outcomes["fit-1"] = o1
        val p2 = FitParams(settings.copy(target = BuiltInTargets.harman2013(48_000.0), flatnessDb = 2.0), listOf(0, 1))
        val o2 = Retune.fit(s, p2); s.fits += Retune.toStored("fit-2", at(19, 6, 12), p2, o2); outcomes["fit-2"] = o2
        // the applied choice is fit 1's own (so the Details line names a fit that exists in this session)
        val f1 = s.fits.first()
        s.events += SessionEvent(at(19, 4, 0), SavedSession.EVENT_APPLY, "fit-1", "applied ${SessionMath.optionText(f1.option, f1.bands.size, f1.params.settings.peakAllowDb, f1.params.settings.peakAllowGoal)}: ${f1.bands.size} bands at filter 2", f1.option)
        return s to outcomes
    }
}
