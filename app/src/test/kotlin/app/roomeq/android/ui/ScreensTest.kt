package app.roomeq.android.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.SettingsActivity
import app.roomeq.android.SpeakerActivity
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.AppEq
import app.roomeq.android.engine.ApplyChange
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionEvent
import app.roomeq.android.engine.SideCheck
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import app.roomeq.android.engine.addCurve
import app.roomeq.android.engine.addFit
import app.roomeq.android.engine.addRefinePass
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.FitParams
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curve
import app.roomeq.android.engine.eqOf
import app.roomeq.android.engine.syncTree
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OurFingerprint
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.TreeNode
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

/**
 * Every new or changed screen and sheet at phone size (412 x 915 dp, 420 dpi), light and dark, into
 * build/screenshots-0.2.9/<light|dark>/v031-*.png, plus a contact sheet per theme (built one image at a time). Fixtures are neutral
 * ("Living Room", "Speaker 2"); nothing reaches Music Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ScreensTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    private val controllers = ArrayList<ActivityController<*>>()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun done() { controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear() }
    private fun lay(root: View) { val dm = RuntimeEnvironment.getApplication().resources.displayMetrics; ShotKit.layout(root, dm.widthPixels, dm.heightPixels) }
    /** Taps the view tagged [tag]; a tree node of the EQ tab is tagged on the TreeNode, its tap listener is on the card inside it. */
    private fun tap(root: View, tag: String) { lay(root); val v = ShotKit.tagged(root, tag); (if (v is TreeNode) v.card else v).performClick(); settle() }
    private fun latestSheet(): View { settle(); return ShotKit.find(ShadowDialog.getLatestDialog().window!!.decorView) { (it.tag as? String)?.startsWith("sheet") == true }!! }
    private fun closeDialog() { ShadowDialog.getLatestDialog()?.dismiss(); settle() }
    private fun latestAlert(): AlertDialog { settle(); return ShadowDialog.getLatestDialog() as AlertDialog }
    private lateinit var tag: String

    private fun screen(a: Activity, shell: Shell, name: String, full: Boolean = false) { shell.show(); ShotKit.screen(a, shell, "v031-$name", tag); if (full) ShotKit.full(a, shell, "v031-$name", tag) }
    /** A sheet that is still a dialog (the ⋯ menus, the speaker and Settings sheets). */
    private fun sheet(a: Activity, shell: Shell, name: String) { ShotKit.sheetView(a, shell, latestSheet(), "v031-$name", tag); closeDialog() }
    /** The kit bottom sheet shown now over the activity's content frame (a view, not a dialog; the topmost one when an editor is open over another): drawn over the dimmed screen, then closed. */
    private fun kitSheet(a: Activity, shell: Shell, name: String) {
        settle()
        val host = a.findViewById<FrameLayout>(android.R.id.content)
        val sh = ShotKit.findAll(host, { it is BottomSheetView }).last() as BottomSheetView
        ShotKit.sheetView(a, shell, sh, "v031-$name", tag); sh.dismiss(); settle()
    }
    /** A confirmation dialog (an AlertDialog, not a sheet) drawn over the dimmed screen at the bottom, like a sheet. */
    private fun dialogShot(a: Activity, shell: Shell, d: AlertDialog?, name: String) { settle(); ShotKit.sheetView(a, shell, d!!.window!!.decorView, "v031-$name", tag); closeDialog() }

    private fun home(): HomeActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), HomeActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val c = Robolectric.buildActivity(HomeActivity::class.java, i); controllers += c
        return c.setup().get().also { it.nowMs = { FakeSession.NOW }; settle() }
    }
    private fun speaker(): SpeakerActivity {
        val i = SpeakerActivity.intent(RuntimeEnvironment.getApplication(), FakeSession.NEUTRAL_ID, FakeSession.NEUTRAL_NAME).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val c = Robolectric.buildActivity(SpeakerActivity::class.java, i); controllers += c
        return c.setup().get().also { it.nowMs = { FakeSession.NOW }; settle() }
    }
    private fun settings(): SettingsActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SettingsActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val c = Robolectric.buildActivity(SettingsActivity::class.java, i); controllers += c
        return c.setup().get().also { it.nowMs = { FakeSession.NOW }; settle() }
    }
    private fun live(name: String = "Living Room"): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "up_living").putExtra("name", name)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { settle() }
    }
    private fun saved(s: SavedSession, out: Map<String, FitOutcome>): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("id", s.id)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { it.previewSaved(s, out); settle() }
    }

    private fun shots(t: String) {
        tag = t
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        ShotKit.dir(tag).listFiles()?.filter { it.name.startsWith("v031-") }?.forEach { it.delete() }
        mainScreen(); curves(); stereo(); sheets()
    }

    // ------------------------------------------------------------------ main screen

    private fun mainScreen() {
        // the speakers list: no sheets of its own any more (they moved to the speaker page and to Settings)
        run {
            val h = home()
            val dsp = Fake.dsp()
            AppState.lastPlayer = FakeSession.NEUTRAL_ID to FakeSession.NEUTRAL_NAME
            AppState.fingerprints.put(OurFingerprint("up_living", 0, DspEditor.hashOf(dsp["filters"]!!.jsonArray[0].jsonObject)))
            AppState.snapshots.push(app.roomeq.android.ma.DspSnapshot("up_living", "apply Harman (raw)", FakeSession.at(9, 14), dsp))
            AppState.maUrl = "https://music-assistant.local:8095"; AppState.stimulusBase = "https://music-assistant.local/room-eq/"
            h.showPlayers("2.10.15", FakeSession.players())
            h.previewSessions(FakeSession.summaries()); settle()
            screen(h, h.shellView, "01-home")
            done()
        }
        run {
            val h = home()
            AppState.maUrl = "https://music-assistant.local:8095"
            h.previewSessions(emptyList()); screen(h, h.shellView, "08-home-first-run")
            h.previewConnectError(); screen(h, h.shellView, "09-home-reconnect")
            done()
        }
        // one speaker's page, and the sheets that were on the old start screen: the speaker's DSP, the session menu, the delete question
        run {
            val dsp = Fake.dsp()
            AppState.fingerprints.put(OurFingerprint(FakeSession.NEUTRAL_ID, 0, DspEditor.hashOf(dsp["filters"]!!.jsonArray[0].jsonObject)))
            AppState.snapshots.push(app.roomeq.android.ma.DspSnapshot(FakeSession.NEUTRAL_ID, "apply Harman (raw)", FakeSession.at(9, 14), dsp))
            val sp = speaker()
            sp.previewSessions(FakeSession.summariesOf()); sp.previewDsp(dsp); settle()
            screen(sp, sp.shellView, "53-speaker-page", full = true)
            sp.speakerMenu(); sheet(sp, sp.shellView, "54-speaker-menu")
            sp.speakerTypeSheet(); sheet(sp, sp.shellView, "55-speaker-type")
            sp.dspSheet(); sheet(sp, sp.shellView, "03-speaker-dsp")
            sp.sessionMenu(FakeSession.summariesOf()[1]); sheet(sp, sp.shellView, "06-speaker-session-menu")
            dialogShot(sp, sp.shellView, sp.askDelete(FakeSession.summariesOf()[1]), "07-speaker-delete-session")
            done()
            while (AppState.snapshots.pop(FakeSession.NEUTRAL_ID) != null) { }
            AppState.fingerprints.remove(FakeSession.NEUTRAL_ID)
        }
        // Settings, and the sheets that were on the old start screen: Music Assistant, test sounds, diagnostics
        run {
            AppState.maUrl = "https://music-assistant.local:8095"; AppState.stimulusBase = "https://music-assistant.local/room-eq/"
            val st = settings()
            st.previewSounds("All 3 test sounds are on this phone and play correctly", FakeSession.at(9, 38))
            screen(st, st.shellView, "56-settings", full = true)
            st.maSheet(); sheet(st, st.shellView, "02-settings-music-assistant")
            st.soundsSheet(); sheet(st, st.shellView, "04-settings-test-sounds")
            st.diagnosticsSheet(); sheet(st, st.shellView, "05-settings-diagnostics")
            dialogShot(st, st.shellView, st.askForgetToken(), "57-settings-forget-token")
            done()
        }
    }

    // ------------------------------------------------------------------ curves (mono session)

    /** Fake.savedSession plus a second Harman curve with boost 5 dB (name suffix), a refine pass, and B&K not fitted yet. */
    private fun monoWorld(): Pair<SavedSession, Map<String, FitOutcome>> {
        val (s, out) = Fake.savedSession()
        s.syncTree()
        val h5 = s.settings.copy(target = BuiltInTargets.harman2013(48_000.0), flatnessDb = 2.0, maxBoostDb = 5.0)
        val c = s.addCurve(h5, FakeSession.at(19, 8, 3))
        val p = FitParams(h5, listOf(0, 1))
        val o = Retune.fit(s, p); s.addFit(Retune.toStored("fit-3", FakeSession.at(19, 9, 3), p, o), c.id)
        val out2 = HashMap(out); out2["fit-3"] = o
        s.curve("curve-2")?.let { h3 -> s.curve("curve-2")!!.settings = h3.settings.copy(maxBoostDb = 3.0) }
        s.addRefinePass("curve-2", FakeSession.at(19, 30, 3), Fake.positions.take(2), appliedBands = out["fit-2"]!!.bands)
        s.addCurve(s.settings.copy(target = BuiltInTargets.BK_1974), FakeSession.at(19, 35, 3))
        return s to out2
    }

    private fun curves() {
        val (s, out) = monoWorld()
        val a = saved(s, out)
        val applyAt = FakeSession.at(19, 14, 3)
        s.events += SessionEvent(applyAt, SavedSession.EVENT_APPLY, "fit-2", "applied Harman: 7 filters", s.chosenFit("curve-2")?.option)
        var mode = "applied"
        a.previewApplied = { id, key, want ->
            when {
                id != "curve-2" -> null
                mode == "applied" -> FakeSession.applied(want, applyAt)
                else -> FakeSession.notApplied(AppEq(FakeSession.older(want.bands)), want)
            }
        }
        a.showScreen("eq"); screen(a, a.shellView, "10-curves-tree")
        tap(a.shellView.root, "header-menu"); sheet(a, a.shellView, "11-session-menu")
        tap(a.shellView.root, "node-curve-2"); screen(a, a.shellView, "12-curve-applied", full = true)
        mode = "changed"; a.showScreen("eq"); screen(a, a.shellView, "13-curve-not-applied")
        tap(a.shellView.root, "apply"); kitSheet(a, a.shellView, "14-apply-sheet")
        a.curvesScreen.showRefine("curve-2"); kitSheet(a, a.shellView, "15-refine-sheet")   // Refine is the ⋯ menu's item now
        tap(a.shellView.root, "header-menu"); sheet(a, a.shellView, "16-curve-menu")
        a.curvesScreen.present(a.curvesScreen.renameSheet("curve-2")); kitSheet(a, a.shellView, "17-rename")
        a.curvesScreen.confirmDeleteCurve("curve-2"); dialogShot(a, a.shellView, latestAlert(), "18-delete-curve-on-speaker")
        a.curvesScreen.confirmDeletePasses("curve-2"); dialogShot(a, a.shellView, latestAlert(), "19-delete-curve-and-passes")
        a.curvesScreen.confirmDeleteCurve("curve-1"); dialogShot(a, a.shellView, latestAlert(), "20-delete-curve")
        a.curvesScreen.showTree(); tap(a.shellView.root, "node-curve-2-pass-1"); tap(a.shellView.root, "header-menu"); sheet(a, a.shellView, "21-pass-menu")
        a.curvesScreen.confirmDeletePass("curve-2-pass-1"); dialogShot(a, a.shellView, latestAlert(), "22-delete-pass")
        screen(a, a.shellView, "23-pass-unfitted", full = true)
        a.curvesScreen.showTree(); tap(a.shellView.root, "node-curve-4"); screen(a, a.shellView, "24-curve-unfitted-settings", full = true)
        tap(a.shellView.root, "fit-settings"); kitSheet(a, a.shellView, "24b-fit-settings-sheet")   // the settings of an unfitted curve live in this sheet
        a.curvesScreen.showTree(); a.curvesScreen.showAddCurve(); kitSheet(a, a.shellView, "25-add-curve")
        a.curvesScreen.showTree(); tap(a.shellView.root, "compare"); kitSheet(a, a.shellView, "27-compare")
        a.curvesScreen.showUndo(); kitSheet(a, a.shellView, "28-undo-sheet")
        done()
        // fitting with progress and time left (the screen's own state)
        val (s2, out2) = monoWorld()
        val b = saved(s2, out2)
        val rig = b.curvesScreen
        rig.bind(CurvesState(s2, "Living Room", outcome = { id -> s2.chosenFit(id)?.let { out2[it.id] } }, fitProgressText = "Searching filters: 6 of 10 · 0:21 · about 0:24 left",
            fittingNodeId = "curve-4", fitFraction = 0.46, fitRangeHz = 20.0 to 20_000.0), CurvesActions())
        rig.openNode("curve-4"); screen(b, b.shellView, "26-fit-progress")
        done()
    }

    // ------------------------------------------------------------------ stereo (Individual)

    private fun stereo() {
        // the Measure tab before the first spot ("Before you measure"): stereo speaker, not answered yet
        run {
            AppState.speakerLayouts.put("up_living", SpeakerLayout.ONE); AppState.prefs.edit().remove("speaker_layout.up_living").commit()
            val a = live(); a.previewVolume(40.0); a.previewMic(true, Fake.cal, "calibration.txt", Fake.level)
            a.previewChannels("stereo")
            screen(a, a.shellView, "30-measure-stereo-choose")
            a.measureTab.layoutSheet(); sheet(a, a.shellView, "31-sheet-speaker-type")
            AppState.speakerLayouts.put("up_living", SpeakerLayout.TWO_SIDES); a.previewChannels("stereo")
            a.measureTab.sweepsSheet(); sheet(a, a.shellView, "32-sheet-sweeps")
            a.previewChannels("stereo", ChannelMode.INDIVIDUAL)
            a.previewRatePick = app.roomeq.android.ma.RatePick(44_100, true, "Music Assistant lists 44.1 kHz and 48 kHz and does not say which one the speaker uses", 44_100, listOf(44_100, 48_000), emptyList(),
                app.roomeq.android.ma.PlayerRates(listOf(app.roomeq.android.ma.RateBits(44_100, 16), app.roomeq.android.ma.RateBits(48_000, 16)), app.roomeq.android.ma.RatesSource.SAMPLE_RATES_SETTING))
            a.render(); screen(a, a.shellView, "33-measure-individual-rate-confirm", full = true)
            a.measureTab.rateSheet(); sheet(a, a.shellView, "34-sheet-rate-confirm")
            a.showScreen("measure"); screen(a, a.shellView, "35-measure-waits-for-rate")
            done()
            val m = live(); m.previewMic(true, Fake.cal, "calibration.txt", Fake.level); m.previewChannels("mono"); screen(m, m.shellView, "36-measure-mono-checklist")
            done()
        }
        // a measured Individual session (live: the side check after the first spot)
        run {
            val (s, out) = FakeSession.stereoSession(withFit = false)
            val first = SavedSession(s.id, s.createdAtMs, s.updatedAtMs, s.appVersion, s.appVersionCode, s.playerId, s.speakerName, s.volumeText, s.kind, s.status, s.settings, cal = s.cal, levelCheck = s.levelCheck)
            first.channelMode = ChannelMode.INDIVIDUAL; first.outputChannels = "stereo"; first.speakerLayout = SpeakerLayout.TWO_SIDES
            first.positions += s.positions.take(2); first.compressionBySide.putAll(s.compressionBySide)
            first.sideCheck = SideCheck(SideCheck.Kind.SAME, null, -0.3, 0.6, 1.0, 200.0, 5_000.0)
            val a = live(); a.previewMic(true, Fake.cal, "calibration.txt", Fake.level); a.previewSession(first, out)
            a.showScreen("measure"); screen(a, a.shellView, "37-measure-side-check-same")
            first.sideCheck = SideCheck(SideCheck.Kind.SILENT_SIDE, app.roomeq.android.engine.Side.R, -31.0, 2.0, 1.0, 200.0, 5_000.0)
            a.render(); screen(a, a.shellView, "38-measure-side-check-silent")
            a.previewSession(s, out); a.showScreen("measure"); screen(a, a.shellView, "39-measure-individual")
            screen(a, a.shellView, "40-measure-measured-with-individual", full = true)
            a.sessionDetails(); sheet(a, a.shellView, "40b-sheet-session-details")
            // the step sheet of a right-side block, with a capture gap redone
            val plan = StepPlan("Spot 2", MeasureMode.SWEEP_SPOTS, MeasureKind.RAW, 3, 45.0, firstSpot = false, prepares = false, title = "Spot 2 · Right")
            val m = StepChecklist(plan); var tt = 1_800_000_000_000L
            m.speakerChecked("40\u00A0%")
            for (msg in listOf("Spot 2: right side (the other side is silent)", "Spot 2: sweep 1 of 3", "Discarding this capture: the microphone lost some samples", "Spot 2: sweep 1 of 3", "Spot 2: sweep 2 of 3")) { tt += 900; m.onProgress(msg, tt) }
            ShotKit.sheetView(a, a.shellView, a.previewSteps(m, "Hold the mic still").root, "v031-41-steps-right-redo", tag)
            done()
        }
        // Results and Curves of a saved Individual session
        run {
            val (s, out) = FakeSession.stereoSession()
            val a = saved(s, out)
            a.showScreen("results"); a.resultsSide = 0; a.render(); screen(a, a.shellView, "42-results-left")
            a.resultsScreen.tab = 1; a.render(); screen(a, a.shellView, "43-results-left-quality", full = true)
            a.resultsScreen.tab = 0; a.resultsSide = 1; a.render(); screen(a, a.shellView, "44-results-right")
            a.resultsSide = 2; a.render(); screen(a, a.shellView, "45-results-both")
            a.resultsSide = 0
            val want = s.eqOf("curve-1")!!
            var applied = false
            a.previewApplied = { id, _, w -> if (id != "curve-1") null else if (applied) FakeSession.applied(w, FakeSession.at(9, 16)) else FakeSession.notApplied(AppEq(FakeSession.older(w.bands), FakeSession.older(w.right!!), emptyMap()), w,
                listOf(ApplyChange(ApplyChange.Kind.HIGH_PASS, null, "High-pass: none \u2192 24 dB/oct Butterworth at 30 Hz (as measured).")))
            }
            a.showScreen("eq"); screen(a, a.shellView, "46-curves-tree-individual")
            tap(a.shellView.root, "node-curve-1"); screen(a, a.shellView, "47-curve-left-fit", full = true)
            a.curvesScreen.side = app.roomeq.android.engine.Side.R; a.showScreen("eq"); screen(a, a.shellView, "48-curve-right-fit")
            tap(a.shellView.root, "apply"); kitSheet(a, a.shellView, "49-apply-sheet-per-side")   // the Apply sheet is a kit sheet now, not a dialog
            applied = true; a.showScreen("eq"); screen(a, a.shellView, "50-curve-individual-applied")
            a.curvesScreen.showTree(); tap(a.shellView.root, "node-curve-2"); screen(a, a.shellView, "51-curve-unfitted-individual", full = true)
            check(want.stereo)
            done()
        }
        // Results of a Combined session (the note)
        run {
            val (s, out) = Fake.savedSession()
            s.channelMode = ChannelMode.COMBINED; s.outputChannels = "stereo"; s.speakerLayout = SpeakerLayout.ONE
            val a = saved(s, out); a.showScreen("results"); a.resultsScreen.tab = 1; a.render(); screen(a, a.shellView, "52-results-combined-note")
            done()
        }
    }

    // ------------------------------------------------------------------ contact sheet

    /** All v031 phone screens of this theme on one sheet, 4 across at a third of their size, decoded one at a time. */
    private fun sheets() {
        val files = ShotKit.dir(tag).listFiles()!!.filter { it.name.startsWith("v031-") && !it.name.endsWith("-full.png") }.sortedBy { it.name }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(files[0].path, it) }
        val w = bounds.outWidth / 3; val h = bounds.outHeight / 3; val gap = 24; val label = 48; val cols = 4; val rows = (files.size + cols - 1) / cols
        val sheet = Bitmap.createBitmap(cols * (w + gap) + gap, rows * (h + gap + label) + gap, Bitmap.Config.ARGB_8888)
        val c = Canvas(sheet); c.drawColor(if (tag == "dark") Color.rgb(40, 40, 40) else Color.rgb(200, 200, 200))
        val p = Paint().apply { isAntiAlias = true; textSize = 26f; color = if (tag == "dark") Color.WHITE else Color.BLACK; isFilterBitmap = true }
        files.forEachIndexed { i, f ->
            val b = BitmapFactory.decodeFile(f.path)
            val x = gap + (i % cols) * (w + gap); val y = gap + (i / cols) * (h + gap + label)
            c.drawText(f.name.removePrefix("v031-").removeSuffix(".png"), x.toFloat(), (y + 34).toFloat(), p)
            c.drawBitmap(b, null, Rect(x, y + label, x + w, y + label + h), p)
            b.recycle()
        }
        File(ShotKit.dir(tag), "../v031-contact-sheet-$tag.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
        sheet.recycle()
    }
}
