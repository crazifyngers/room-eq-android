package app.roomeq.android.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.View.MeasureSpec
import app.roomeq.android.CompareActivity
import app.roomeq.android.HomeActivity
import app.roomeq.android.SafetyNotice
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.loudness.LevelMatch
import app.roomeq.android.engine.ComparisonMode
import app.roomeq.android.engine.ComparisonMusicText
import app.roomeq.android.engine.MusicKind
import app.roomeq.android.engine.MusicState
import app.roomeq.android.engine.NoMusicException
import app.roomeq.android.engine.SafetyResult
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.Executor

/**
 * v0.4 screenshots of every Compare screen, light and dark, at 412 x 915 dp (420 dpi): written to the release folder as
 * <nn>-<name>-<light|dark>.png. Screens are as long as their content (nothing is cut off at the fold); dialogs are shown over the dimmed screen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CompareShotTest {
    private val fx = CompareFixtures
    private val outDir = File(System.getProperty("compare.shots") ?: "build/shots").apply { mkdirs() }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = all("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = all("dark")

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun oneCurveLight() = oneCurve("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun oneCurveDark() = oneCurve("dark")

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun musicLight() = music("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun musicDark() = music("dark")

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun trustLight() = trust("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun trustDark() = trust("dark")

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun attemptsLight() = attempts("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun attemptsDark() = attempts("dark")

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun shellLight() = shell("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun shellDark() = shell("dark")

    /**
     * Compare in the session shell: the hub (the first screen and the whole page), the sheets its summary rows open, the menu, and the other
     * screens with the header. Also the natural height of the hub page, which is written to hub-heights.txt.
     */
    private fun shell(tag: String) {
        fun fixed(a: CompareActivity, nn: Int, name: String) {   // the screen as the phone shows it, cut at the fold
            val dm = a.resources.displayMetrics
            val r = a.shellView.root
            r.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dm.heightPixels, MeasureSpec.EXACTLY))
            r.layout(0, 0, dm.widthPixels, dm.heightPixels)
            val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
            Canvas(bmp).also { it.drawColor(Pal.of(a).bg); r.draw(it) }
            save(bmp, file(nn, name, tag))
        }
        fun overSheet(a: CompareActivity, sh: Sheet, nn: Int, name: String) {
            sheet(a, a.shellView.root, sh, nn, name, tag)
        }
        for ((nn0, pair) in listOf(30 to ("matched" to fx.matched()), 40 to ("needs-rematch" to fx.needsRematch()))) {
            val (nm, st) = pair
            val a = compare(); a.previewHub(st, fx.entries); settle()
            fixed(a, nn0, "hub-top-$nm")
            screen(a, a.shellView.root, nn0 + 1, "hub-full-$nm", tag)
            val dm = a.resources.displayMetrics
            a.uiView.col.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            File(outDir, "hub-heights.txt").appendText("$tag $nm: page column ${a.uiView.col.measuredHeight} px (${(a.uiView.col.measuredHeight / dm.density).toInt()} dp), screen ${dm.heightPixels} px\n")
            overSheet(a, a.hubViews!!.presetsSheet(), nn0 + 2, "sheet-presets-$nm")
            overSheet(a, a.hubViews!!.levelSheet(), nn0 + 3, "sheet-level-match-$nm")
            overSheet(a, CompareScreens.menuSheet(a.uiView), nn0 + 4, "menu-$nm")
            done(a)
        }
        // the presets sheet after B was moved onto A's preset (A follows to B's old one)
        val p = compare(); p.previewHub(fx.matched(), fx.entries); settle()
        val ps = p.hubViews!!.presetsSheet(); ShotKit.tagged(ps.root, "pick-b-0").performClick(); settle()
        overSheet(p, ps, 50, "sheet-presets-swapped"); done(p)
        val one = compare(); one.previewHub(fx.oneCurveHub(), fx.oneCurve); settle()
        fixed(one, 51, "hub-top-one-curve"); done(one)
        val ab = compare(); ab.previewAb(AbState("Living Room", "Uncorrected", "Harman", "B", busy = false)); settle(); fixed(ab, 52, "ab"); done(ab)
        val bl = compare(); bl.previewBlind(BlindState(3, 16, 2, true, true, true, true, false)); settle(); fixed(bl, 53, "blind"); done(bl)
        val br = compare(); br.previewBlindResult(CompareText.blindResult(fx.outcome(12, 16), "Uncorrected", "Harman")); settle(); fixed(br, 54, "blind-result"); done(br)
        val mp = compare(); mp.showMatchState(MatchProgressState("Living Room", 3, "35\u00A0%", listOf(
            listOf("Uncorrected", "at 0 dB (1 of 2)", "-23.4 dB"), listOf("B&K", "at 0 dB (1 of 2)", "-21.7 dB")), 74, null)); settle(); fixed(mp, 55, "match-progress"); done(mp)
        val nm = compare(); nm.previewNoMusic(); settle(); fixed(nm, 56, "no-music"); done(nm)
    }

    private fun attempts(tag: String) {
        val umm6 = app.roomeq.android.engine.InputDeviceId(12, "UMM-6", "USB_DEVICE", true)
        val phone = app.roomeq.android.engine.InputDeviceId(3, "Built-in mic", "BUILTIN_MIC", false)
        val mics = listOf(
            PickerMic(phone, "Built-in mic (BUILTIN_MIC, id 3)", MicCalState(Tone.WARN, "No calibration file for this input: the levels are relative to the mic. Load the mic's file in the session's Microphone sheet for real levels.")),
            PickerMic(umm6, "[USB] UMM-6 (USB_DEVICE, id 12)", MicCalState(Tone.OK, "\u2713 Calibration file loaded: umm6-cal.txt (20\u00A0Hz\u201320\u00A0kHz). The levels are corrected for this mic.")),
        )
        // the failed level match, with Export details
        val a1 = compare(); a1.previewHub(fx.matched(), fx.entries); settle()
        dialog(a1, a1.shellView.root, CompareDialogs.matchEnded(a1.uiView, false, "The microphone stopped delivering audio.\n\nNothing was saved.", {}, {}, onExport = {})!!, 22, "level-match-failed-export-details", tag); done(a1)
        // the microphone step: the session's microphone is preselected
        val a2 = compare(); a2.previewHub(fx.matched(), fx.entries); settle()
        val p2 = MicPicker(a2.uiView, a2); p2.show(mics, umm6.key, { _ -> }); settle()
        sheet(a2, a2.shellView.root, p2.sheet!!, 23, "level-match-mic-picker-session-mic", tag); done(a2)
        // the phone microphone chosen: only its calibration state, no session-mic warning (any mic may level-match)
        val a3 = compare(); a3.previewHub(fx.matched(), fx.entries); settle()
        val p3 = MicPicker(a3.uiView, a3); p3.show(mics, umm6.key, { _ -> }); settle()
        ShotKit.tagged(p3.sheet!!.root, "mic-0")!!.performClick(); settle()
        sheet(a3, a3.shellView.root, p3.sheet!!, 24, "level-match-mic-picker-phone-mic", tag); done(a3)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun fakeRoomLight() = fakeRoom("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun fakeRoomDark() = fakeRoom("dark")

    /**
     * The summary of a real level-match run against the fake Music Assistant and simulated room, on the set the rc4 run had (Uncorrected saved
     * as a copy of Harman), after the app saved Uncorrected again: the levels differ as the filters predict. Also the hub that offers the repair.
     */
    private fun fakeRoom(tag: String) {
        val fix = app.roomeq.android.engine.LevelMatchFixture(setPreamps = mapOf("Harman" to -3.5, "B&K" to -3.3))
        fix.up()
        val result = try {
            val h = fix.fake.presets.values.first { it["name"].toString().contains("Harman") }["config"] as kotlinx.serialization.json.JsonObject
            val fl = (h["filters"] as kotlinx.serialization.json.JsonArray).toMutableList()
            fl.add(fl.size - 1, kotlinx.serialization.json.Json.parseToJsonElement("""{"enabled":false,"type":"gain","gain":0.0}"""))
            val bad = kotlinx.serialization.json.JsonObject(h.toMutableMap().apply { put("filters", kotlinx.serialization.json.JsonArray(fl)) })
            fix.fake.presets["rc4u"] = kotlinx.serialization.json.Json.parseToJsonElement("""{"name":"${fix.speaker} - req - Uncorrected","preset_id":"rc4u","config":$bad}""") as kotlinx.serialization.json.JsonObject
            fix.fake.dsp[fix.pid] = h
            val problem = fix.dsp.setProblem(fix.pid, fix.set())!!
            val hub = HubState(fix.speaker, fix.set().map { HubPreset(it.curve, CompareText.gain(it.gainDb)) }, HubStatus.NEEDS_REMATCH, "Needs a level match", problem.short, repairsUncorrected = problem.text)
            val a0 = compare(); a0.previewHub(hub, fix.set()); settle()
            org.junit.Assert.assertEquals("Because the preset Uncorrected holds the correction of Harman.", (ShotKit.find(ShotKit.tagged(a0.uiView.root, "hub-status")) { it is android.widget.TextView && (it as android.widget.TextView).text.startsWith("Because") } as android.widget.TextView).text.toString())
            org.junit.Assert.assertEquals(CompareText.REPAIR_NOTE, (ShotKit.tagged(a0.hubViews!!.levelSheet().root, "hub-uncorrected-repair") as android.widget.TextView).text.toString())
            screen(a0, a0.shellView.root, 26, "compare-hub-uncorrected-repair", tag); done(a0)
            fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
            val room = app.roomeq.android.engine.LevelRoom(fix)
            app.roomeq.android.engine.LevelMatchFlow(fix.dsp, room, room, { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }, room,
                { app.roomeq.android.engine.VolumeReading(50.0, false) }, app.roomeq.android.engine.ComparisonMarker(app.roomeq.android.engine.InMemoryKeyValue()))
                .run(app.roomeq.android.engine.LevelMatchRequest(fix.pid, fix.speaker, 50.0, rate = 48_000, loHz = 40.0, hiHz = 16_000.0,
                    mic = app.roomeq.android.engine.InputDeviceId(12, "UMM-6", "USB_DEVICE", true), micCalName = "umm6-cal.txt", spl = app.roomeq.android.core.analysis.SplScale.estimate(-10.0)))
        } finally { fix.down() }
        val info = CompareText.result(result)
        org.junit.Assert.assertEquals("UMM-6 (USB)", info.inputText)
        val a1 = compare(); a1.previewHub(fx.matched(), fx.entries); settle()
        val d = CompareDialogs.matchResult(a1.uiView, info, {}, {})!!; settle()
        org.junit.Assert.assertEquals("Measured with: UMM-6 (USB)", (ShotKit.tagged(d.window!!.decorView, "result-input") as android.widget.TextView).text.toString())
        dialog(a1, a1.shellView.root, d, 27, "level-match-summary-fake-room-fixed", tag); done(a1)
    }

    private fun sheet(a: Activity, root: View, sh: Sheet, nn: Int, name: String, tag: String) {
        val dm = a.resources.displayMetrics
        root.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dm.heightPixels, MeasureSpec.EXACTLY))
        root.layout(0, 0, dm.widthPixels, dm.heightPixels)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Pal.of(a).bg); root.draw(c); c.drawColor(Color.argb(115, 0, 0, 0))
        val sr = sh.root
        sr.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dm.heightPixels - 96, MeasureSpec.AT_MOST))
        sr.layout(0, 0, sr.measuredWidth, sr.measuredHeight)
        c.save(); c.translate(0f, (dm.heightPixels - sr.measuredHeight).toFloat()); sr.draw(c); c.restore()
        save(bmp, file(nn, name, tag))
    }

    /** The "levels did not change" refusal, and a correct summary with the measured and predicted columns. */
    private fun trust(tag: String) {
        val names = listOf("Uncorrected", "B&K", "Harman"); val gains = listOf(-3.1, -1.8, 0.0)
        val rows = names.mapIndexed { i, c -> MatchResultRow(c, DisplayFmt.db(-24.0 - gains[i]), DisplayFmt.db(gains[i]) + if (i == 2) " (reference)" else "", "OK") }
        val changes = listOf(listOf("Uncorrected", DisplayFmt.dbSigned(0.0), DisplayFmt.dbSigned(0.0), "\u2248\u00A071\u00A0dB\u00A0SPL"),
            listOf("B&K", DisplayFmt.dbSigned(-1.3), DisplayFmt.dbSigned(-1.6), "\u2248\u00A070\u00A0dB\u00A0SPL"), listOf("Harman", DisplayFmt.dbSigned(-3.0), DisplayFmt.dbSigned(-2.7), "\u2248\u00A068\u00A0dB\u00A0SPL"))
        val info = MatchResultInfo(true, LevelMatch.summaryText(names, gains), "All presets are within 0.2\u00A0dB of each other.\nSave these gains into the presets? Nothing is written until you confirm.", rows, false,
            changes, "Change against Uncorrected", "UMM-6 (USB)")
        val a1 = compare(); a1.previewHub(fx.matched(), fx.entries); settle()
        dialog(a1, a1.shellView.root, CompareDialogs.matchResult(a1.uiView, info, {}, {})!!, 20, "level-match-summary-measured-predicted", tag); done(a1)
        val ref = RefusalInfo(app.roomeq.android.engine.LevelMatchUntrustworthyException.TITLE,
            CompareText.refusal(app.roomeq.android.engine.LevelMatchUntrustworthyException("Uncorrected", listOf())).message,
            listOf(listOf("Uncorrected", DisplayFmt.dbSigned(0.0), DisplayFmt.dbSigned(0.0)), listOf("B&K", DisplayFmt.dbSigned(-1.6), DisplayFmt.dbSigned(0.1)), listOf("Harman", DisplayFmt.dbSigned(-2.7), DisplayFmt.dbSigned(-0.1))),
            "Change against Uncorrected")
        val a2 = compare(); a2.previewHub(fx.matched(), fx.entries); settle()
        dialog(a2, a2.shellView.root, CompareDialogs.matchRefused(a2.uiView, ref, {}, {}, onExport = {})!!, 21, "level-match-refused-levels-did-not-change", tag); done(a2)
    }

    /** A/B on the speaker's own music: playing, paused with a queue, and an empty queue. */
    private fun music(tag: String) {
        val a1 = compare(); a1.injectRunner(CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, live = "B", music = MusicState(MusicKind.PLAYING, "Song One", "The Band", 5))), ComparisonMode.SIGHTED, "Uncorrected", "Harman"); settle()
        screen(a1, a1.shellView.root, 14, "ab-music-playing", tag); done(a1)
        val a2 = compare(); a2.injectRunner(CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED, a = false, b = false, live = "A", music = MusicState(MusicKind.QUEUED, "Song One", "The Band", 5), canPlay = true)), ComparisonMode.SIGHTED, "Uncorrected", "Harman"); settle()
        screen(a2, a2.shellView.root, 15, "ab-music-paused-queue", tag); done(a2)
        val a3 = compare(); a3.previewHub(fx.matched(), fx.entries); settle()
        a3.runnerFactory = { CompareFixtures.FakeRunner(fx.view(ComparisonMode.SIGHTED), startFails = NoMusicException(ComparisonMusicText.startSomeMusic("Living Room"))) }
        a3.beginComparison(0, 2, ComparisonMode.SIGHTED, 16); settle()
        screen(a3, a3.shellView.root, 16, "ab-music-empty-queue", tag); done(a3)
    }

    /** A session with exactly one applied curve: Uncorrected is listed with it, and the level-match summary has the two. */
    private fun oneCurve(tag: String) {
        val a1 = compare(); a1.previewHub(fx.oneCurveHub(), fx.oneCurve); settle(); screen(a1, a1.shellView.root, 12, "compare-one-curve", tag); done(a1)
        val names = listOf("Uncorrected", "Harman"); val gains = listOf(-2.5, 0.0)
        val rows = names.mapIndexed { i, c -> MatchResultRow(c, DisplayFmt.db(-20.0 - gains[i]), DisplayFmt.db(gains[i]) + if (i == 1) " (reference)" else "", "OK") }
        val info = MatchResultInfo(true, LevelMatch.summaryText(names, gains), "All presets are within 0.2\u00A0dB of each other.\nSave these gains into the presets? Nothing is written until you confirm.", rows, false)
        val a2 = compare(); a2.previewHub(fx.oneCurveHub(), fx.oneCurve); settle()
        dialog(a2, a2.shellView.root, CompareDialogs.matchResult(a2.uiView, info, {}, {})!!, 13, "level-match-summary-one-curve", tag); done(a2)
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private val controllers = HashMap<Activity, org.robolectric.android.controller.ActivityController<*>>()

    private fun compare(): CompareActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), CompareActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            .putExtra("player_id", "up_living").putExtra("name", "Living Room")
        val c = Robolectric.buildActivity(CompareActivity::class.java, i)
        return c.setup().get().also { it.exec = Executor { r -> r.run() }; controllers[it] = c }
    }
    private fun done(a: Activity) { controllers.remove(a)?.let { it.pause().stop().destroy() }; settle() }

    private fun all(tag: String) {
        val a1 = compare(); a1.previewHub(fx.matched(), fx.entries); settle(); screen(a1, a1.shellView.root, 1, "compare-hub-matched", tag); done(a1)
        val a2 = compare(); a2.previewHub(fx.needsRematch(), fx.entries); settle(); screen(a2, a2.shellView.root, 2, "compare-hub-needs-rematch", tag); done(a2)

        val a3 = compare(); a3.previewHub(fx.needsRematch(), fx.entries); settle()
        val d3 = CompareDialogs.matchStart(a3.uiView, MatchStartInfo("Living Room", 3, "35\u00A0%", createsUncorrected = true), {}, {})!!
        dialog(a3, a3.shellView.root, d3, 3, "level-match-start", tag); done(a3)

        val a4 = compare(); a4.showMatchState(MatchProgressState("Living Room", 3, "35\u00A0%", listOf(
            listOf("Uncorrected", "at 0 dB (1 of 2)", "-23.4 dB"), listOf("Uncorrected", "at 0 dB (2 of 2)", "-23.5 dB"), listOf("B&K", "at 0 dB (1 of 2)", "-21.7 dB")), 74, null)); settle()
        screen(a4, a4.shellView.root, 4, "level-match-progress", tag); done(a4)

        val a5 = compare(); a5.previewHub(fx.needsRematch(), fx.entries); settle()
        dialog(a5, a5.shellView.root, CompareDialogs.matchResult(a5.uiView, resultInfo(), {}, {})!!, 5, "level-match-result", tag); done(a5)

        val a6 = compare(); a6.previewAb(AbState("Living Room", "Uncorrected", "Harman", "B", busy = false)); settle()
        screen(a6, a6.shellView.root, 6, "ab", tag); done(a6)

        val a7 = compare(); a7.previewBlind(BlindState(3, 16, 2, true, true, true, true, false)); settle()
        screen(a7, a7.shellView.root, 7, "blind-running", tag); done(a7)

        val a8 = compare(); a8.previewBlind(BlindState(3, 16, 2, true, true, true, true, false)); settle()
        dialog(a8, a8.shellView.root, CompareDialogs.blindStop(a8.uiView, {})!!, 8, "blind-stop-confirm", tag); done(a8)

        val a9 = compare(); a9.previewBlindResult(CompareText.blindResult(fx.outcome(12, 16), "Uncorrected", "Harman")); settle()
        screen(a9, a9.shellView.root, 9, "blind-result-12-of-16", tag); done(a9)
        val a10 = compare(); a10.previewBlindResult(CompareText.blindResult(fx.outcome(9, 16), "Uncorrected", "Harman")); settle()
        screen(a10, a10.shellView.root, 10, "blind-result-9-of-16", tag); done(a10)

        val i = Intent(RuntimeEnvironment.getApplication(), HomeActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val h = Robolectric.buildActivity(HomeActivity::class.java, i).setup().get(); settle()
        SafetyNotice.post(SafetyResult.LEFT_ON_MESSAGE); h.showSafetyNotice(); settle()
        dialog(h, h.shellView.root, h.safetyDialog!!, 11, "safety-banner", tag)
    }

    private fun resultInfo(): MatchResultInfo {
        val gains = listOf(-3.1, -1.8, 0.0)
        val rows = fx.curves.mapIndexed { i, c ->
            MatchResultRow(c, DisplayFmt.db(-20.0 - gains[i]), DisplayFmt.db(gains[i]) + if (i == 2) " (reference)" else "", if (i == 1) "Repeat differed by ${DisplayFmt.db(0.15)}" else "OK")
        }
        return MatchResultInfo(true, LevelMatch.summaryText(fx.curves, gains),
            "All presets are within 0.2\u00A0dB of each other.\nB&K: its two measurements differed by 0.2\u00A0dB; the result may be less exact.\nSave these gains into the presets? Nothing is written until you confirm.", rows, true)
    }

    // ---------------------------------------------------------------- drawing

    private fun file(nn: Int, name: String, tag: String) = File(outDir, "%02d-%s-%s.png".format(nn, name, tag))

    private fun layoutTall(a: Activity, root: View): Pair<Int, Int> {
        val dm = a.resources.displayMetrics
        root.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val h = maxOf(dm.heightPixels, root.measuredHeight)
        root.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        return root.measuredWidth to root.measuredHeight
    }

    private fun screen(a: Activity, root: View, nn: Int, name: String, tag: String) {
        val (w, h) = layoutTall(a, root)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(Pal.of(a).bg); root.draw(it) }
        save(bmp, file(nn, name, tag))
    }

    private fun dialog(a: Activity, root: View, d: AlertDialog, nn: Int, name: String, tag: String) {
        val dm = a.resources.displayMetrics
        root.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dm.heightPixels, MeasureSpec.EXACTLY))
        root.layout(0, 0, dm.widthPixels, dm.heightPixels)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Pal.of(a).bg); root.draw(c); c.drawColor(Color.argb(150, 0, 0, 0))
        settle()   // the show listener (button styling) runs on the looper
        val dv = d.window!!.decorView
        dv.measure(MeasureSpec.makeMeasureSpec((dm.widthPixels * 0.9).toInt(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dm.heightPixels - 96, MeasureSpec.AT_MOST))
        dv.layout(0, 0, dv.measuredWidth, dv.measuredHeight)
        c.save(); c.translate(((dm.widthPixels - dv.measuredWidth) / 2).toFloat(), ((dm.heightPixels - dv.measuredHeight) / 2).toFloat()); dv.draw(c); c.restore()
        save(bmp, file(nn, name, tag))
        d.dismiss()
    }

    private fun save(bmp: Bitmap, f: File) {
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()   // native memory: free it now
        assertTrue(f.length() > 1000)
    }
}
