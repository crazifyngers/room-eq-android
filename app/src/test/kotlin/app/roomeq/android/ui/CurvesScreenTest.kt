package app.roomeq.android.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import app.roomeq.android.core.target.BuiltInTargets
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
import app.roomeq.android.engine.addCurve
import app.roomeq.android.engine.addFit
import app.roomeq.android.engine.addRefinePass
import app.roomeq.android.engine.appliedNodeId
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curve
import app.roomeq.android.engine.eqOf
import app.roomeq.android.engine.syncTree
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.TreeNode
import app.roomeq.android.ui.kit.ValueRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * The Curves screens (tree, curve screen, every sheet) in light and dark, and that taps reach their callbacks. The sheets of the EQ tab are kit
 * bottom sheets (a view over the activity's content frame, CurvesScreen.sheet); deleting asks with a role dialog; only the curve's ⋯ menu is
 * still an old dialog sheet (CurvesScreen.lastSheet).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CurvesScreenTest {
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun light() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun dark() = shots("dark")
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun taps() = tapTests()
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the fit graph shows the target and the goal band`() = targetAndGoal()
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `Left and Right curve screens of a pair share one level range and a mono curve does not`() = rangeCases()

    // ------------------------------------------------------------------------------------------------------------ fixtures

    private val hp = HighPass(24, 30.0)
    private val UNDO_AT = 1_764_001_000_000L

    /** The fake session: Flat (curve-1), Harman (curve-2, with one refine pass), B&K (curve-3, not fitted). The pass is on the speaker. */
    private class World(val s: SavedSession, val outcomes: Map<String, FitOutcome>)

    private fun world(): World {
        val (s, o) = Fake.savedSession()
        s.syncTree()
        val outcomes = HashMap<String, FitOutcome>()
        outcomes["curve-1"] = o["fit-1"]!!; outcomes["curve-2"] = o["fit-2"]!!
        s.addCurve(Fake.settings.copy(target = BuiltInTargets.BK_1974), 1_764_000_000_000L)
        val harman = s.curve("curve-2")!!
        val pass = s.addRefinePass(harman.id, 1_764_000_100_000L, Fake.positions.take(2), appliedBands = outcomes["curve-2"]!!.bands)
        val p = FitParams(harman.settings, listOf(0, 1), pass.id)
        val po = Retune.fit(s, p)
        s.addFit(Retune.toStored("fit-3", 1_764_000_200_000L, p, po))
        outcomes[pass.id] = po
        s.events += SessionEvent(1_764_000_300_000L, SavedSession.EVENT_APPLY, "fit-3", "applied refine fit", SessionMath.OPTION_REFINE)
        assertEquals(pass.id, s.appliedNodeId)
        return World(s, outcomes)
    }

    private fun blank(kind: MeasureKind = MeasureKind.RAW) = SavedSession("s9", 1_764_000_000_000L, 1_764_000_000_000L, "v0.2.9", 9, "up_living", "Living Room", "85", kind, SessionStatus.ENDED, Fake.settings,
        cal = SavedCal.of(Fake.cal, "calibration.txt")).also { it.positions += Fake.positions }

    private fun legacy(): World {
        val src = Fake.savedSession().second["fit-1"]!!
        val s = blank(MeasureKind.REFINE); s.currentBands = src.bands
        val p = FitParams(Fake.settings, listOf(0, 1, 2))
        val o = Retune.fit(s, p)
        s.fits += Retune.toStored("fit-1", 1_764_000_050_000L, p, o)
        s.syncTree()
        return World(s, mapOf("curve-1" to o))
    }

    private class Rig(val a: Activity, val ui: Ui, val shell: Shell, val screen: CurvesScreen, val log: MutableList<String>)

    /** A screen on a fresh activity. The shell is on screen from the start: kit sheets and snackbars are shown over the activity's content frame. */
    private fun rig(): Rig {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val ui = Ui(a); val shell = Shell(a, ui)
        shell.header("Living Room", "Session 2:05 PM", "volume 85 % · high-pass 30 Hz 24 dB · other EQ off")
        val screen = CurvesScreen(a, ui, shell)
        shell.show()
        return Rig(a, ui, shell, screen, ArrayList())
    }

    private fun actions(log: MutableList<String>) = CurvesActions(
        addCurve = { n, t -> log += "add:$n:${t != null}" }, pickCurveFile = { log += "pick" }, fitAgain = { id, s -> log += "fit:$id:${s.maxFilters}" },
        chooseOption = { id, k -> log += "choose:$id:$k" }, apply = { id, k -> log += "apply:$id:$k" }, refine = { id, c -> log += "refine:$id:${c.maxNewFilters}:${c.mainSeatOnly}" },
        cancelFit = { log += "cancel" }, useBestSoFar = { log += "best" }, undo = { log += "undo" }, reenableOtherEq = { log += "reenable" },
        savePreset = { log += "preset:$it" }, restoreCondition = { log += "restore:$it" }, onNodeChanged = { log += "node:$it" },
        settingsChanged = { id, s -> log += "settings:$id:${s.maxFilters}" }, renameCurve = { id, n -> log += "rename:$id:$n" }, deleteCurve = { log += "delete-curve:$it" }, deletePass = { log += "delete-pass:$it" },
    )

    private fun state(
        w: World, canUndo: Boolean = true, reenable: Boolean = true, fitting: String? = null, fittingNode: String? = null, block: RefineBlock? = null, shown: Map<String, String> = emptyMap(),
        outcomes: Map<String, FitOutcome> = w.outcomes, facts: ApplyFacts = ApplyFacts("30 Hz 24 dB", "kept", "Parametric EQ (user)", "off", "kept"),
        applied: (String, String) -> AppliedView? = { _, _ -> null }, undoIsApplyOf: (String) -> Boolean = { true }, undoRestores: String? = null, stale: String? = null,
        fitDefaults: FitDefaults = FitDefaults.BUILT_IN,
    ) = CurvesState(
        w.s, "Living Room", outcome = { outcomes[it] }, shownOption = { shown[it] }, fitProgressText = fitting, fittingNodeId = fittingNode, canUndo = canUndo, undoBeforeMs = if (canUndo) UNDO_AT else null,
        undoIsApplyOf = undoIsApplyOf, reenableOffered = reenable, otherEqLine = "Other EQ: switched off (1 filter) · limiter kept", refineBlock = block,
        applyFacts = { facts }, applied = applied, undoRestores = { undoRestores }, staleWarning = { stale }, fitDefaults = { fitDefaults },
    )

    private val removing = ApplyFacts("30 Hz 24 dB", "kept", "Parametric EQ (user)", "off", "kept",
        removes = listOf("Parametric EQ, 3 bands (user)", "Tone control: bass +2 dB, treble -1 dB"))

    // ------------------------------------------------------------------------------------------------------------ helpers

    private fun bar(r: Rig) = r.shell.bar(listOf(BarItem("measure", "Measure", "◉", "✓"), BarItem("results", "Results", "▤", "1", Tone.WARN),
        BarItem("eq", "EQ", "≋", r.screen.badge()?.first, r.screen.badge()?.second ?: Tone.OK)), "eq") {}

    private fun shot(r: Rig, name: String, tag: String) { bar(r); r.shell.show(); ShotKit.screen(r.a, r.shell, "curves-$name", tag); ShotKit.full(r.a, r.shell, "curves-$name", tag) }
    /** A kit sheet (not shown) drawn at the bottom of the dimmed screen. */
    private fun sheetShot(r: Rig, sheet: BottomSheetView, name: String, tag: String) { r.shell.show(); ShotKit.sheetView(r.a, r.shell, sheet, "curves-sheet-$name", tag) }
    /** The ⋯ menu is still an old dialog sheet. */
    private fun menuShot(r: Rig, sheet: Sheet, name: String, tag: String) { r.shell.show(); ShotKit.sheet(r.a, r.shell, sheet, "curves-sheet-$name", tag) }

    private fun lay(r: Rig) { val dm = r.a.resources.displayMetrics; ShotKit.layout(r.shell.root, dm.widthPixels, dm.heightPixels) }
    /** Taps the view tagged [tag] on the screen. A tree node is tagged on the TreeNode itself; its tap listener is on the card inside it. */
    private fun click(r: Rig, tag: String) { lay(r); val v = ShotKit.tagged(r.shell.root, tag); (if (v is TreeNode) v.card else v).performClick() }
    private fun clickIn(v: View, tag: String) = ShotKit.tagged(v, tag).performClick()
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun content(r: Rig): FrameLayout = r.a.findViewById(android.R.id.content)
    private fun plain(s: String) = s.replace('\u00A0', ' ')
    private fun tags(v: View, pred: (String) -> Boolean) = ShotKit.findAll(v, { (it.tag as? String)?.let(pred) == true }).map { it.tag as String }
    private fun texts(v: View) = ShotKit.findAll(v, { it is TextView }).map { (it as TextView).text.toString() }
    private fun plainTexts(v: View) = texts(v).map(::plain)
    private fun textOf(v: View, tag: String) = plain((ShotKit.tagged(v, tag) as TextView).text.toString())
    /** The − or + button of a kit Stepper: its buttons have no tags, only a spoken label ("Increase Max filters"). */
    private fun stepper(root: View, label: String) = ShotKit.find(root) { it.contentDescription?.toString() == label } ?: error("no view labelled '$label'")
    private fun sheetOf(r: Rig): BottomSheetView = r.screen.sheet!!
    /** The curve's ⋯ menu (the header's, built by the activity) as this screen alone builds it. */
    private fun openMenu(r: Rig, id: String = r.screen.openNodeId!!): Sheet = r.screen.menuSheet(id).show().also { r.screen.lastSheet = it }
    private fun clickInMenu(sheet: Sheet, tag: String) = ShotKit.tagged(sheet.root, tag).performClick()
    /** The dialog shown last; the looper is settled first, so its show listener has put the roles on the buttons. */
    private fun latestDialog(): AlertDialog { settle(); return ShadowDialog.getLatestDialog() as AlertDialog }

    // ------------------------------------------------------------------------------------------------------------ screenshots

    private fun shots(tag: String) {
        val w = world()
        // tree: 3 curves, a pass, On speaker
        var r = rig(); r.screen.bind(state(w), actions(r.log)); shot(r, "tree", tag)
        assertEquals("3" to Tone.OK, r.screen.badge())
        // tree: no curves
        r = rig(); r.screen.bind(state(World(blank(), emptyMap())), actions(r.log)); shot(r, "tree-empty", tag)
        assertNull(r.screen.badge())
        // tree: legacy refine session
        val lg = legacy(); r = rig(); r.screen.bind(state(lg), actions(r.log)); shot(r, "tree-legacy", tag)
        r.screen.openNode("curve-1"); shot(r, "node-legacy", tag)

        // node detail: fitted curve; a merged-choice/picked choice; the pass; an unfitted curve; fitting in progress
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2"); shot(r, "node-fitted", tag)
        val o2 = w.outcomes["curve-2"]!!
        val picked = "picked_" + o2.picks.keys.sorted().first { n -> n >= 1 && FitChoices.toggle(o2).none { it.bands.size == n } }
        r = rig(); r.screen.bind(state(w, shown = mapOf("curve-2" to picked)), actions(r.log)); r.screen.openNode("curve-2"); shot(r, "node-picked", tag)
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2-pass-1"); shot(r, "node-pass", tag)
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-3"); shot(r, "node-unfitted", tag)
        r = rig(); r.screen.bind(state(w, fitting = "Fitting: peaks only, 6 of 10 filters · 0:42", fittingNode = "curve-3"), actions(r.log)); r.screen.openNode("curve-3"); shot(r, "node-fitting", tag)
        r = rig(); r.screen.bind(state(w, fitting = "Fitting: peaks only, 6 of 10 filters · 0:42", fittingNode = "curve-2"), actions(r.log)); r.screen.openNode("curve-2"); shot(r, "node-refitting", tag)
        // the applied bar (greyed Applied, Undo beside it), a stale-chain warning, a settings change since the fit ("Fit again")
        val key = "accurate"
        val onSpeaker = { id: String, k: String -> if (id == "curve-2" && k == key) FakeSession.applied(w.s.eqOf("curve-2", key)!!, UNDO_AT) else null }
        r = rig(); r.screen.bind(state(w, shown = mapOf("curve-2" to key), applied = onSpeaker, stale = "Living Room's other EQ changed since this measurement, so the result may be wrong. Measure again, or apply anyway."), actions(r.log))
        r.screen.openNode("curve-2"); shot(r, "node-applied", tag)

        // sheets (kit bottom sheets are drawn from their view, as they are shown over the screen)
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.addCurveSheet("B&K"), "add-curve", tag)
        r.screen.imported["My room curve"] = "20 -3\n20000 -6\n"
        sheetShot(r, r.screen.addCurveSheet("My room curve"), "add-curve-imported", tag); r.screen.imported.clear()
        sheetShot(r, r.screen.compareSheet(), "compare", tag)
        // the fit settings sheet is shown by fitSettingsSheet: close it, then draw it, closed and with Advanced open
        r.screen.fitSettingsSheet("curve-2").let { f -> f.sheet.dismiss(); sheetShot(r, f.sheet, "fit-settings", tag) }
        r.screen.fitSettingsSheet("curve-2").let { f -> f.sheet.dismiss(); f.advanced.expanded = true; sheetShot(r, f.sheet, "fit-settings-advanced", tag) }
        sheetShot(r, r.screen.refineSheet("curve-2"), "refine", tag)
        val block = RefineBlock("The volume is 60 %, the session was measured at 85 %. The speaker's other EQ is on (1 filter). Restore the session's conditions before measuring.",
            listOf(RestoreAction("VOLUME", "Restore volume to 85 %"), RestoreAction("OTHER_EQ", "Switch other EQ off again")))
        r = rig(); r.screen.bind(state(w, block = block), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.refineSheet("curve-2"), "refine-blocked", tag)
        sheetShot(r, r.screen.applySheet("curve-2"), "apply", tag)
        r = rig(); r.screen.bind(state(w, facts = removing), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.applySheet("curve-2"), "apply-removing", tag)
        r = rig(); r.screen.bind(state(w, undoRestores = "the 7-filter Harman fit applied at 6:58 PM"), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.undoSheet(), "undo", tag)
        sheetShot(r, r.screen.renameSheet("curve-2"), "rename", tag)
        menuShot(r, r.screen.menuSheet("curve-2"), "menu", tag)
        r = rig(); r.screen.bind(state(w, canUndo = false, reenable = false), actions(r.log)); r.screen.openNode("curve-2")
        menuShot(r, r.screen.menuSheet("curve-2"), "menu-minimal", tag)
        sheetShot(r, r.screen.countsSheet("curve-2"), "counts", tag)
        pairShots(tag)
    }

    /** Curve detail of an Individual pair: the Left and the Right chart on one level range, and the Compare-curves sheet with every curve in its own colour. */
    private fun pairShots(tag: String) {
        val (ss, so) = FakeSession.stereoSession()
        val left = so["fit-1"]!!; val right = so["fit-1:R"]!!
        var r = rig(); r.screen.bind(CurvesState(ss, "Living Room", outcome = { left }, outcomeRight = { right }), actions(r.log)); r.screen.openNode("curve-1")
        shot(r, "pair-left", tag)
        r.screen.side = app.roomeq.android.engine.Side.R; r.screen.openNode("curve-1"); shot(r, "pair-right", tag)
        val w = world(); r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.compareSheet(), "compare-colours", tag)
    }

    // ------------------------------------------------------------------------------------------------------------ the tree and the curve screen

    private fun tapTests() {
        val w = world()
        val r = rig(); r.screen.bind(state(w), actions(r.log)); bar(r); r.shell.show()
        // tree rows: the measurement at the root, one node per curve, the pass nested under its curve, nothing of the old rows
        val t = plainTexts(r.shell.root)
        val root = plainTexts(ShotKit.tagged(r.shell.root, "root"))
        assertTrue(root.toString(), root.contains("Measurement") && root.any { Regex("\\d+ spots? · \\d+ sweeps?.*").matches(it) })
        assertTrue(t.toString(), t.none { it.contains("Raw sweeps") || it.startsWith("+ Add") || it.contains("└") })
        val flat = plainTexts(ShotKit.tagged(r.shell.root, "node-curve-1"))
        assertTrue(flat.toString(), flat.any { it.startsWith("Flat") } && flat.any { it.contains(" filter") && it.contains("RMS ") && it.contains("dB") })
        assertTrue(plainTexts(ShotKit.tagged(r.shell.root, "node-curve-3")).toString(), plainTexts(ShotKit.tagged(r.shell.root, "node-curve-3")).any { it.contains("Not fitted yet") })
        // nothing but the node that is on the speaker says Applied in the tree (no \"On speaker\" pill either)
        assertFalse("no On speaker pill in the tree", t.contains("On speaker"))
        for (id in listOf("curve-1", "curve-2", "curve-3")) assertTrue("$id is not on the speaker", plainTexts(ShotKit.tagged(r.shell.root, "node-$id")).none { it.startsWith("Applied") })
        val pass = plainTexts(ShotKit.tagged(r.shell.root, "node-curve-2-pass-1"))
        assertTrue(pass.toString(), pass.contains("Refine pass 1") && pass.contains("Applied") && pass.any { it.startsWith("with this fit on · ") })
        assertEquals("compare", "Compare curves", textOf(r.shell.root, "compare")); assertEquals("Add a curve", textOf(r.shell.root, "add-curve"))
        assertTrue("Compare is on once a curve is fitted", ShotKit.tagged(r.shell.root, "compare").isEnabled)
        // the "On the speaker now" card comes first: the applied pass, with Undo (the speaker has an undo entry)
        assertTrue(t.toString(), t.contains("ON THE SPEAKER NOW")); assertTrue(t.toString(), t.indexOf("ON THE SPEAKER NOW") < t.indexOf("Measurement"))
        assertEquals(1, tags(r.shell.root) { it == "eq-on-speaker" }.size)
        val card = plainTexts(ShotKit.tagged(r.shell.root, "eq-on-speaker"))
        assertTrue(card.toString(), card.any { it.startsWith("Harman · refine pass 1") } && card.any { it.startsWith("Applied ") })
        assertEquals("Undo", textOf(r.shell.root, "eq-undo"))
        // Undo opens its sheet first and writes nothing until the sheet's own Undo: Cancel calls nothing, Undo calls undo()
        val n0 = r.log.size
        click(r, "eq-undo"); assertEquals("sheet-undo", sheetOf(r).tag); assertTrue(sheetOf(r).isShowing); assertEquals("the EQ tab's Undo undoes nothing by itself", n0, r.log.size)
        clickIn(sheetOf(r), "undo-cancel"); assertFalse(sheetOf(r).isShowing); assertEquals(n0, r.log.size)
        click(r, "eq-undo"); clickIn(sheetOf(r), "undo-confirm"); assertEquals("undo", r.log.last()); assertFalse(sheetOf(r).isShowing)
        // nothing applied from this session: no card and no Undo, with or without an undo entry (that entry is another session's: undone from the speaker page)
        run {
            val rn = rig(); rn.screen.bind(state(World(blank(), emptyMap()), canUndo = false), actions(rn.log)); lay(rn)
            assertTrue(tags(rn.shell.root) { it == "eq-on-speaker" || it == "eq-undo" }.isEmpty()); assertFalse(texts(rn.shell.root).contains("ON THE SPEAKER NOW"))
            val ru = rig(); ru.screen.bind(state(World(blank(), emptyMap())), actions(ru.log)); lay(ru)
            assertTrue(tags(ru.shell.root) { it == "eq-on-speaker" || it == "eq-undo" }.isEmpty()); assertFalse(texts(ru.shell.root).contains("ON THE SPEAKER NOW"))
            // this session's node is on the speaker but the last undo entry is not its apply: the card, no Undo
            val ro = rig(); ro.screen.bind(state(w, undoIsApplyOf = { false }), actions(ro.log)); lay(ro)
            assertEquals(1, tags(ro.shell.root) { it == "eq-on-speaker" }.size); assertTrue(tags(ro.shell.root) { it == "eq-undo" }.isEmpty())
            // an empty tree: only Add a curve is live (Compare has nothing to compare)
            assertEquals(listOf("add-curve", "compare"), tags(rn.shell.root) { it.startsWith("node-") || it == "add-curve" || it == "compare" })
            assertFalse(ShotKit.tagged(rn.shell.root, "compare").isEnabled); assertTrue(ShotKit.tagged(rn.shell.root, "add-curve").isEnabled)
        }
        // row -> node -> tree (the way back is the header's ‹, wired by the activity: SessionActivity tests)
        click(r, "node-curve-2"); assertEquals("curve-2", r.screen.openNodeId); assertEquals("node:curve-2", r.log.last())
        assertEquals("Harman", r.screen.nodeName("curve-2")); assertTrue("the name is in the header now", tags(r.shell.root) { it == "node-name" || it == "back" || it == "menu" }.isEmpty())
        // the curve screen, in the fit-screen order
        assertEquals(listOf("fit-settings", "target-line", "from-spots", "other-eq"), tags(r.shell.root) { it in setOf("fit-settings", "target-line", "from-spots", "other-eq") })
        assertEquals("Other EQ: switched off (1 filter) · limiter kept", textOf(r.shell.root, "other-eq"))
        val fitted = w.s.chosenFit("curve-2")!!.params.settings
        val summary = plainTexts(ShotKit.tagged(r.shell.root, "fit-settings"))
        assertTrue(summary.toString(), summary.contains("Fit settings") && summary.any { it.contains("≤ ${fitted.maxFilters} filters") && it.contains("boost ≤ ${Fmt.plain(fitted.maxBoostDb)} dB") && it.contains("cut ≤ ${Fmt.plain(fitted.maxCutDb)} dB") })
        assertTrue(textOf(r.shell.root, "target-line"), textOf(r.shell.root, "target-line").let { it.startsWith("Target: ") && it.contains(", aligned at ") && it.contains(" offset · fitted ") })
        val from = textOf(r.shell.root, "from-spots")
        assertTrue(from, from.startsWith("From 2 spots"))   // this curve was fitted from two spots
        val o2 = w.outcomes["curve-2"]!!
        if (o2.fitLowHz.isFinite() && o2.fitHighHz.isFinite()) assertTrue(from, from.contains(" · fit range ") && from.contains("–"))
        // fewer than 3 spots: the warning before the chart, and Apply stays enabled
        val few = plainTexts(ShotKit.tagged(r.shell.root, "few-spots-warning"))
        assertTrue(few.toString(), few.contains("From 2 spots") && few.contains(FEW_SPOTS_WARNING))
        assertTrue(ShotKit.tagged(r.shell.root, "apply").isEnabled)
        assertTrue(tags(r.shell.root) { it == "stale-warning" }.isEmpty())
        // the chart and its legend: fixed meanings, no colour words
        assertNotNull(ShotKit.tagged(r.shell.root, "chart") as CurveView)
        // the chart draws its own legend from the series names and the goal label
        val chart = ShotKit.tagged(r.shell.root, "chart") as CurveView
        val legend = chart.series.map { it.name } + listOfNotNull(chart.goal?.label?.replace('\u00A0', ' '))
        assertTrue(legend.toString(), legend.containsAll(listOf("Measured", "Target", "Predicted with EQ")) && legend.any { Regex("±[\\d.]+ dB goal").matches(it) })
        assertTrue(legend.toString(), legend.none { l -> listOf("gray", "grey", "green", "blue", "orange").any { l.lowercase().contains(it) } })
        // the error by filter count, the filters low to high, the total boost
        assertTrue(tags(r.shell.root) { it == "error-bars" || it == "bars" || it == "counts-table-open" || it == "filters" || it == "total-boost" }.toSet().size == 5)
        assertTrue(plainTexts(ShotKit.tagged(r.shell.root, "total-boost")).toString(), plainTexts(ShotKit.tagged(r.shell.root, "total-boost")).first().startsWith("Total boost (all filters)"))
        // the footer names the speaker and the count; picking the node's pass keeps that
        val apply = textOf(r.shell.footer, "apply")
        assertTrue(apply, Regex("Apply \\d+ filters? to Living Room").matches(apply))
        r.screen.showTree(); assertNull(r.screen.openNodeId); assertEquals("node:null", r.log.last())
        // pass node: named under its curve, footer names the speaker
        click(r, "node-curve-2-pass-1"); assertEquals("Harman · refine pass 1", r.screen.nodeName("curve-2-pass-1"))
        assertTrue(textOf(r.shell.footer, "apply"), Regex("Apply \\d+ filters? to Living Room").matches(textOf(r.shell.footer, "apply")))
        r.screen.showTree()

        // the choices: one card per distinct result; the shown one does nothing when tapped, another one picks its choice
        click(r, "node-curve-2")
        val cols = FitChoices.columns(o2)
        r.screen.bind(state(w, shown = mapOf("curve-2" to SessionMath.OPTION_ACCURATE)), actions(r.log))
        assertEquals(cols.size, tags(r.shell.root) { it.startsWith("seg-") }.size)
        val first = plainTexts(ShotKit.tagged(r.shell.root, "seg-0"))
        assertTrue(first.toString(), first.first().startsWith("Most accurate") && first.first().contains(" filter"))
        if (cols.size == 1) assertTrue("identical choices are one card that says so: $first", first.first().endsWith("(same result)"))
        val n1 = r.log.size
        click(r, "seg-0"); assertEquals("the shown choice does nothing", n1, r.log.size)
        for (i in 1 until cols.size) { click(r, "seg-$i"); assertEquals("choose:curve-2:${cols[i].keys.first()}", r.log.last()) }
        assertTrue("the rule of the choices is said in a sentence", plainTexts(ShotKit.tagged(r.shell.root, "choice-rule")).single().startsWith("\"Fewest filters\" picks"))
        // the nodes re-bind keeps the open node
        r.screen.bind(state(w), actions(r.log)); assertEquals("curve-2", r.screen.openNodeId)
        // the table of every filter count is a sheet, a row of it picks that many filters
        click(r, "counts-table-open"); assertEquals("sheet-counts", sheetOf(r).tag)
        run {
            val table = ShotKit.tagged(sheetOf(r), "counts-table")
            val rows = ShotKit.findAll(table, { it.isClickable })
            assertTrue(rows.isNotEmpty()); val n = r.log.size
            rows.forEach { if (r.log.size == n) it.performClick() }   // the \"no EQ\" row cannot be picked; the next ones can
            assertTrue(r.log.last(), r.log.last().startsWith("choose:curve-2:"))
        }
        sheetOf(r).dismiss()

        // unfitted curve: its settings in one row (the sheet edits them), \"Fit this curve\" in the footer; opening it fits nothing; no chart, no Apply, no inline steppers
        val beforeOpen = r.log.size
        r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-3")
        assertTrue(r.log.drop(beforeOpen).none { it.startsWith("fit:") })
        assertTrue(tags(r.shell.root) { it == "chart" || it == "apply" || it.startsWith("set-") }.isEmpty())
        assertEquals("Not fitted yet", textOf(r.shell.root, "node-pill")); assertNotNull(ShotKit.tagged(r.shell.root, "not-fitted"))
        assertTrue(textOf(r.shell.root, "target-line").endsWith("not fitted yet")); assertTrue(textOf(r.shell.root, "from-spots").startsWith("From "))
        assertEquals("Fit this curve", textOf(r.shell.footer, "fit-now")); assertNull("nothing is open", r.screen.sheet?.takeIf { it.isShowing })
        val maxF = w.s.curve("curve-3")!!.settings.maxFilters
        click(r, "fit-settings"); clickIn(sheetOf(r), "fit-again")   // the sheet's own button fits with the settings as they are
        assertEquals("fit:curve-3:$maxF", r.log.last())
        click(r, "fit-now"); assertEquals("fit:curve-3:$maxF", r.log.last())
        // fitting: progress replaces the chart, the settings row is not tappable, Stop fit is the footer's button
        r.screen.bind(state(w, fitting = "Fitting: 3 of 10", fittingNode = "curve-2"), actions(r.log)); r.screen.openNode("curve-2")
        assertTrue(tags(r.shell.root) { it == "chart" }.isEmpty()); assertNotNull(ShotKit.tagged(r.shell.root, "fit-bar"))
        assertEquals("Fitting: 3 of 10", textOf(r.shell.root, "fit-progress-text")); assertEquals("Fitting Harman", plainTexts(ShotKit.tagged(r.shell.root, "fit-progress")).first())
        r.screen.sheet = null; click(r, "fit-settings"); assertNull("no sheet while fitting", r.screen.sheet)
        click(r, "best-so-far"); assertEquals("best", r.log.last()); assertEquals("Stop fit", textOf(r.shell.footer, "cancel-fit")); click(r, "cancel-fit"); assertEquals("cancel", r.log.last())
        // an unfitted refine pass says so in its own words
        run {
            val w2 = world(); val p = w2.s.addRefinePass("curve-3", 1_764_000_400_000L, Fake.positions.take(2), appliedBands = w2.outcomes["curve-2"]!!.bands)
            val r6 = rig(); r6.screen.bind(state(w2), actions(r6.log)); r6.screen.openNode(p.id)
            assertEquals("Fit this refine pass", textOf(r6.shell.footer, "fit-now")); assertEquals("Not fitted yet", textOf(r6.shell.root, "node-pill"))
        }
        // legacy: no add curve, no refine; the note is on the tree and the curve
        val r5 = rig(); r5.screen.bind(state(legacy()), actions(r5.log)); bar(r5); r5.shell.show()
        assertTrue(tags(r5.shell.root) { it == "add-curve" }.isEmpty()); assertTrue(tags(r5.shell.root) { it == "legacy-note" }.isNotEmpty())
        click(r5, "node-curve-1"); assertTrue(tags(r5.shell.root) { it == "legacy-note" }.isNotEmpty())
        assertTrue("no Refine for a legacy curve", tags(openMenu(r5).root) { it == "menu-refine" }.isEmpty())
        // a stale-chain guard is said before the chart
        run {
            val r7 = rig(); r7.screen.bind(state(w, stale = "Living Room's other EQ changed since this measurement."), actions(r7.log)); r7.screen.openNode("curve-2")
            assertTrue(plainTexts(ShotKit.tagged(r7.shell.root, "stale-warning")).toString(), plainTexts(ShotKit.tagged(r7.shell.root, "stale-warning")).contains("The speaker changed"))
        }
    }

    /** The Applied bar of a curve: greyed "Applied · time", Undo beside it only for this node's own apply, a change of settings makes it "Fit again". */
    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `Applied is greyed, Undo shows only for this node's own apply and opens its sheet, changed settings read Fit again`() {
        val w = world(); val key = SessionMath.OPTION_ACCURATE
        val onSpeaker = { id: String, k: String -> if (id == "curve-2" && k == key) FakeSession.applied(w.s.eqOf("curve-2", key)!!, UNDO_AT) else null }
        fun open(canUndo: Boolean = true, own: Boolean = true): Rig {
            val r = rig(); r.screen.bind(state(w, canUndo = canUndo, shown = mapOf("curve-2" to key), applied = onSpeaker, undoIsApplyOf = { own }), actions(r.log)); r.screen.openNode("curve-2"); return r
        }
        var r = open()
        val done = ShotKit.tagged(r.shell.footer, "apply") as KitButton
        assertFalse("Applied is greyed", done.isEnabled); assertTrue(done.text.toString(), done.text.toString().startsWith("Applied · "))
        assertEquals("Undo", textOf(r.shell.footer, "undo")); assertTrue(ShotKit.tagged(r.shell.footer, "undo").isEnabled)
        assertEquals("only the choice on the speaker is badged", 1, tags(r.shell.root) { it == "badge-applied" }.size); assertNotNull(ShotKit.tagged(ShotKit.tagged(r.shell.root, "seg-0"), "badge-applied"))
        // the footer's Undo opens the sheet, which says what it puts back; the sheet's Undo is what undoes
        val n0 = r.log.size
        click(r, "undo"); assertEquals("sheet-undo", sheetOf(r).tag); assertEquals("Undo opens a sheet first", n0, r.log.size)
        assertTrue(plainTexts(sheetOf(r)).toString(), plainTexts(sheetOf(r)).any { it.startsWith("Undo on Living Room?") } && plainTexts(sheetOf(r)).contains("Restores"))
        clickIn(sheetOf(r), "undo-cancel"); assertEquals(n0, r.log.size)
        click(r, "undo"); clickIn(sheetOf(r), "undo-confirm"); assertEquals("undo", r.log.last())
        // the entry is the last DSP write of any kind: another write's undo is not offered beside this node's Applied
        r = open(own = false)
        assertFalse(ShotKit.tagged(r.shell.footer, "apply").isEnabled); assertTrue(tags(r.shell.footer) { it == "undo" }.isEmpty())
        r = open(canUndo = false); assertTrue(tags(r.shell.footer) { it == "undo" }.isEmpty())
        // not on the speaker: the filled Apply, never an Undo
        r = rig(); r.screen.bind(state(w, shown = mapOf("curve-2" to key)), actions(r.log)); r.screen.openNode("curve-2")
        val apply = ShotKit.tagged(r.shell.footer, "apply") as KitButton
        assertTrue(apply.isEnabled); assertEquals(KitButton.Kind.FILLED, apply.kind); assertTrue(apply.text.toString(), Regex("Apply \\d+ filters? to Living Room").matches(plain(apply.text.toString())))
        assertTrue(tags(r.shell.root) { it == "undo" || it == "badge-applied" }.isEmpty())
        // a setting changed in the fit settings sheet since the fit: the footer reads Fit again (nothing fits by itself), and Applied is gone
        r = open()
        val form = r.screen.fitSettingsSheet("curve-2"); val maxN = form.settings.maxFilters
        stepper(form.sheet, "Increase Max filters").performClick(); assertEquals(maxN + 1, form.settings.maxFilters)
        form.sheet.dismiss()
        assertTrue("Fit again, not Applied: ${tags(r.shell.footer) { true }}", tags(r.shell.footer) { it == "apply" || it == "undo" }.isEmpty())
        assertEquals("Fit again", textOf(r.shell.footer, "fit-now")); assertTrue(r.log.none { it.startsWith("fit:") })
        click(r, "fit-now"); assertEquals("fit:curve-2:${maxN + 1}", r.log.last())
        // put back: the bar is as it was
        r.screen.fitSettingsSheet("curve-2").let { f -> stepper(f.sheet, "Decrease Max filters").performClick(); assertEquals(maxN, f.settings.maxFilters); f.sheet.dismiss() }
        assertFalse("Applied again", ShotKit.tagged(r.shell.footer, "apply").isEnabled); assertTrue(tags(r.shell.footer) { it == "fit-now" }.isEmpty())
    }

    // ------------------------------------------------------------------------------------------------------------ the sheets

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the sheets of the curve screen are kit sheets over the content, and hand their taps back`() {
        val w = world(); val r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2"); bar(r); r.shell.show()
        // a kit sheet is a view in the content frame, not a dialog window
        click(r, "fit-settings")
        assertTrue(sheetOf(r).isShowing); assertEquals("sheet-fit-settings", sheetOf(r).tag); assertNull("not a dialog", runCatching { ShadowDialog.getLatestDialog() }.getOrNull())   // no dialog was shown (older Robolectric throws when there is none)
        assertTrue(tags(content(r)) { it == "sheet-overlay" }.isNotEmpty()); assertNotNull(ShotKit.tagged(sheetOf(r), "fit-again"))
        sheetOf(r).dismiss(); assertTrue(tags(content(r)) { it == "sheet-overlay" }.isEmpty())
        // refine: settings first; nothing starts until Start refine, which hands back the settings
        val n0 = r.log.size
        clickInMenu(openMenu(r), "menu-refine"); assertEquals("sheet-refine", sheetOf(r).tag); assertTrue(sheetOf(r).isShowing); assertEquals("opening the refine sheet starts nothing", n0, r.log.size)
        stepper(sheetOf(r), "Increase Max new filters").performClick(); clickIn(sheetOf(r), "refine-main")
        clickIn(sheetOf(r), "start-refine"); assertEquals("refine:curve-2:1:true", r.log.last()); assertFalse(sheetOf(r).isShowing)
        // the menu: Refine, Rename, Copy filters as text, Re-enable, Save as preset, then Delete last and red; Compare and the counts table are not in it
        var sh = openMenu(r); assertTrue(sh.isShowing)
        assertEquals(setOf("menu-refine", "menu-rename", "menu-copy", "menu-reenable", "menu-preset", "menu-delete-curve"), tags(sh.root) { it.startsWith("menu-") && !it.endsWith("-label") && it != "menu-group" }.toSet())
        assertFalse("Undo is the footer's button", texts(sh.root).any { it.contains("Undo") })
        clickInMenu(sh, "menu-reenable"); assertEquals("reenable", r.log.last())
        clickInMenu(openMenu(r), "menu-preset"); assertEquals("preset:curve-2", r.log.last())
        run {
            val m = openMenu(r)
            val items = tags(m.root) { it.startsWith("menu-") && !it.endsWith("-label") }
            assertEquals("menu-delete-curve", items.last())
            assertEquals(Pal.of(r.a).danger, (ShotKit.tagged(m.root, "menu-delete-curve-label") as TextView).currentTextColor)
            m.dismiss()
        }
        // Rename: a kit sheet with the name in a field; blank means the automatic name
        clickInMenu(openMenu(r), "menu-rename"); assertEquals("sheet-rename", sheetOf(r).tag)
        (ShotKit.tagged(sheetOf(r), "rename-field") as EditText).setText("  My Harman "); clickIn(sheetOf(r), "rename-save"); assertEquals("rename:curve-2:My Harman", r.log.last())
        clickInMenu(openMenu(r), "menu-rename"); (ShotKit.tagged(sheetOf(r), "rename-field") as EditText).setText(""); clickIn(sheetOf(r), "rename-save"); assertEquals("rename:curve-2:null", r.log.last())
        // Copy filters as text: the filters of the shown choice, low to high, and a snackbar
        val text = r.screen.filtersText("curve-2")!!
        val fcs = Regex("Fc ([0-9.]+) Hz").findAll(text).map { it.groupValues[1].toDouble() }.toList()
        assertTrue(text, fcs.isNotEmpty() && fcs == fcs.sorted() && text.lines().first().startsWith("# Harman for Living Room: "))
        clickInMenu(openMenu(r), "menu-copy"); assertTrue(plainTexts(ShotKit.tagged(content(r), "snackbar")).toString(), plainTexts(ShotKit.tagged(content(r), "snackbar")).contains("Filters copied as text"))
        // after an Apply was read back: a snackbar over the bar
        r.screen.appliedSnack(); assertEquals(listOf("Applied to Living Room and read back"), plainTexts(ShotKit.tagged(content(r), "snackbar")))
        // the pass's menu: Delete this refine pass last (it is the newest pass); the curve's own Rename is not there
        r.screen.openNode("curve-2-pass-1"); sh = openMenu(r)
        assertEquals(setOf("menu-refine", "menu-copy", "menu-reenable", "menu-preset", "menu-delete-pass"), tags(sh.root) { it.startsWith("menu-") && !it.endsWith("-label") && it != "menu-group" }.toSet()); sh.dismiss()
        // menu hides Re-enable when not offered
        val r2 = rig(); r2.screen.bind(state(w, canUndo = false, reenable = false), actions(r2.log)); r2.screen.openNode("curve-2")
        val m = r2.screen.menuSheet("curve-2")
        assertEquals(setOf("menu-refine", "menu-copy", "menu-preset", "menu-rename", "menu-delete-curve"), tags(m.root) { it.startsWith("menu-") && !it.endsWith("-label") }.toSet())

        // apply sheet (speaker not read): says so, lists what the curve writes and the rows that stay
        val r3 = rig(); r3.screen.bind(state(w), actions(r3.log)); r3.screen.openNode("curve-2"); bar(r3); r3.shell.show()
        click(r3, "apply"); val ap = sheetOf(r3)
        assertEquals("sheet-apply", ap.tag); assertTrue(ap.isShowing)
        val diff = plainTexts(ShotKit.tagged(ap, "apply-diff"))
        assertTrue(plainTexts(ap).toString(), plainTexts(ap).any { it.startsWith("Living Room could not be read just now") })
        assertTrue(diff.toString(), diff.contains("Filters: on the speaker now → after".uppercase()) && diff.contains("SPEAKER CHAIN WHILE PLAYING") && diff.contains("CHECKS"))
        for (tag in listOf("apply-bands", "apply-chain", "apply-row-hp", "apply-row-eq", "apply-row-oeq", "apply-row-limiter", "check-boost", "check-readback", "check-preset")) assertNotNull(tag, ShotKit.tagged(ap, tag))
        val bands = plainTexts(ShotKit.tagged(ap, "apply-bands"))
        assertTrue(bands.toString(), bands.contains("#") && bands.contains("Now (not read)") && bands.any { it.startsWith("After (") })
        assertTrue(plainTexts(ShotKit.tagged(ap, "apply-row-hp")).toString(), plainTexts(ShotKit.tagged(ap, "apply-row-hp")).let { it.any { t -> t.startsWith("1 · High-pass") } && it.contains("unchanged") })
        assertTrue(plainTexts(ShotKit.tagged(ap, "apply-row-eq")).any { it.startsWith("2 · Room EQ") })
        // fewer than 3 spots: the warning here too, and Apply stays enabled
        assertEquals("From 2 spots", textOf(ap, "apply-from-spots")); assertNotNull(ShotKit.tagged(ap, "apply-few-spots")); assertTrue(ShotKit.tagged(ap, "apply-confirm").isEnabled)
        assertTrue(textOf(ap, "apply-confirm"), Regex("Apply \\d+ filters?").matches(textOf(ap, "apply-confirm")))
        assertTrue(plainTexts(ShotKit.tagged(ap, "check-preset")).single().startsWith("Also saved as preset"))
        clickIn(ap, "apply-confirm"); assertTrue(r3.log.last(), r3.log.last().startsWith("apply:curve-2:")); assertFalse(ap.isShowing)
        val before = r3.log.size; click(r3, "apply"); clickIn(sheetOf(r3), "apply-cancel"); assertEquals("Cancel calls nothing", before, r3.log.size)

        // tree: add a curve
        val r4 = rig(); r4.screen.bind(state(w), actions(r4.log)); bar(r4); r4.shell.show()
        click(r4, "add-curve"); var add = sheetOf(r4); assertEquals("sheet-add-curve", add.tag); assertTrue(add.isShowing)
        assertFalse(ShotKit.tagged(add, "add-curve-confirm").isEnabled)
        val names = tags(add) { it.startsWith("opt-") }
        assertEquals(BuiltInTargets.NAMES.map { "opt-$it" } + "opt-import", names.filter { it != "opt-Fake" })
        clickIn(add, "opt-B&K"); assertTrue(ShotKit.tagged(add, "add-curve-confirm").isEnabled)
        clickIn(add, "add-curve-confirm"); assertEquals("add:B&K:false", r4.log.last()); assertFalse(add.isShowing)
        // import: the picker is called, the imported curve then comes back picked
        click(r4, "add-curve"); clickIn(sheetOf(r4), "opt-import"); assertEquals("pick", r4.log.last())
        r4.screen.curveImported("My room curve", "20 -3\n20000 -6\n"); add = sheetOf(r4)
        assertTrue(ShotKit.tagged(add, "add-curve-confirm").isEnabled)
        clickIn(add, "add-curve-confirm"); assertEquals("add:My room curve:true", r4.log.last())
        // compare: every fitted curve on one chart, one row per curve, each in its own colour
        click(r4, "compare"); val cmp = sheetOf(r4); assertEquals("sheet-compare", cmp.tag)
        assertEquals(listOf("compare-row-curve-1", "compare-row-curve-2"), tags(cmp) { it.startsWith("compare-row-") })
        val series = (ShotKit.tagged(cmp, "compare-chart") as CurveView).series
        assertEquals(listOf("curve-1", "curve-2").map { r4.screen.curveColor(it) }, series.map { it.color }); assertEquals(series.size, series.map { it.color }.toSet().size)
        // refine block shows its message and Restore buttons, and disables the primary
        val blk = RefineBlock("The volume is 60 %.", listOf(RestoreAction("VOLUME", "Restore volume")))
        r.screen.bind(state(w, block = blk), actions(r.log)); r.screen.openNode("curve-2")
        val rs = r.screen.refineSheet("curve-2"); assertFalse(ShotKit.tagged(rs, "start-refine").isEnabled); assertNotNull(ShotKit.tagged(rs, "refine-block"))
        clickIn(rs, "restore-VOLUME"); assertEquals("restore:VOLUME", r.log.last())
    }

    // ------------------------------------------------------------------------------------------------------------ the fit settings sheet

    @Test fun `Reset in a curve's fit settings goes back to the saved fit defaults, not the built-in values`() {
        val custom = FitDefaults.BUILT_IN.copy(maxFilters = 9, flatnessDb = 2.0, maxBoostDb = 4.5, combineMode = app.roomeq.android.core.analysis.CombineMode.ROOM,
            allowHighShelf = false, mlpWeight = 2.5, smoothingScale = 2.0, peakAllowGoalDb = 2.0, fitTimeLimitSec = 60)
        assertNull("the custom defaults make valid settings", custom.problem())
        assertFalse("the custom defaults differ from the built-in ones", custom == FitDefaults.BUILT_IN)
        val w = world(); val r = rig(); r.screen.bind(state(w, fitDefaults = custom), actions(r.log)); r.screen.openNode("curve-2")
        val form = r.screen.fitSettingsSheet("curve-2"); val sh = form.sheet
        val fitted = w.s.chosenFit("curve-2")!!.params.settings
        assertEquals("the sheet opens with the curve's own settings", fitted, form.settings)
        stepper(sh, "Decrease Max filters").performClick(); ShotKit.tagged(ShotKit.tagged(sh, "set-spots"), "seg-0").performClick()
        clickIn(sh, "fit-reset")
        assertEquals("Reset gives every fit setting of the saved defaults", custom, FitDefaults.of(form.settings))
        assertEquals("the curve keeps its own target", fitted.target, form.settings.target)
        assertEquals("9", textOf(sh, "set-max-filters-value")); assertEquals("±2.0 dB", textOf(sh, "set-flatness-value")); assertEquals("4.5 dB", textOf(sh, "set-max-boost-value"))
        assertEquals("Low shelf only", plain((ShotKit.tagged(sh, "set-shelves") as app.roomeq.android.ui.kit.ValueRow).valueView.text.toString()))
    }

    @Test fun `Allow shelves keeps low only and high only - the switch sets both, a tap on the row picks one`() {
        val w = world(); val r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        val form = r.screen.fitSettingsSheet("curve-2"); val sh = form.sheet
        val row = ShotKit.tagged(sh, "set-shelves") as app.roomeq.android.ui.kit.ValueRow
        val sw = ShotKit.tagged(sh, "set-shelves-switch") as app.roomeq.android.ui.kit.KitSwitch
        fun pick(i: Int) { clickIn(sh, "set-shelves"); val ed = form.lastEditor!!; assertEquals("sheet-shelves", ed.tag); assertTrue(ed.isShowing); clickIn(ed, "shelves-$i"); assertFalse(ed.isShowing) }
        pick(1)
        assertTrue(form.settings.allowLowShelf && !form.settings.allowHighShelf); assertEquals("Low shelf only", plain(row.valueView.text.toString())); assertTrue(sw.checked)
        assertTrue(FitSettingsForm.summary(form.settings, stereo = false, isPass = false).contains("low shelf"))
        pick(2)
        assertTrue(!form.settings.allowLowShelf && form.settings.allowHighShelf); assertEquals("High shelf only", plain(row.valueView.text.toString())); assertTrue(sw.checked)
        // the switch: off turns both off, on turns both on
        sw.performClick()
        assertTrue(!form.settings.allowLowShelf && !form.settings.allowHighShelf); assertEquals("No shelves", plain(row.valueView.text.toString())); assertFalse(sw.checked)
        sw.performClick()
        assertTrue(form.settings.allowLowShelf && form.settings.allowHighShelf); assertEquals("Low and high shelf", plain(row.valueView.text.toString())); assertTrue(sw.checked)
        pick(3); assertTrue(!form.settings.allowLowShelf && !form.settings.allowHighShelf); assertFalse(sw.checked)
        pick(0); assertTrue(form.settings.allowLowShelf && form.settings.allowHighShelf)
        assertEquals("the switch is spoken as one", "Allow shelves", sw.contentDescription)
    }

    @Test fun `max boost and flatness take any value the app always took, typed on the stepper's value`() {
        val w = world(); val r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        val form = r.screen.fitSettingsSheet("curve-2"); val sh = form.sheet
        fun type(tag: String, v: String) = run {
            clickIn(sh, "$tag-value"); val ed = form.lastEditor!!; assertEquals("sheet-edit", ed.tag)
            (ShotKit.tagged(ed, "field-0") as EditText).setText(v); clickIn(ed, "field-done"); ed
        }
        // values between and beyond the stepper's steps, as the typed fields of the old form took them
        assertFalse(type("set-max-boost", "4.5").isShowing); assertEquals(4.5, form.settings.maxBoostDb, 0.0); assertEquals("4.5 dB", textOf(sh, "set-max-boost-value"))
        assertFalse(type("set-max-boost", "0.5").isShowing); assertEquals(0.5, form.settings.maxBoostDb, 0.0)
        assertFalse(type("set-max-boost", "15").isShowing); assertEquals(15.0, form.settings.maxBoostDb, 0.0)
        assertFalse(type("set-flatness", "1.25").isShowing); assertEquals(1.25, form.settings.flatnessDb, 0.0); assertEquals("±1.25 dB", textOf(sh, "set-flatness-value"))
        // today's refusals, in words; the setting stays as it was
        var ed = type("set-max-boost", "0")
        assertTrue(ed.isShowing); textOf(ed, "field-error").let { m -> assertTrue(m, m.startsWith("Largest boost per filter must be above")) }; assertEquals(15.0, form.settings.maxBoostDb, 0.0)
        ed.dismiss()
        ed = type("set-flatness", "3.5")
        assertTrue(ed.isShowing); textOf(ed, "field-error").let { m -> assertTrue(m, m.startsWith("Flatness goal must be")) }; assertEquals(1.25, form.settings.flatnessDb, 0.0)
        ed.dismiss()
        ed = type("set-flatness", "abc"); assertEquals("Flatness goal: enter a number", textOf(ed, "field-error")); ed.dismiss()
        // the steppers go on from a typed value
        stepper(sh, "Increase Flatness goal").performClick(); assertEquals(1.75, form.settings.flatnessDb, 1e-9)
        stepper(sh, "Decrease Max boost per filter").performClick(); assertEquals(14.0, form.settings.maxBoostDb, 1e-9)
        // max cut: any value from 1 to 15; the shelf's deepest cut is held to it and cannot be typed past it
        assertFalse(type("set-max-cut", "6.5").isShowing); assertEquals(6.5, form.settings.maxCutDb, 0.0); assertEquals("6.5 dB", textOf(sh, "set-max-cut-value"))
        for (bad in listOf("0.5", "16")) {
            ed = type("set-max-cut", bad)
            assertTrue(ed.isShowing); textOf(ed, "field-error").let { m -> assertTrue(m, m.startsWith("Largest cut per filter must be")) }; assertEquals(6.5, form.settings.maxCutDb, 0.0)
            ed.dismiss()
        }
        // an Advanced row opens its editor from the row itself (it has no "-value" view like the steppers)
        fun shelfCut(v: String) = run {
            clickIn(sh, "set-shelf-cut"); val e = form.lastEditor!!
            (ShotKit.tagged(e, "field-0") as EditText).setText(v); clickIn(e, "field-done"); e
        }
        form.advanced.expanded = true
        ed = shelfCut("9")
        assertTrue(ed.isShowing); textOf(ed, "field-error").let { m -> assertTrue(m, m.startsWith("Shelf cut limit must be 0 to 6.5")) }; assertEquals(15.0, form.settings.shelfMaxCutDb, 0.0)
        ed.dismiss()
        assertFalse(shelfCut("3").isShowing); assertEquals(3.0, form.settings.shelfMaxCutDb, 0.0)
        assertFalse(type("set-max-cut", "1.5").isShowing); assertEquals(3.0, form.settings.shelfMaxCutDb, 0.0)
        stepper(sh, "Decrease Max cut per filter").performClick(); assertEquals(1.0, form.settings.maxCutDb, 1e-9)
        stepper(sh, "Increase Max cut per filter").performClick(); assertEquals(2.0, form.settings.maxCutDb, 1e-9)
    }

    @Test fun `lowering max cut and putting it back to 15 gives the same settings as before`() {
        val w = world(); val r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        val form = r.screen.fitSettingsSheet("curve-2"); val sh = form.sheet
        form.advanced.expanded = true
        val before = form.settings
        assertEquals(15.0, before.maxCutDb, 0.0); assertEquals(15.0, before.shelfMaxCutDb, 0.0)
        fun shelfRow() = plain(((ShotKit.tagged(sh, "set-shelf-cut") as ValueRow).trailingView as TextView).text.toString())
        fun doneUnchanged() { clickIn(sh, "set-shelf-cut"); val e = form.lastEditor!!; clickIn(e, "field-done"); assertFalse(e.isShowing) }
        // the steppers down and up again
        repeat(9) { stepper(sh, "Decrease Max cut per filter").performClick() }
        assertEquals(6.0, form.settings.maxCutDb, 1e-9); assertEquals("6 dB", shelfRow())
        assertEquals(6.0, SessionMath.fitConfig(form.settings).shelfMaxCutDb!!, 1e-9)
        repeat(9) { stepper(sh, "Increase Max cut per filter").performClick() }
        assertEquals(before, form.settings); assertEquals("15 dB", shelfRow())
        // a typed value and back, with the shelf editor confirmed as it stands on the way
        fun typeCut(v: String) {
            clickIn(sh, "set-max-cut-value"); val e = form.lastEditor!!
            (ShotKit.tagged(e, "field-0") as EditText).setText(v); clickIn(e, "field-done")
        }
        typeCut("6.5"); assertEquals("6.5 dB", shelfRow()); assertEquals(6.5, SessionMath.fitConfig(form.settings).shelfMaxCutDb!!, 0.0)
        doneUnchanged()
        typeCut("15"); assertEquals(before, form.settings); assertEquals("15 dB", shelfRow())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the fit settings sheet keeps changes as the curve's draft, fits only on its button and resets to the defaults`() {
        val w = world(); val r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        val form = r.screen.fitSettingsSheet("curve-2"); val sh = form.sheet
        assertSame(sh, r.screen.sheet)
        for (tag in listOf("set-max-filters", "set-flatness", "set-max-boost", "set-max-cut", "set-spots", "set-shelves", "advanced", "fit-reset", "fit-again", "fit-error")) assertNotNull(tag, ShotKit.tagged(sh, tag))
        for (tag in listOf("set-mlp", "set-align-low", "set-align-high", "set-offset", "set-smoothing", "set-narrow-bass", "set-shelf-cut", "set-shelf-boost", "set-peak", "set-peak-goal", "set-tolerance", "set-time-limit")) assertNotNull(tag, ShotKit.tagged(sh, tag))
        assertTrue("a curve's sheet has no new-filters row", tags(sh) { it == "set-new-filters" }.isEmpty())
        assertEquals("Fit this curve", plain((ShotKit.tagged(sh, "fit-again") as TextView).text.toString()))
        assertEquals("the spots control has its two segments in the sheet", listOf("seg-0", "seg-1"), tags(ShotKit.tagged(sh, "set-spots")) { it.startsWith("seg-") })
        val fitted = w.s.chosenFit("curve-2")!!.params.settings
        assertEquals(fitted, form.settings); assertEquals(fitted.maxFilters.toString(), textOf(sh, "set-max-filters-value"))
        // a change is the curve's draft; a fitted curve's change is not saved with it, and nothing fits by itself
        stepper(sh, "Increase Max filters").performClick()
        assertEquals(fitted.maxFilters + 1, form.settings.maxFilters); assertEquals((fitted.maxFilters + 1).toString(), textOf(sh, "set-max-filters-value"))
        assertEquals(form.settings, r.screen.drafts["curve-2"]); assertTrue(r.screen.settingsChangedSinceFit("curve-2"))
        assertTrue("no settings call and no fit for a fitted curve: ${r.log}", r.log.none { it.startsWith("settings:") || it.startsWith("fit:") })
        stepper(sh, "Decrease Max boost per filter").performClick(); assertEquals(fitted.maxBoostDb - 1.0, form.settings.maxBoostDb, 1e-9)
        stepper(sh, "Increase Flatness goal").performClick(); assertEquals(fitted.flatnessDb + 0.5, form.settings.flatnessDb, 1e-9)
        // spots: whole room equal
        form.sheet.let { ShotKit.tagged(ShotKit.tagged(it, "set-spots"), "seg-1").performClick() }
        assertEquals(app.roomeq.android.core.analysis.CombineMode.ROOM, form.settings.combineMode)
        // Reset goes back to the user's defaults (here the built-in ones)
        clickIn(sh, "fit-reset"); assertEquals(FitDefaults.BUILT_IN.maxFilters, form.settings.maxFilters); assertEquals(FitDefaults.BUILT_IN.combineMode, form.settings.combineMode)
        assertEquals(FitDefaults.BUILT_IN.maxBoostDb, form.settings.maxBoostDb, 0.0); assertEquals(15.0, form.settings.maxCutDb, 0.0)
        // an editor of the Advanced rows: a value out of range is refused in words, a valid one is kept and shown
        form.advanced.expanded = true
        clickIn(sh, "set-mlp"); val ed = form.lastEditor!!; assertEquals("sheet-edit", ed.tag)
        (ShotKit.tagged(ed, "field-0") as EditText).setText("5"); clickIn(ed, "field-done")
        val msg = textOf(ed, "field-error")
        assertTrue(msg, ed.isShowing && "Failed requirement" !in msg && "Main spot weight" in msg && "1 to 3" in msg)
        (ShotKit.tagged(ed, "field-0") as EditText).setText("abc"); clickIn(ed, "field-done"); assertEquals("Main spot weight: enter a number", textOf(ed, "field-error"))
        (ShotKit.tagged(ed, "field-0") as EditText).setText("2.5"); clickIn(ed, "field-done")
        assertFalse(ed.isShowing); assertEquals(2.5, form.settings.mlpWeight, 0.0)
        assertEquals("×2.5", plain(((ShotKit.tagged(sh, "set-mlp") as app.roomeq.android.ui.kit.ValueRow).trailingView as TextView).text.toString()))
        // the button hands the settings back, closes the sheet, and the draft stays
        val want = form.settings
        clickIn(sh, "fit-again"); assertEquals("fit:curve-2:${want.maxFilters}", r.log.last()); assertFalse(sh.isShowing); assertEquals(want, r.screen.drafts["curve-2"])

        // an unfitted curve: a change is saved with the curve (settingsChanged) at once; its button reads \"Fit this curve\" too
        r.screen.openNode("curve-3")
        val f3 = r.screen.fitSettingsSheet("curve-3"); val n3 = f3.settings.maxFilters
        stepper(f3.sheet, "Increase Max filters").performClick(); assertEquals("settings:curve-3:${n3 + 1}", r.log.last())
        assertEquals("Fit this curve", plain((ShotKit.tagged(f3.sheet, "fit-again") as TextView).text.toString()))
        f3.sheet.dismiss(); assertEquals("Fit this curve", textOf(r.shell.footer, "fit-now")); assertTrue(r.log.none { it == "fit:curve-3:${n3 + 1}" })

        // a refine pass: its own number of new filters, none of the settings a refine fit does not use; the button says so
        val np = w.s.addRefinePass("curve-3", 1_764_000_400_000L, Fake.positions.take(2), appliedBands = w.outcomes["curve-2"]!!.bands)
        val fp = r.screen.fitSettingsSheet(np.id)
        assertEquals("Fit this refine pass", plain(fp.submit.text.toString()))
        assertNotNull(ShotKit.tagged(fp.sheet, "set-new-filters"))
        assertTrue(tags(fp.sheet) { it == "set-max-filters" || it == "set-shelves" || it == "set-time-limit" || it == "set-peak" || it == "set-tolerance" }.isEmpty())
        val k0 = fp.settings.refineMaxNewFilters
        stepper(fp.sheet, "Increase Max new filters").performClick(); assertEquals(k0 + 1, fp.settings.refineMaxNewFilters)
    }

    // ------------------------------------------------------------------------------------------------------------ apply sheet, filter table, delete

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the apply sheet lists the filters it removes and says Undo brings them back`() {
        val w = world(); val r = rig(); r.screen.bind(state(w, facts = removing), actions(r.log)); r.screen.openNode("curve-2")
        val sh = r.screen.applySheet("curve-2")
        val t = plainTexts(sh)
        assertTrue(t.toString(), t.contains("Other EQ") && t.contains("removed (2 filters)"))
        assertTrue(t.toString(), t.any { it.contains("Parametric EQ, 3 bands (user)") && it.contains("Tone control") && it.contains("Undo puts them back") })
        assertFalse("the plain 'stays as it is' other-EQ row is replaced", ShotKit.findAll(sh, { it.tag == "apply-row-oeq" }).isNotEmpty())
        assertNotNull(ShotKit.tagged(sh, "apply-row-removed")); assertNotNull(ShotKit.tagged(sh, "apply-removed-note"))
        // nothing to remove: no such row
        val r2 = rig(); r2.screen.bind(state(w), actions(r2.log)); r2.screen.openNode("curve-2")
        val sh2 = r2.screen.applySheet("curve-2")
        assertTrue(ShotKit.findAll(sh2, { it.tag == "apply-row-removed" }).isEmpty()); assertNotNull(ShotKit.tagged(sh2, "apply-row-oeq"))
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the filter table keeps its Type column when every filter is a peak, lists low to high, and the apply lines name the type`() {
        val w = world()
        val st = Fake.settings.copy(allowLowShelf = false, allowHighShelf = false)
        val o = Retune.fit(w.s, FitParams(st, listOf(0, 1, 2)))
        assertTrue("all peaks: " + o.bands.map { it.type }, o.bands.isNotEmpty() && o.bands.all { it.type == app.roomeq.android.core.fit.BandType.PEAK })
        val r = rig(); r.screen.bind(state(w, outcomes = w.outcomes + ("curve-2" to o)), actions(r.log)); r.screen.openNode("curve-2")
        val shown = r.screen.outcomeOf("curve-2")!!.second.bands.sortedBy { it.frequency }   // the filters of the shown choice
        assertTrue(shown.isNotEmpty() && shown.all { it.type == app.roomeq.android.core.fit.BandType.PEAK })
        lay(r)
        if (shown.size > CurveScreen.SHOWN_FILTERS) {
            // the first six, then \"Show all N filters\"
            val cut = plainTexts(ShotKit.tagged(r.shell.root, "filters"))
            assertEquals(CurveScreen.SHOWN_FILTERS, cut.drop(5).chunked(5).count { it.size == 5 && it[1] == "Peak" }); assertTrue(cut.toString(), cut.contains("Show all ${shown.size} filters"))
            click(r, "filters-all")
        }
        val cells = plainTexts(ShotKit.tagged(r.shell.root, "filters"))
        assertEquals(listOf("#", "Type", "Freq Hz", "Gain dB", "Q"), cells.take(5))
        val rows = cells.drop(5).chunked(5)
        assertEquals(shown.size, rows.count { it.size == 5 && it[1] == "Peak" })
        assertEquals("numbered 1.. and low to high", shown.indices.map { (it + 1).toString() to plain(Fmt.hzCell(shown[it].frequency)) }, rows.map { it[0] to it[2] })
        // the Apply table's cell names a shelf's type; a peak is the usual filter, so its cell starts with the frequency
        assertTrue(ApplyDiff.cell(app.roomeq.android.core.fit.Band(app.roomeq.android.core.fit.BandType.LOW_SHELF, 63.0, 3.0, 0.7)).startsWith(FitText.typeName(app.roomeq.android.core.fit.BandType.LOW_SHELF)))
        assertTrue(ApplyDiff.cell(app.roomeq.android.core.fit.Band(app.roomeq.android.core.fit.BandType.PEAK, 63.0, 3.0, 2.0)).startsWith("63"))
    }

    private fun assertDeleteAnswers(d: AlertDialog, deleteLabel: String, pal: Pal) {
        val delete = d.getButton(AlertDialog.BUTTON_POSITIVE); val keep = d.getButton(AlertDialog.BUTTON_NEGATIVE)
        assertEquals(deleteLabel, delete.text.toString()); assertEquals("Delete is the red button", DialogRole.DESTRUCTIVE, delete.tag); assertEquals(pal.danger, delete.currentTextColor)
        assertEquals("Keep", keep.text.toString()); assertEquals("Keep is the quiet one", DialogRole.CANCEL, keep.tag); assertTrue("Keep is not red", keep.currentTextColor != pal.danger)
        assertTrue("no filled button", listOf(delete, keep).none { it.tag == DialogRole.EXPECTED })
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `deleting asks with a role dialog, a red Delete, a quiet Keep and no filled button`() {
        val w = world(); val r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2"); val pal = r.screen.pal
        // a curve with a pass on the speaker: the applied wording, then the second question about its passes
        r.screen.confirmDeleteCurve("curve-2"); var d = latestDialog()
        assertTrue(plainTexts(d.window!!.decorView).toString(), plainTexts(d.window!!.decorView).containsAll(listOf(DELETE_CURVE_TITLE, DELETE_CURVE_APPLIED)))
        assertDeleteAnswers(d, "Delete", pal)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle(); assertFalse(d.isShowing); assertTrue("Keep deletes nothing", r.log.none { it.startsWith("delete-") })
        r.screen.confirmDeleteCurve("curve-2"); d = latestDialog(); d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle()
        assertTrue("nothing is deleted before the second answer", r.log.none { it.startsWith("delete-") })
        d = latestDialog(); assertTrue(d.isShowing); assertTrue(plainTexts(d.window!!.decorView).toString(), plainTexts(d.window!!.decorView).any { it.startsWith("Delete its refine pass too?") })
        assertDeleteAnswers(d, "Delete curve and 1 refine pass", pal)
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle(); assertEquals("delete-curve:curve-2", r.log.last())
        // a curve without passes, not on the speaker: one question
        r.screen.confirmDeleteCurve("curve-1"); d = latestDialog()
        assertTrue(plainTexts(d.window!!.decorView).toString(), plainTexts(d.window!!.decorView).containsAll(listOf(DELETE_CURVE_TITLE, DELETE_CURVE_TEXT)))
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle(); assertEquals("delete-curve:curve-1", r.log.last())
        // the newest pass
        r.screen.confirmDeletePass("curve-2-pass-1"); d = latestDialog()
        assertTrue(plainTexts(d.window!!.decorView).toString(), plainTexts(d.window!!.decorView).contains("Delete this refine pass?")); assertDeleteAnswers(d, "Delete refine pass", pal)
        d.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); settle(); assertTrue(r.log.last(), r.log.last() != "delete-pass:curve-2-pass-1")
        r.screen.confirmDeletePass("curve-2-pass-1"); latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick(); settle(); assertEquals("delete-pass:curve-2-pass-1", r.log.last())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the apply sheet fills Apply and keeps Cancel quiet`() {
        val w = world(); val r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        val sh = r.screen.applySheet("curve-2")
        assertEquals(KitButton.Kind.FILLED, (ShotKit.tagged(sh, "apply-confirm") as KitButton).kind)
        assertEquals(KitButton.Kind.TEXT, (ShotKit.tagged(sh, "apply-cancel") as KitButton).kind)
        // the same on the other sheets: one filled button each, Cancel quiet
        for ((s, ids) in listOf(r.screen.undoSheet() to ("undo-confirm" to "undo-cancel"), r.screen.refineSheet("curve-2") to ("start-refine" to "cancel"), r.screen.addCurveSheet() to ("add-curve-confirm" to "cancel"))) {
            assertEquals(ids.first, KitButton.Kind.FILLED, (ShotKit.tagged(s, ids.first) as KitButton).kind)
            assertEquals(ids.second, KitButton.Kind.TEXT, (ShotKit.tagged(s, ids.second) as KitButton).kind)
        }
    }

    // ------------------------------------------------------------------------------------------------------------ target and goal band

    private fun chartOf(r: Rig): CurveView = ShotKit.tagged(r.shell.root, "chart") as CurveView

    /** The Left and the Right chart of a pair draw on one level range; a mono curve keeps its own. */
    private fun rangeCases() {
        val (ss, so) = FakeSession.stereoSession()
        val left = so["fit-1"]!!; val right = so["fit-1:R"]!!
        fun lines(o: FitOutcome) = listOf(ChartRange.Line(o.freqHz, o.smoothedDb), ChartRange.Line(o.freqHz, o.predictedDb), ChartRange.Line(o.freqHz, o.targetDb))
        fun band(o: FitOutcome) = ChartRange.Band(o.freqHz, o.targetDb, o.flatnessDb)
        var r = rig(); r.screen.bind(CurvesState(ss, "Living Room", outcome = { left }, outcomeRight = { right }), actions(r.log)); r.screen.openNode("curve-1")
        val l = chartOf(r).yRange; r.screen.side = app.roomeq.android.engine.Side.R; r.screen.openNode("curve-1"); val rr = chartOf(r).yRange
        assertNotNull("the Left chart has a given range", l); assertEquals("Left and Right share one range", l, rr)
        // it holds every point of both sides (trace, prediction, target and the goal band's edges)
        for (o in listOf(left, right)) {
            for (ln in lines(o)) for (i in ln.f.indices) if (ln.f[i] in 20.0..20000.0 && ln.db[i].isFinite() && ln.db[i] > -150) assertTrue("${ln.db[i]} in $l", l!!.contains(ln.db[i]))
            val b = band(o); for (i in b.f.indices) if (b.f[i] in 20.0..20000.0) { assertTrue(l!!.contains(b.centerDb[i] + b.halfWidthDb)); assertTrue(l.contains(b.centerDb[i] - b.halfWidthDb)) }
        }
        // and it is the union of the two sides' own ranges
        assertEquals(ChartRange.shared(ChartRange.auto(lines(left), listOf(band(left))), ChartRange.auto(lines(right), listOf(band(right)))), l)
        // a mono curve keeps its own auto range
        val w = world(); r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        assertNull("a mono chart fits its own data", chartOf(r).yRange)
        // the sides are chips, one each with its own count
        r = rig(); r.screen.bind(CurvesState(ss, "Living Room", outcome = { left }, outcomeRight = { right }), actions(r.log)); r.screen.openNode("curve-1")
        assertEquals(listOf("chip-0", "chip-1"), tags(r.shell.root) { it.startsWith("chip-") })
        assertTrue(plainTexts(ShotKit.tagged(r.shell.root, "chip-0")).toString(), plainTexts(ShotKit.tagged(r.shell.root, "chip-0")).single().matches(Regex("Left · \\d+ filters?")))
        click(r, "chip-1"); assertEquals(app.roomeq.android.engine.Side.R, r.screen.side)
    }

    /** One chart rule for every curve: measured, the dashed target and predicted with EQ in their fixed colours, and the goal band around the target in the fit range. */
    private fun assertTargetAndGoal(cv: CurveView, o: FitOutcome, k: Tokens.Scheme, who: String = "") {
        val g = cv.goal
        assertNotNull("goal band", g)
        assertEquals(o.flatnessDb, g!!.halfWidthDb, 0.0)
        val span = o.fitLowHz.isFinite() && o.fitHighHz.isFinite()
        val keep = o.freqHz.indices.filter { !span || (o.freqHz[it] >= o.fitLowHz && o.freqHz[it] <= o.fitHighHz) }   // the band is drawn inside the fit range
        assertTrue(keep.isNotEmpty())
        assertTrue(DoubleArray(keep.size) { o.targetDb[keep[it]] }.contentEquals(g.centerDb)); assertTrue(DoubleArray(keep.size) { o.freqHz[keep[it]] }.contentEquals(g.f))
        assertEquals("the goal is written as the fit settings write it", "±${Fmt.withUnit(FitSettingsForm.dbText(o.flatnessDb), "dB")} goal", g.label)
        if (span) assertEquals(o.fitLowHz to o.fitHighHz, cv.fitRange)
        val t = cv.series.singleOrNull { it.name == "${who}Target" }
        assertNotNull("target series", t)
        assertTrue(t!!.dashed); assertTrue(o.targetDb.contentEquals(t.db)); assertTrue(o.freqHz.contentEquals(t.f)); assertEquals(k.seriesTarget, t.color)
        val m = cv.series.singleOrNull { it.name == "${who}Measured" }; val p = cv.series.singleOrNull { it.name == "${who}Predicted with EQ" }
        assertNotNull(m); assertNotNull(p)
        assertEquals(k.seriesMeasured, m!!.color); assertEquals(k.seriesPredicted, p!!.color); assertTrue(o.smoothedDb.contentEquals(m.db))
        assertFalse(m.dashed); assertFalse(p.dashed)
        assertEquals("three series, no per-curve colour", 3, cv.series.size)
    }

    private fun targetAndGoal() {
        // mono curve and a refine pass of it
        val w = world()
        var r = rig(); val k = Tokens.of(r.a)
        r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2"); assertTargetAndGoal(chartOf(r), w.outcomes["curve-2"]!!, k)
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2-pass-1"); assertTargetAndGoal(chartOf(r), w.outcomes["curve-2-pass-1"]!!, k)
        // another curve of the session has the same colours
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-1"); assertTargetAndGoal(chartOf(r), w.outcomes["curve-1"]!!, k)
        // a saved session read back from its file: the curve is rebuilt from the stored fit
        val back = app.roomeq.android.engine.SessionFile.decode(app.roomeq.android.engine.SessionFile.encode(w.s)); back.syncTree()
        val shown = HashMap<String, FitOutcome>()
        for (id in listOf("curve-2", "curve-2-pass-1")) shown[id] = Retune.show(back, back.chosenFit(id)!!)
        r = rig(); r.screen.bind(CurvesState(back, "Living Room", outcome = { shown[it] }), actions(r.log)); r.screen.openNode("curve-2")
        assertTargetAndGoal(chartOf(r), shown["curve-2"]!!, k)
        r.screen.openNode("curve-2-pass-1"); assertTargetAndGoal(chartOf(r), shown["curve-2-pass-1"]!!, k)
        // stereo: Left and Right
        val (ss, so) = FakeSession.stereoSession()
        val left = so["fit-1"]!!; val right = so["fit-1:R"]!!
        r = rig(); r.screen.bind(CurvesState(ss, "Living Room", outcome = { left }, outcomeRight = { right }), actions(r.log)); r.screen.openNode("curve-1")
        assertTargetAndGoal(chartOf(r), left, k, "Left: ")
        r.screen.side = app.roomeq.android.engine.Side.R; r.screen.openNode("curve-1")
        assertTargetAndGoal(chartOf(r), right, k, "Right: ")
    }
}
