package app.roomeq.android.ui

import app.roomeq.android.engine.node
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.SettingsActivity
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.AppEq
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.engine.FitChoices
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.FitParams
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedCal
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionEvent
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.engine.StoredFit
import app.roomeq.android.engine.addCurve
import app.roomeq.android.engine.addFit
import app.roomeq.android.engine.addRefinePass
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.displayName
import app.roomeq.android.ma.DspSnapshot
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ui.kit.AdvancedExpander
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.Snackbar
import app.roomeq.android.ui.kit.Tokens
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
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.TimeZone

/**
 * Every redesigned screen and sheet of the EQ tab and the Curve screen, light and dark, at 412 x 915 dp, into
 * build/screenshots-redesign/eq/<light|dark>/NN-name.png (+ a few extra images: "-full" of a tall sheet, the Right side of a pair, the
 * Apply sheet of a few-spots fit). Neutral fixtures: "Speaker A" (up_speaker_a); the session is built from the shared Fake room (3 spots) with
 * three curves (Harman fitted from 3 spots, B&K fitted from 1 spot, Flat not fitted) and, on top, a refine pass of Harman.
 * A kit sheet is a view overlay in the activity's content frame, so each shot draws that frame (screen + scrim + sheet) after a layout.
 *
 * Structural rules asserted while shooting (collected, written to _problems.txt and failed at the END so every PNG is still saved):
 * the tree has no filled button; a sheet's bar has at most one filled button; an Applied footer's "apply" is disabled and "undo" / "eq-undo"
 * exist only with the matching undo entry; the few-spots warning is there and Apply stays enabled; both sides of a pair share one chart range; ...
 * Informational (not failing): 48 dp targets / 12 sp text of the sheets and the screens' bodies, written to _rules.txt.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class EqRedesignShotsTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")

    // ------------------------------------------------------------------------------------------------------------ plumbing

    private val controllers = ArrayList<ActivityController<*>>()
    private val problems = ArrayList<String>()
    private val rules = ArrayList<String>()
    private lateinit var tag: String

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun done() {
        runCatching { ShadowDialog.getLatestDialog()?.dismiss() }
        controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear()
        runCatching { while (AppState.snapshots.pop(A) != null) { } }
    }
    private fun plain(s: CharSequence) = s.toString().replace('\u00A0', ' ').replace('\u202F', ' ')
    private fun texts(v: View) = ShotKit.findAll(v, { it is TextView }).map { plain((it as TextView).text) }
    private fun find(a: Activity, t: String): View? = ShotKit.find(host(a)) { it.tag == t }
    private fun has(a: Activity, t: String) = find(a, t) != null
    private fun expect(ok: Boolean, msg: () -> String) { if (!ok) problems += msg() }

    private fun step(name: String, block: () -> Unit) {
        try { block() } catch (t: Throwable) {
            problems += "STEP $name FAILED: ${t.javaClass.simpleName}: ${t.message}\n    " + t.stackTrace.take(6).joinToString("\n    ")
        } finally { done() }
    }

    /** One part of a step: a failure is recorded and the step goes on with its next part, so the shots after it are still taken. */
    private fun part(name: String, block: () -> Unit) {
        try { block() } catch (t: Throwable) {
            problems += "PART $name FAILED: ${t.javaClass.simpleName}: ${t.message}\n    " + t.stackTrace.take(6).joinToString("\n    ")
        }
    }

    /** Closes every sheet still shown over [a] (a part that failed half way leaves its sheet open). */
    private fun closeSheets(a: Activity) { var n = 0; while (n++ < 6 && BottomSheetView.handleBack(host(a))) { settle() } }

    private fun host(a: Activity): FrameLayout = a.findViewById(android.R.id.content)
    private fun lay(a: Activity) { val dm = a.resources.displayMetrics; ShotKit.layout(host(a), dm.widthPixels, dm.heightPixels) }
    private fun tap(a: Activity, t: String) { lay(a); ShotKit.tagged(host(a), t).performClick(); settle(); lay(a) }

    private fun dir() = File("build/screenshots-redesign/eq/$tag").apply { mkdirs() }

    private fun save(bmp: Bitmap, name: String) {
        val f = File(dir(), "$name.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        expect(f.length() > 1000) { "$name.png is empty" }
    }

    /** The activity's content frame (screen, scrim and sheet / snackbar over it) as the phone shows it. */
    private fun shoot(a: Activity, name: String) {
        settle(); lay(a)
        val dm = a.resources.displayMetrics
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Tokens.of(a).bg); host(a).draw(c)
        save(bmp, name)
    }

    /** A tall sheet laid out at its full height (every row), alone. */
    private fun shootFull(a: Activity, sh: View, name: String) {
        val dm = a.resources.displayMetrics
        sh.measure(MeasureSpec.makeMeasureSpec(dm.widthPixels, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        sh.layout(0, 0, sh.measuredWidth, sh.measuredHeight)
        val bmp = Bitmap.createBitmap(sh.measuredWidth, sh.measuredHeight, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Tokens.of(a).bg); sh.draw(c)
        save(bmp, name)
        lay(a)   // the frame is laid out again as the phone has it
    }

    /** The whole scrolling body of a session screen at its full height (the parts below the fold too: bars, filter table, total boost), alone. */
    private fun screenFull(a: SessionActivity, name: String) {
        lay(a)
        val col = (ShotKit.find(a.shellView.root) { it is android.widget.ScrollView } as android.widget.ScrollView).getChildAt(0)
        col.measure(MeasureSpec.makeMeasureSpec(col.width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        col.layout(0, 0, col.measuredWidth, col.measuredHeight)
        val bmp = Bitmap.createBitmap(col.measuredWidth, col.measuredHeight, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Tokens.of(a).bg); col.draw(c)
        save(bmp, "$name-full")
        lay(a)   // the frame is laid out again as the phone has it
    }

    /** The screen of a shell: shot + the rules of its body and footer. */
    private fun screenShot(a: Activity, shell: Shell, name: String) { shoot(a, name); rulesOf(a, shell.root.getChildAt(2), "$name body"); rulesOf(a, shell.footer, "$name footer") }

    /** A shown kit sheet: shot, the rules, then closed. */
    private fun sheetShot(a: Activity, sh: BottomSheetView, name: String, close: Boolean = true) {
        expect(sh.isShowing) { "$name: the sheet is not showing" }
        shoot(a, name)
        checkSheet(a, name, sh)
        if (close) { sh.dismiss(); settle() }
    }

    private fun filled(v: View) = ShotKit.findAll(v, { it is KitButton && it.kind == KitButton.Kind.FILLED && it.visibility == View.VISIBLE })
    private fun checkSheet(a: Activity, name: String, sh: BottomSheetView) {
        val n = filled(sh.bar).size
        expect(n <= 1) { "$name: the sheet's bar has $n filled buttons (at most one)" }
        // a view in the bar measured as WRAP_CONTENT takes the sheet's free height and hides the body (a blank sheet)
        expect(sh.bar.height in 1 until a.dp(160)) { "$name: the sheet's bar is ${sh.bar.height} px tall (a spacer taking the free height?)" }
        expect(sh.body.childCount == 0 || sh.scroll.height >= a.dp(48)) { "$name: the sheet's body is ${sh.scroll.height} px tall (hidden by the bar?)" }
        rulesOf(a, sh, name)
    }

    /** Text under 12 sp and tappable views under 48 dp (informational: _rules.txt). */
    private fun rulesOf(a: Activity, root: View, name: String) {
        val min = a.spF(12) - 0.01f
        for (v in ShotKit.findAll(root, { true })) {
            if (v is TextView && v.isShown && v.text.isNotEmpty() && v.textSize < min) rules += "$name: '${v.text}' is ${v.textSize} px, under 12 sp"
            val tappable = v.isClickable && v.isShown && v !is CurveView && v.tag != "sheet" && v.tag != "sheet-overlay" && v.height > 0
            if (tappable && v.height < a.dp(48)) rules += "$name: ${v.javaClass.simpleName} '${(v as? TextView)?.text ?: v.tag ?: v.contentDescription}' is ${v.height} px tall, under 48 dp"
        }
    }

    // ------------------------------------------------------------------------------------------------------------ fixtures

    private fun at(h: Int, m: Int, day: Int = 5) = FakeSession.at(h, m, day)

    private fun baseSettings(): SessionSettings = Fake.settings.copy(playerId = A, speakerName = "Speaker A", highPass = HighPass(24, 30.0))
    private fun harman() = baseSettings().copy(target = BuiltInTargets.harman2013(48_000.0))
    private fun bk() = baseSettings().copy(target = BuiltInTargets.BK_1974)
    private fun flat() = baseSettings().copy(target = BuiltInTargets.FLAT)

    private fun blank(id: String): SavedSession {
        val s = SavedSession(id, at(18, 58, 4), at(19, 10, 4), "v0.3.8", 40, A, "Speaker A", "32", MeasureKind.RAW, SessionStatus.ENDED, baseSettings(),
            cal = SavedCal.of(Fake.cal, "calibration.txt"), levelCheck = Fake.level)
        s.positions += Fake.positions
        return s
    }

    /** The fits of the example world, computed once per test: Harman from 3 spots, B&K from 1 spot, and the refine pass of Harman (2 spots). */
    private class Fits(val o1: FitOutcome, val f1: StoredFit, val o2: FitOutcome, val f2: StoredFit, val o3: FitOutcome, val f3: StoredFit)

    private val fits: Fits by lazy {
        val s = blank("eqfits")
        val c1 = s.addCurve(harman(), at(18, 59, 4))
        val p1 = FitParams(c1.settings, listOf(0, 1, 2)); val o1 = Retune.fit(s, p1); val f1 = Retune.toStored("fit-1", at(19, 2, 4), p1, o1); s.addFit(f1, c1.id)
        val c2 = s.addCurve(bk(), at(19, 3, 4))
        val p2 = FitParams(c2.settings, listOf(0)); val o2 = Retune.fit(s, p2); val f2 = Retune.toStored("fit-2", at(19, 4, 4), p2, o2); s.addFit(f2, c2.id)
        val pass = s.addRefinePass(c1.id, at(9, 30), Fake.positions.take(2), appliedBands = o1.bands)
        val p3 = FitParams(c1.settings, listOf(0, 1), pass.id); val o3 = Retune.fit(s, p3); val f3 = Retune.toStored("fit-3", at(9, 36), p3, o3)
        Fits(o1, f1, o2, f2, o3, f3)
    }

    private class World(val s: SavedSession, val out: Map<String, FitOutcome>, val c1: String, val c2: String, val c3: String, val pass: String?) {
        /** What the session calls its Harman curve (the undo entry is named after it). */
        val harmanName: String get() = s.displayName(s.curveOf(c1)!!)
    }

    private val applyAt get() = at(9, 14)
    private val undoTakenAt get() = at(9, 10)

    /**
     * The example session: curve 1 Harman (3 spots), curve 2 B&K (1 spot, so the few-spots warning), curve 3 Flat (not fitted); [pass] adds a refine
     * pass of Harman (with its fit). [applyC1] / [applyPass]: the session's record says that node was applied (the tree's "On the speaker now").
     */
    private fun world(pass: Boolean = false, applyC1: Boolean = false, applyPass: Boolean = false): World {
        val f = fits
        val s = blank("eqshots")
        val c1 = s.addCurve(harman(), at(18, 59, 4)); s.addFit(f.f1, c1.id)
        val c2 = s.addCurve(bk(), at(19, 3, 4)); s.addFit(f.f2, c2.id)
        val c3 = s.addCurve(flat(), at(19, 5, 4))
        val out = HashMap<String, FitOutcome>(); out["fit-1"] = f.o1; out["fit-2"] = f.o2
        var passId: String? = null
        if (pass) {
            val p = s.addRefinePass(c1.id, at(9, 30), Fake.positions.take(2), appliedBands = f.o1.bands); passId = p.id
            s.addFit(f.f3); out["fit-3"] = f.o3
        }
        if (applyC1) s.events += SessionEvent(applyAt, SavedSession.EVENT_APPLY, "fit-1", "applied: ${f.f1.bands.size} bands at filter 1", f.f1.option)
        if (applyPass) s.events += SessionEvent(at(9, 40), SavedSession.EVENT_APPLY, "fit-3", "applied refine fit", SessionMath.OPTION_REFINE)
        return World(s, out, c1.id, c2.id, c3.id, passId)
    }

    /** Harman fitted so that choices give the same filters (the two "fewest filters" limits equal; else all limits at 0), or the last try. */
    private fun mergedWorld(): World {
        val s = blank("eqmerged")
        val h = harman()
        val tries = listOf(h.copy(peakAllowGoalDb = h.peakAllowDb), h.copy(rmsToleranceDb = 0.0, peakAllowDb = 0.0, peakAllowGoalDb = 0.0))
        var st = tries.first(); var o: FitOutcome? = null
        for (t in tries) {
            val x = Retune.fit(s, FitParams(t, listOf(0, 1, 2)))
            st = t; o = x
            if (FitChoices.columns(x).any { it.keys.size > 1 }) break
        }
        val c = s.addCurve(st, at(18, 59, 4))
        val p = FitParams(st, listOf(0, 1, 2))
        s.addFit(Retune.toStored("fit-1", at(19, 2, 4), p, o!!), c.id)
        return World(s, mapOf("fit-1" to o), c.id, c.id, c.id, null)
    }

    /** An Individual pair (Left and Right fitted, each with its own level and bass mode), Harman. */
    private fun stereoWorld(): World {
        val s = SavedSession("eqstereo", at(9, 4), at(9, 30), "v0.3.8", 22, A, "Speaker A", "40", MeasureKind.RAW, SessionStatus.ENDED, baseSettings(),
            cal = SavedCal.of(Fake.cal, "calibration.txt"), levelCheck = Fake.level)
        s.channelMode = ChannelMode.INDIVIDUAL; s.outputChannels = "stereo"; s.speakerLayout = SpeakerLayout.TWO_SIDES
        s.positions += FakeSession.stereoPositions
        for (sd in Side.entries) s.positionsOf(sd).firstNotNullOfOrNull { p -> p.compression?.let { CompressionCheck(it, p.quietSweep, p.repeatSweep) } }?.let { s.compressionBySide[sd] = it }
        val st = harman()
        val c = s.addCurve(st, at(9, 10))
        val so = Retune.fitSides(s, FitParams(st, s.positions.indices.toList()))
        s.addFit(Retune.toStoredStereo("fit-1", at(9, 12), so), c.id)
        return World(s, mapOf("fit-1" to so.left, "fit-1" + SessionActivity.RIGHT to so.right), c.id, c.id, c.id, null)
    }

    private enum class Speaker { UNREAD, NOT_APPLIED, APPLIED }

    /**
     * A real SessionActivity in preview mode (nothing reaches Music Assistant) on [w]. [speaker]: what the speaker has, as the Apply state reads it;
     * [undoLabel]: the speaker's last undo entry (its label), planted before the screen binds.
     */
    private fun open(w: World, speaker: Speaker = Speaker.NOT_APPLIED, undoLabel: String? = null): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("id", w.s.id)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        val a = c.setup().get()
        while (AppState.snapshots.pop(A) != null) { /* none left over */ }
        if (undoLabel != null) AppState.snapshots.push(DspSnapshot(A, undoLabel, undoTakenAt, Fake.dsp()))
        when (speaker) {
            Speaker.UNREAD -> {}
            Speaker.NOT_APPLIED -> a.previewApplied = { _, _, want -> FakeSession.notApplied(AppEq(FakeSession.older(want.bands)), want) }
            Speaker.APPLIED -> a.previewApplied = { id, key, want ->
                // only the node's own chosen choice is on the speaker; any other choice of it is not (one Applied badge)
                val ses = a.sessionRecord
                val on = ses?.let { s -> app.roomeq.android.engine.SessionMath.normaliseOption(s.chosenOptionOf(id) ?: key) }
                if (on == null || app.roomeq.android.engine.SessionMath.normaliseOption(key) == on) FakeSession.applied(want, applyAt)
                else FakeSession.notApplied(AppEq(FakeSession.older(want.bands)), want)
            }
        }
        a.previewSaved(w.s, w.out); settle()
        a.showScreen("eq"); settle()
        return a
    }

    private fun undoLabelOf(w: World) = "apply ${w.harmanName} (saved session)"

    private fun openCurve(a: SessionActivity, id: String) { a.curvesScreen.openNode(id); settle(); lay(a) }

    // ------------------------------------------------------------------------------------------------------------ the shots

    private fun shots(t: String) {
        tag = t
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        dir().listFiles()?.forEach { if (it.name.endsWith(".png") || it.name.startsWith("_")) it.delete() }
        problems.clear(); rules.clear()

        // ---- 01, 04: the tree with nothing applied; the Add a curve sheet
        step("01 04 tree, add curve") {
            val w = world()
            val a = open(w)
            a.curvesScreen.showTree(); settle(); lay(a)
            screenShot(a, a.shellView, "01-tree-none")
            expect(filled(host(a)).isEmpty()) { "01: the tree has a filled button: ${filled(host(a)).map { (it as KitButton).text }}" }
            expect(has(a, "root") && has(a, "add-curve") && has(a, "compare")) { "01: root / add-curve / compare missing" }
            expect(!has(a, "eq-on-speaker") && !has(a, "eq-undo")) { "01: a card says something is on the speaker with nothing applied" }
            expect(find(a, "compare")?.isEnabled == true) { "01: Compare curves is missing or disabled with fitted curves" }
            expect(find(a, "add-curve") is KitButton && (find(a, "add-curve") as KitButton).kind == KitButton.Kind.TONAL) { "01: Add a curve is not tonal" }
            expect(has(a, "node-${w.c3}") && texts(find(a, "node-${w.c3}")!!).any { it.contains("Not fitted yet") }) { "01: the unfitted curve is not in the tree as Not fitted yet" }
            part("04") {
                tap(a, "add-curve")
                val sh = a.curvesScreen.sheet!!
                expect(!ShotKit.tagged(sh, "add-curve-confirm").isEnabled) { "04: Add curve is enabled before a target is picked" }
                val pick = BuiltInTargets.NAMES.firstOrNull { it.startsWith("B") } ?: BuiltInTargets.NAMES.first()
                ShotKit.tagged(sh, "opt-$pick").performClick(); settle()
                expect(ShotKit.tagged(sh, "add-curve-confirm").isEnabled) { "04: Add curve stays disabled after a target is picked" }
                sheetShot(a, sh, "04-sheet-add-curve")
            }
        }

        // ---- 02: one curve applied: On the speaker now, with Undo for its own apply
        step("02 tree applied") {
            val w = world(applyC1 = true)
            val a = open(w, undoLabel = undoLabelOf(w))
            a.curvesScreen.showTree(); settle(); lay(a)
            screenShot(a, a.shellView, "02-tree-applied")
            expect(filled(host(a)).isEmpty()) { "02: the tree has a filled button" }
            val card = find(a, "eq-on-speaker")
            expect(card != null) { "02: no 'On the speaker now' card" }
            if (card != null) {
                val tx = texts(card).joinToString(" | ")
                expect(tx.contains("on the speaker now", ignoreCase = true) && tx.contains(w.harmanName) && tx.contains("Applied 9:14 AM")) { "02: the card says: $tx" }
            }
            expect(find(a, "eq-undo").let { it is TextView && plain(it.text) == "Undo" }) { "02: no 'Undo' (eq-undo) with the matching undo entry" }
            expect(find(a, "node-${w.c1}")?.let { texts(it).contains("Applied") } == true) { "02: the applied curve has no Applied badge" }
            // the same session with an undo entry of another apply, or with none: the card stays, Undo goes
            for (label in listOf("apply Another curve (saved session)", "disable ours (raw measurement)", null)) {
                done()
                val b = open(world(applyC1 = true), undoLabel = label)
                b.curvesScreen.showTree(); settle(); lay(b)
                expect(has(b, "eq-on-speaker")) { "02: card missing (undo entry '$label')" }
                expect(!has(b, "eq-undo")) { "02: Undo is offered for an undo entry that is not this curve's apply ('$label')" }
            }
        }

        // ---- 03, 05: a curve with a refine pass applied; the Compare sheet
        step("03 05 tree refine, compare") {
            val w = world(pass = true, applyC1 = true, applyPass = true)
            val a = open(w, undoLabel = undoLabelOf(w))
            a.curvesScreen.showTree(); settle(); lay(a)
            screenShot(a, a.shellView, "03-tree-refine")
            expect(filled(host(a)).isEmpty()) { "03: the tree has a filled button" }
            val pn = find(a, "node-${w.pass}")
            expect(pn != null && texts(pn).any { it == "Refine pass 1" } && texts(pn).any { it.startsWith("with this fit on · ") }) { "03: the refine pass row: ${pn?.let { texts(it) }}" }
            expect(pn != null && texts(pn).contains("Applied")) { "03: the applied pass has no Applied badge" }
            expect(find(a, "eq-undo") != null) { "03: no Undo in the card with the matching undo entry" }
            part("05") {
                tap(a, "compare")
                val sh = a.curvesScreen.sheet!!
                expect(has(a, "compare-chart") && has(a, "compare-row-${w.c1}") && has(a, "compare-row-${w.c2}")) { "05: the compare chart or its rows are missing" }
                sheetShot(a, sh, "05-sheet-compare")
            }
        }

        // ---- the curve screen of a curve that is not on the speaker: 06, 08, 12, 13, 14, 17, 10, 14b, 18 (each a part: one failing part does not lose the shots after it)
        step("06 08 12 13 14 17 10 14b 18 curve screens") {
            val w = world()
            val a = open(w)
            part("06 not fitted yet") {
                openCurve(a, w.c3)
                screenShot(a, a.shellView, "06-curve-unfitted")
                expect(has(a, "not-fitted") && (find(a, "node-pill") as? TextView)?.text?.toString() == "Not fitted yet") { "06: the Not fitted yet card is missing" }
                expect(!has(a, "chart") && !has(a, "seg-0")) { "06: an unfitted curve shows a chart or choices" }
                expect((find(a, "fit-now") as? KitButton)?.let { it.kind == KitButton.Kind.FILLED && plain(it.text) == "Fit this curve" } == true) { "06: no filled 'Fit this curve' in the footer" }
            }
            part("08 two choices") {
                openCurve(a, w.c1)
                screenShot(a, a.shellView, "08-curve-two-choices")
                screenFull(a, "08-curve-two-choices")
                val cols = FitChoices.columns(w.out["fit-1"]!!)
                val segs = ShotKit.findAll(host(a), { (it.tag as? String)?.startsWith("seg-") == true }).map { it.tag as String }
                expect(cols.size >= 2 && segs.size >= 2) { "08: the choices do not differ: ${cols.size} column(s), cards $segs" }
                expect(has(a, "chart") && has(a, "error-bars") && has(a, "filters") && has(a, "total-boost") && has(a, "from-spots")) { "08: a part of the curve screen is missing" }
                expect((find(a, "apply") as? KitButton)?.let { it.kind == KitButton.Kind.FILLED && it.isEnabled && plain(it.text).startsWith("Apply ") && plain(it.text).endsWith(" filters to Speaker A") } == true) { "08: the footer is not an enabled filled 'Apply N filters to Speaker A': ${(find(a, "apply") as? TextView)?.text}" }
                expect(!has(a, "few-spots-warning") && !has(a, "undo")) { "08: a warning or Undo on a 3-spot, not applied curve" }
            }
            part("12 13 fit settings") {
                closeSheets(a)
                openCurve(a, w.c1)
                val form = a.curvesScreen.fitSettingsSheet(w.c1); settle()
                expect(!form.advanced.expanded) { "12: Advanced starts open" }
                sheetShot(a, form.sheet, "12-sheet-fit-settings", close = false)
                form.advanced.expanded = true; settle()
                expect(form.advanced.rows.rowCount == 12) { "13: ${form.advanced.rows.rowCount} Advanced rows on a mono Raw curve (12 expected: 13 with Match side levels)" }
                sheetShot(a, form.sheet, "13-sheet-fit-settings-advanced", close = false)
                shootFull(a, form.sheet, "13-sheet-fit-settings-advanced-full")
                expect(filled(form.sheet.bar).size == 1 && ShotKit.tagged(form.sheet, "fit-again").let { it is KitButton && plain(it.text) == "Fit this curve" }) { "13: the sheet's bar is not Reset + one filled 'Fit this curve'" }
                form.sheet.dismiss(); settle()
            }
            part("14 apply sheet") {
                closeSheets(a)
                openCurve(a, w.c1)
                tap(a, "apply")
                val ap = a.curvesScreen.sheet!!
                expect(ap.tag == "sheet-apply" && has(a, "apply-diff") && has(a, "apply-bands") && has(a, "apply-chain") && has(a, "check-boost")) { "14: the Apply sheet is incomplete" }
                expect(ShotKit.tagged(ap, "apply-confirm").isEnabled && !has(a, "apply-few-spots")) { "14: Apply is disabled, or a few-spots warning shows on a 3-spot curve" }
                sheetShot(a, ap, "14-sheet-apply")
            }
            part("17 refine sheet") {
                closeSheets(a)
                a.curvesScreen.showRefine(w.c1); settle()
                val rf = a.curvesScreen.sheet!!
                expect(rf.tag == "sheet-refine" && (ShotKit.tagged(rf, "start-refine") as KitButton).kind == KitButton.Kind.FILLED) { "17: the Refine sheet has no filled Start refine" }
                sheetShot(a, rf, "17-sheet-refine")
            }
            part("10 14b few spots") {
                closeSheets(a)
                openCurve(a, w.c2)
                screenShot(a, a.shellView, "10-curve-few-spots")
                expect(has(a, "few-spots-warning") && texts(find(a, "few-spots-warning")!!).any { it == "From 1 spot" }) { "10: the few-spots warning is missing" }
                expect(find(a, "apply")?.isEnabled == true) { "10: Apply is missing or disabled on a fit from 1 spot" }
                tap(a, "apply")
                val ap1 = a.curvesScreen.sheet!!
                expect(has(a, "apply-few-spots") && ShotKit.tagged(ap1, "apply-confirm").isEnabled) { "10: the Apply sheet has no few-spots warning, or Apply is blocked" }
                sheetShot(a, ap1, "14b-sheet-apply-few-spots")
            }
            part("18 delete dialog") {
                closeSheets(a)
                // 18 deleting a curve asks with a role dialog (Keep is quiet, Delete is the red outline)
                openCurve(a, w.c2)
                a.curvesScreen.confirmDeleteCurve(w.c2); settle()
                val d = ShadowDialog.getLatestDialog() as? AlertDialog
                expect(d != null && d.isShowing) { "18: no dialog opened" }
                if (d != null) {
                    val keep = d.getButton(AlertDialog.BUTTON_NEGATIVE); val del = d.getButton(AlertDialog.BUTTON_POSITIVE)
                    expect(keep.tag == DialogRole.CANCEL && keep.text.toString() == "Keep") { "18: Keep is ${keep.tag} '${keep.text}'" }
                    expect(del.tag == DialogRole.DESTRUCTIVE && del.text.toString() == "Delete") { "18: Delete is ${del.tag} '${del.text}'" }
                    val dv = d.window!!.decorView
                    expect(texts(dv).any { it == DELETE_CURVE_TITLE } && texts(dv).any { it == DELETE_CURVE_TEXT }) { "18: the dialog says ${texts(dv)}" }
                    shootDialog(a, d, "18-dialog-delete-curve")
                    d.dismiss(); settle()
                }
            }
        }

        // ---- 07: fitting (the activity's own fit run cannot be staged, so the direct rig: plain Activity + Shell + CurvesScreen)
        step("07 fitting") {
            val w = world()
            val act = Robolectric.buildActivity(Activity::class.java).also { controllers += it }.setup().get()
            val ui = Ui(act); val shell = Shell(act, ui)
            shell.header("Speaker A", "Session 6:58 PM", "volume 32 % · high-pass 30 Hz 24 dB · other EQ off")
            shell.onBack {}; shell.backDescription("Back to all curves")
            val screen = CurvesScreen(act, ui, shell)
            screen.bind(CurvesState(w.s, "Speaker A", outcome = { id -> w.s.chosenFit(id)?.let { w.out[it.id] } },
                fitProgressText = "Searching filters: 6 of 10 · 0:21 · about 0:24 left", fittingNodeId = w.c3, fitFraction = 0.46), CurvesActions())
            screen.openNode(w.c3); shell.show(); settle()
            screenShot(act, shell, "07-curve-fitting")
            val bar = find(act, "fit-bar") as? ProgressBar
            expect(bar != null && !bar.isIndeterminate && bar.progress in 459..461) { "07: the progress bar is not at 46 %: ${bar?.progress}" }
            expect(has(act, "fit-progress") && has(act, "best-so-far") && has(act, "cancel-fit") && !has(act, "chart") && !has(act, "apply")) { "07: fitting view parts (progress, use the fit so far, Stop fit; no chart, no Apply)" }
            expect(find(act, "fit-progress")?.let { v -> texts(v).any { it.startsWith("Fitting ") } } == true) { "07: the progress card has no 'Fitting <curve>' title" }
            expect((find(act, "cancel-fit") as? KitButton)?.let { it.kind != KitButton.Kind.FILLED } == true) { "07: Stop fit is missing or filled" }
        }

        // ---- 09: the choices that give the same filters are one card
        step("09 same result") {
            val w = mergedWorld()
            val a = open(w)
            openCurve(a, w.c1)
            screenShot(a, a.shellView, "09-curve-same-result")
            val cols = FitChoices.columns(w.out["fit-1"]!!)
            expect(cols.any { it.keys.size > 1 }) { "09: no merged column in FitChoices.columns (${cols.map { it.keys }}); the fixture does not merge" }
            val titles = ShotKit.findAll(host(a), { (it.tag as? String)?.startsWith("seg-") == true }).map { texts(it).first() }
            expect(titles.any { it.contains("same result") }) { "09: no choice card says 'same result': $titles" }
            expect(titles.size == cols.size) { "09: ${titles.size} choice cards for ${cols.size} columns" }
        }

        // ---- 11: an Individual pair: Left and Right chips, one chart range for both
        step("11 stereo") {
            val w = stereoWorld()
            val a = open(w, Speaker.UNREAD)
            openCurve(a, w.c1)
            expect(has(a, "chip-0") && has(a, "chip-1")) { "11: no Left / Right chips" }
            expect(texts(find(a, "chip-0")!!).first().startsWith("Left") && texts(find(a, "chip-1")!!).first().startsWith("Right")) { "11: chips say ${texts(find(a, "chip-0")!!)} / ${texts(find(a, "chip-1")!!)}" }
            val left = (find(a, "chart") as? CurveView)?.yRange
            screenShot(a, a.shellView, "11-curve-stereo")
            screenFull(a, "11-curve-stereo")
            // the chips are not a legend here (the chart shows one side in the usual colours): no colour swatch on either
            expect((0..1).all { (find(a, "chip-$it") as TextView).compoundDrawablesRelative[0] !is ChipSwatch }) { "11: a side chip has a colour swatch" }
            expect((find(a, "chart") as? CurveView)?.series?.all { it.name.startsWith("Left: ") } == true) { "11: Left chart series: ${(find(a, "chart") as? CurveView)?.series?.map { it.name }}" }
            tap(a, "chip-1")
            val right = (find(a, "chart") as? CurveView)?.yRange
            screenShot(a, a.shellView, "11-curve-stereo-right")
            expect(left != null && left == right) { "11: Left $left and Right $right do not share one range" }
            expect((find(a, "chart") as? CurveView)?.series?.all { it.name.startsWith("Right: ") } == true) { "11: Right chart series: ${(find(a, "chart") as? CurveView)?.series?.map { it.name }}" }
            expect((find(a, "apply") as? TextView)?.let { plain(it.text).matches(Regex("Apply \\d+ \\+ \\d+ filters to Speaker A")) } == true) { "11: footer says ${(find(a, "apply") as? TextView)?.text}" }
        }

        // ---- 15, 16: applied: Applied · time + Undo (only for this curve's own apply), the snackbar, the Undo sheet
        step("15 16 applied, snackbar, undo sheet") {
            val w = world(applyC1 = true)
            val a = open(w, Speaker.APPLIED, undoLabelOf(w))
            openCurve(a, w.c1)
            val ap = find(a, "apply") as KitButton
            expect(!ap.isEnabled && plain(ap.text) == "Applied · 9:14 AM") { "15: the footer is '${ap.text}' enabled=${ap.isEnabled}" }
            expect((find(a, "undo") as? TextView)?.let { plain(it.text) == "Undo" && it.isEnabled } == true) { "15: no enabled 'Undo' beside Applied with the matching undo entry" }
            expect(has(a, "badge-applied")) { "15: the applied choice has no Applied badge" }
            // Undo opens a sheet that says what it restores; nothing is undone by the tap
            part("16 undo sheet") {
                tap(a, "undo")
                val us = a.curvesScreen.sheet!!
                expect(us.tag == "sheet-undo" && has(a, "undo-restores") && has(a, "undo-confirm") && has(a, "undo-cancel")) { "16: the Undo sheet is incomplete" }
                expect(texts(us).any { it.startsWith("Puts back what was on Speaker A before 9:10 AM") }) { "16: the Undo sheet says ${texts(us).take(3)}" }
                sheetShot(a, us, "16-sheet-undo")
            }
            closeSheets(a)
            // the snackbar over the bottom bar
            a.curvesScreen.appliedSnack(); settle(); lay(a)
            val sn = find(a, "snackbar")
            expect(sn is Snackbar && texts(sn).contains("Applied to Speaker A and read back")) { "15: no snackbar 'Applied to Speaker A and read back'" }
            screenShot(a, a.shellView, "15-curve-applied-snackbar")
            // the same applied curve without the matching undo entry: Applied takes the row, no Undo
            for (label in listOf("apply Another curve (saved session)", "switch other EQ back on", null)) {
                done()
                val b = open(world(applyC1 = true), Speaker.APPLIED, label)
                openCurve(b, w.c1)
                val bp = find(b, "apply") as KitButton
                expect(!bp.isEnabled && plain(bp.text).startsWith("Applied")) { "15: the footer is '${bp.text}' enabled=${bp.isEnabled} (undo entry '$label')" }
                expect(!has(b, "undo")) { "15: Undo is offered for an undo entry that is not this curve's apply ('$label')" }
            }
        }

        // ---- 19, 20: Settings > New curves start with
        step("19 20 settings defaults") {
            val i = Intent(RuntimeEnvironment.getApplication(), SettingsActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
            val c = Robolectric.buildActivity(SettingsActivity::class.java, i); controllers += c
            val s = c.setup().get().also { it.nowMs = { at(9, 41) } }; settle()
            part("19 fit defaults") {
                tap(s, "row-fit-defaults")
                val fd = ShotKit.tagged(host(s), "sheet-fit-settings") as BottomSheetView
                expect(texts(fd).contains("Fit defaults") && has(s, "defaults-save") && !has(s, "fit-again") && plain((find(s, "defaults-save") as TextView).text) == "Save") { "19: the sheet is not 'Fit defaults' with Save: ${texts(fd).take(2)}" }
                sheetShot(s, fd, "19-settings-fit-defaults", close = false)
                val adv = ShotKit.find(fd) { it is AdvancedExpander } as AdvancedExpander
                adv.expanded = true; settle()
                expect(adv.rows.rowCount == 13) { "19: ${adv.rows.rowCount} Advanced rows in the defaults sheet (13 expected)" }
                shootFull(s, fd, "19-settings-fit-defaults-advanced-full")
                checkSheet(s, "19-settings-fit-defaults-advanced", fd)
                fd.dismiss(); settle()
            }
            part("20 distortion limits") {
                closeSheets(s)
                tap(s, "row-distortion-limits")
                val dd = ShotKit.tagged(host(s), "sheet-distortion-defaults") as BottomSheetView
                expect(has(s, "dist-0") && has(s, "dist-1") && has(s, "dist-2") && has(s, "dist-save") && has(s, "dist-reset")) { "20: the distortion sheet is incomplete" }
                sheetShot(s, dd, "20-settings-distortion-defaults")
            }
        }

        val shots = dir().list { _, n -> n.endsWith(".png") }!!.sorted()
        expect(shots.size >= 22) { "only ${shots.size} PNGs were saved: $shots" }
        File(dir(), "_rules.txt").writeText("Informational: text under 12 sp / tappable views under 48 dp in the sheets and screen bodies (${rules.size}).\n" + rules.distinct().joinToString("\n"))
        File(dir(), "_problems.txt").writeText(problems.joinToString("\n"))
        assertTrue("${problems.size} problem(s) in the $tag EQ shots (see ${dir().path}/_problems.txt):\n" + problems.joinToString("\n"), problems.isEmpty())
    }

    /** The dialog's window as the phone shows it: the screen, a scrim, the dialog in the middle (90 % of the width, as DialogRolesGalleryTest). */
    private fun shootDialog(a: Activity, d: AlertDialog, name: String) {
        settle(); lay(a)
        val dm = a.resources.displayMetrics
        val dv = d.window!!.decorView
        dv.measure(MeasureSpec.makeMeasureSpec((dm.widthPixels * 0.9).toInt(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec((dm.heightPixels * 0.9).toInt(), MeasureSpec.AT_MOST))
        dv.layout(0, 0, dv.measuredWidth, dv.measuredHeight)
        val bmp = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Tokens.of(a).bg); host(a).draw(c); c.drawColor(Color.argb(150, 0, 0, 0))
        c.translate(((dm.widthPixels - dv.measuredWidth) / 2).toFloat(), ((dm.heightPixels - dv.measuredHeight) / 2).toFloat()); dv.draw(c)
        save(bmp, name)
    }

    private companion object {
        const val A = "up_speaker_a"
    }
}

/** The choice a node of this session has chosen (its node's, else its fit's), for the Applied fixture. */
private fun app.roomeq.android.engine.SavedSession.chosenOptionOf(id: String): String? = node(id)?.chosenOption ?: chosenFit(id)?.option
