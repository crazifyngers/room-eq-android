package app.roomeq.android.ui

import android.app.Activity
import android.view.View
import android.widget.Button
import android.widget.TextView
import app.roomeq.android.core.target.BuiltInTargets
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
import app.roomeq.android.engine.syncTree
import app.roomeq.android.ma.HighPass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Curves screens (tree, node detail, every sheet) in light and dark, and that taps reach their callbacks. */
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

    private fun rig(): Rig {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val ui = Ui(a); val shell = Shell(a, ui)
        shell.header("Living Room", "Session 2:05 PM", "volume 85 % · high-pass 30 Hz 24 dB · other EQ off")
        val screen = CurvesScreen(a, ui, shell)
        return Rig(a, ui, shell, screen, ArrayList())
    }

    private fun actions(log: MutableList<String>) = CurvesActions(
        addCurve = { n, t -> log += "add:$n:${t != null}" }, pickCurveFile = { log += "pick" }, fitAgain = { id, s -> log += "fit:$id:${s.maxFilters}" },
        chooseOption = { id, k -> log += "choose:$id:$k" }, apply = { id, k -> log += "apply:$id:$k" }, refine = { id, c -> log += "refine:$id:${c.maxNewFilters}:${c.mainSeatOnly}" },
        cancelFit = { log += "cancel" }, useBestSoFar = { log += "best" }, undo = { log += "undo" }, reenableOtherEq = { log += "reenable" },
        savePreset = { log += "preset:$it" }, restoreCondition = { log += "restore:$it" }, onNodeChanged = { log += "node:$it" },
        settingsChanged = { id, s -> log += "settings:$id:${s.maxFilters}" }, renameCurve = { id, n -> log += "rename:$id:$n" }, deleteCurve = { log += "delete-curve:$it" }, deletePass = { log += "delete-pass:$it" },
    )

    private fun state(w: World, canUndo: Boolean = true, reenable: Boolean = true, fitting: String? = null, fittingNode: String? = null, block: RefineBlock? = null, shown: Map<String, String> = emptyMap(), outcomes: Map<String, FitOutcome> = w.outcomes, facts: ApplyFacts = ApplyFacts("30 Hz 24 dB", "kept", "Parametric EQ (user)", "off", "kept")) = CurvesState(
        w.s, "Living Room", outcome = { outcomes[it] }, shownOption = { shown[it] }, fitProgressText = fitting, fittingNodeId = fittingNode, canUndo = canUndo, undoBeforeMs = if (canUndo) UNDO_AT else null, reenableOffered = reenable,
        otherEqLine = "Other EQ: switched off (1 filter) · limiter kept", highPassNote = "30 Hz high-pass", refineBlock = block,
        applyFacts = { facts },
    )

    private val removing = ApplyFacts("30 Hz 24 dB", "kept", "Parametric EQ (user)", "off", "kept",
        removes = listOf("Parametric EQ, 3 bands (user)", "Tone control: bass +2 dB, treble -1 dB"))

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the apply sheet lists the filters it removes and says Undo brings them back`() {
        val w = world(); val r = rig(); r.screen.bind(state(w, facts = removing), actions(r.log)); r.screen.openNode("curve-2")
        val sh = r.screen.applySheet("curve-2")
        val t = texts(sh.root).map { it.replace('\u00A0', ' ') }
        assertTrue(t.toString(), t.contains("Other EQ removed") && t.contains("2 filters"))
        assertTrue(t.toString(), t.any { it.contains("Parametric EQ, 3 bands (user)") && it.contains("Tone control") && it.contains("Undo puts them back") })
        assertFalse("the plain 'stays as it is' other-EQ row is replaced", ShotKit.findAll(sh.root, { it.tag == "apply-row-oeq" }).isNotEmpty())
        // nothing to remove: no such row
        val r2 = rig(); r2.screen.bind(state(w), actions(r2.log)); r2.screen.openNode("curve-2")
        assertTrue(ShotKit.findAll(r2.screen.applySheet("curve-2").root, { it.tag == "apply-row-removed" }).isEmpty())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the filter table keeps its Type column when every filter is a peak, and the apply lines name the type`() {
        val w = world()
        val st = Fake.settings.copy(allowLowShelf = false, allowHighShelf = false)
        val o = Retune.fit(w.s, FitParams(st, listOf(0, 1, 2)))
        assertTrue("all peaks: " + o.bands.map { it.type }, o.bands.isNotEmpty() && o.bands.all { it.type == app.roomeq.android.core.fit.BandType.PEAK })
        val r = rig(); r.screen.bind(state(w, outcomes = w.outcomes + ("curve-2" to o)), actions(r.log)); r.screen.openNode("curve-2")
        ShotKit.layout(r.shell.root, r.a.resources.displayMetrics.widthPixels, r.a.resources.displayMetrics.heightPixels)
        val table = ShotKit.tagged(r.shell.root, "filters")
        val cells = texts(table).map { it.replace('\u00A0', ' ') }
        assertEquals(listOf("Type", "Hz", "Gain dB", "Q"), cells.take(4))
        assertEquals(o.bands.size, cells.drop(4).chunked(4).count { it[0] == "Peak" })
        // the Apply diff names the type of a peak too
        assertTrue(app.roomeq.android.ui.ApplyDiff.band(app.roomeq.android.core.fit.Band(app.roomeq.android.core.fit.BandType.PEAK, 63.0, 3.0, 2.0)).startsWith("Peak"))
    }

    private fun bar(r: Rig) = r.shell.bar(listOf(BarItem("measure", "Measure", "◉", "✓"), BarItem("results", "Results", "▤", "1", Tone.WARN),
        BarItem("eq", "EQ", "≋", r.screen.badge()?.first, r.screen.badge()?.second ?: Tone.OK)), "eq") {}

    private fun shot(r: Rig, name: String, tag: String) { bar(r); r.shell.show(); ShotKit.screen(r.a, r.shell, "curves-$name", tag); ShotKit.full(r.a, r.shell, "curves-$name", tag) }
    private fun sheetShot(r: Rig, sheet: Sheet, name: String, tag: String) { r.shell.show(); ShotKit.sheet(r.a, r.shell, sheet, "curves-sheet-$name", tag) }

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
        val picked = "picked_" + o2.picks.keys.sorted().first { n -> n >= 1 && app.roomeq.android.engine.FitChoices.toggle(o2).none { it.bands.size == n } }
        r = rig(); r.screen.bind(state(w, shown = mapOf("curve-2" to picked)), actions(r.log)); r.screen.openNode("curve-2"); shot(r, "node-picked", tag)
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2-pass-1"); shot(r, "node-pass", tag)
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-3"); shot(r, "node-unfitted", tag)
        r = rig(); r.screen.bind(state(w, fitting = "Fitting: peaks only, 6 of 10 filters · 0:42", fittingNode = "curve-3"), actions(r.log)); r.screen.openNode("curve-3"); shot(r, "node-fitting", tag)
        r = rig(); r.screen.bind(state(w, fitting = "Fitting: peaks only, 6 of 10 filters · 0:42", fittingNode = "curve-2"), actions(r.log)); r.screen.openNode("curve-2"); shot(r, "node-refitting", tag)

        // sheets
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.addCurveSheet("B&K"), "add-curve", tag)
        r.screen.imported["My room curve"] = "20 -3\n20000 -6\n"
        sheetShot(r, r.screen.addCurveSheet("My room curve"), "add-curve-imported", tag); r.screen.imported.clear()
        sheetShot(r, r.screen.compareSheet(), "compare", tag)
        sheetShot(r, r.screen.fitSettingsSheet("curve-2"), "fit-settings", tag)
        sheetShot(r, r.screen.refineSheet("curve-2"), "refine", tag)
        val block = RefineBlock("The volume is 60 %, the session was measured at 85 %. The speaker's other EQ is on (1 filter). Restore the session's conditions before measuring.",
            listOf(RestoreAction("VOLUME", "Restore volume to 85 %"), RestoreAction("OTHER_EQ", "Switch other EQ off again")))
        r = rig(); r.screen.bind(state(w, block = block), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.refineSheet("curve-2"), "refine-blocked", tag)
        sheetShot(r, r.screen.applySheet("curve-2"), "apply", tag)
        r = rig(); r.screen.bind(state(w, facts = removing), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.applySheet("curve-2"), "apply-removing", tag)
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.menuSheet("curve-2"), "menu", tag)
        r = rig(); r.screen.bind(state(w, canUndo = false, reenable = false), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.menuSheet("curve-2"), "menu-minimal", tag)
        sheetShot(r, r.screen.countsSheet("curve-2"), "counts", tag)
        pairShots(tag)
    }

    /** Curve detail of an Individual pair: the Left and the Right chart on one level range, and the Compare-curves sheet with every curve in its own colour. */
    private fun pairShots(tag: String) {
        val (ss, so) = FakeSession.stereoSession()
        val left = so["fit-1"]!!; val right = so["fit-1:R"]!!
        var r = rig(); r.screen.bind(CurvesState(ss, "Living Room", outcome = { left }, outcomeRight = { right }, highPassNote = "30 Hz high-pass"), actions(r.log)); r.screen.openNode("curve-1")
        shot(r, "pair-left", tag)
        r.screen.side = app.roomeq.android.engine.Side.R; r.screen.openNode("curve-1"); shot(r, "pair-right", tag)
        val w = world(); r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        sheetShot(r, r.screen.compareSheet(), "compare-colours", tag)
    }

    // ------------------------------------------------------------------------------------------------------------ taps

    private fun click(r: Rig, tag: String) {
        ShotKit.layout(r.shell.root, r.a.resources.displayMetrics.widthPixels, r.a.resources.displayMetrics.heightPixels)
        ShotKit.tagged(r.shell.root, tag).performClick()
    }
    /** The one ⋯ menu of the open curve (the header's, built by the activity) as this screen alone builds it. */
    private fun openMenu(r: Rig): Sheet = r.screen.menuSheet(r.screen.openNodeId!!).show().also { r.screen.lastSheet = it }
    private fun clickIn(sheet: Sheet, tag: String) = ShotKit.tagged(sheet.root, tag).performClick()
    private fun tags(v: View, pred: (String) -> Boolean) = ShotKit.findAll(v, { (it.tag as? String)?.let(pred) == true }).map { it.tag as String }
    private fun texts(v: View) = ShotKit.findAll(v, { it is TextView }).map { (it as TextView).text.toString() }

    // ------------------------------------------------------------------------------------------------------------ target and goal band

    private fun chartOf(r: Rig): CurveView = ShotKit.tagged(r.shell.root, "chart") as CurveView

    /** The chart of a fitted curve carries the dashed target series and the goal band around it, from the outcome's own numbers. */
    private fun rangeCases() {
        val (ss, so) = FakeSession.stereoSession()
        val left = so["fit-1"]!!; val right = so["fit-1:R"]!!
        fun lines(o: FitOutcome) = listOf(ChartRange.Line(o.freqHz, o.smoothedDb), ChartRange.Line(o.freqHz, o.predictedDb), ChartRange.Line(o.freqHz, o.targetDb))
        fun band(o: FitOutcome) = ChartRange.Band(o.freqHz, o.targetDb, o.flatnessDb)
        var r = rig(); r.screen.bind(CurvesState(ss, "Living Room", outcome = { left }, outcomeRight = { right }, highPassNote = "30 Hz high-pass"), actions(r.log)); r.screen.openNode("curve-1")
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
    }

    private fun assertTargetAndGoal(cv: CurveView, o: FitOutcome, who: String = "") {
        val g = cv.goal
        assertNotNull("goal band", g)
        assertEquals(o.flatnessDb, g!!.halfWidthDb, 0.0)
        assertTrue(o.targetDb.contentEquals(g.centerDb)); assertTrue(o.freqHz.contentEquals(g.f))
        assertTrue(g.label, g.label.startsWith("Goal band (±"))
        val t = cv.series.singleOrNull { it.name == "${who}target" }
        assertNotNull("target series", t)
        assertTrue(t!!.dashed); assertTrue(o.targetDb.contentEquals(t.db)); assertTrue(o.freqHz.contentEquals(t.f))
        assertNotNull(cv.series.singleOrNull { it.name == "${who}measured" }); assertNotNull(cv.series.singleOrNull { it.name == "${who}predicted with this fit" })
    }

    private fun targetAndGoal() {
        // mono curve and a refine pass of it
        val w = world()
        var r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2"); assertTargetAndGoal(chartOf(r), w.outcomes["curve-2"]!!)
        val cap = texts(r.shell.root).map { it.replace('\u00A0', ' ') }.single { it.startsWith("Measured (dashed)") }
        assertTrue(cap, cap.contains("target (dashed)") && cap.contains("goal band (± ") && listOf("gray", "grey", "green", "blue", "orange").none { cap.lowercase().contains(it) })
        r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2-pass-1"); assertTargetAndGoal(chartOf(r), w.outcomes["curve-2-pass-1"]!!)
        // a saved session read back from its file: the curve is rebuilt from the stored fit
        val back = app.roomeq.android.engine.SessionFile.decode(app.roomeq.android.engine.SessionFile.encode(w.s)); back.syncTree()
        val shown = HashMap<String, FitOutcome>()
        for (id in listOf("curve-2", "curve-2-pass-1")) shown[id] = app.roomeq.android.engine.Retune.show(back, back.chosenFit(id)!!)
        r = rig(); r.screen.bind(CurvesState(back, "Living Room", outcome = { shown[it] }, highPassNote = "30 Hz high-pass"), actions(r.log)); r.screen.openNode("curve-2")
        assertTargetAndGoal(chartOf(r), shown["curve-2"]!!)
        r.screen.openNode("curve-2-pass-1"); assertTargetAndGoal(chartOf(r), shown["curve-2-pass-1"]!!)
        // stereo: Left and Right
        val (ss, so) = FakeSession.stereoSession()
        val left = so["fit-1"]!!; val right = so["fit-1:R"]!!
        r = rig(); r.screen.bind(CurvesState(ss, "Living Room", outcome = { left }, outcomeRight = { right }, highPassNote = "30 Hz high-pass"), actions(r.log)); r.screen.openNode("curve-1")
        assertTargetAndGoal(chartOf(r), left, "Left: ")
        r.screen.side = app.roomeq.android.engine.Side.R; r.screen.openNode("curve-1")
        assertTargetAndGoal(chartOf(r), right, "Right: ")
    }

    private fun tapTests() {
        val w = world()
        val r = rig(); r.screen.bind(state(w), actions(r.log)); bar(r); r.shell.show()
        // tree rows
        val t = texts(r.shell.root)
        assertTrue(t.toString(), t.contains("Raw sweeps")); assertTrue(t.any { it.endsWith("shared by every curve below") && !it.contains("spot") })
        assertTrue(t.any { it.startsWith("Fit: ") && it.contains(" filter") && it.contains("dB") })
        assertTrue(t.contains("Not fitted yet · set up the fit"))
        assertFalse("no On speaker pill in the tree", t.contains("On speaker")); assertTrue("the tree row still says what is on the speaker: $t", t.any { (it.contains("Applied ") || it.contains("Applied: ")) && it.contains(" filter") })
        assertTrue(t.contains("└ Refine pass 1")); assertTrue(t.any { it.startsWith("with this fit on · ") })
        assertTrue(t.contains("Compare curves")); assertTrue(t.contains("+ Add a curve"))
        // the "On the speaker now" card comes first: the applied pass, with Undo (the speaker has an undo entry)
        assertTrue(t.toString(), t.contains("On the speaker now")); assertTrue(t.toString(), t.indexOf("On the speaker now") < t.indexOf("Measurement"))
        assertEquals(1, tags(r.shell.root) { it == "eq-on-speaker" }.size)
        assertTrue(texts(ShotKit.tagged(r.shell.root, "eq-on-speaker")).toString(), texts(ShotKit.tagged(r.shell.root, "eq-on-speaker")).contains("Harman · refine pass 1"))
        assertTrue(texts(ShotKit.tagged(r.shell.root, "eq-undo")).single().startsWith("Undo: back to before "))
        click(r, "eq-undo"); assertEquals("undo", r.log.last())
        // nothing applied from this session: no card and no Undo, with or without an undo entry (that entry is another session's: undone from the speaker page)
        run {
            val rn = rig(); rn.screen.bind(state(World(blank(), emptyMap()), canUndo = false), actions(rn.log)); rn.shell.show(); ShotKit.layout(rn.shell.root, rn.a.resources.displayMetrics.widthPixels, rn.a.resources.displayMetrics.heightPixels)
            assertTrue(tags(rn.shell.root) { it == "eq-on-speaker" || it == "eq-undo" }.isEmpty()); assertFalse(texts(rn.shell.root).contains("On the speaker now"))
            val ru = rig(); ru.screen.bind(state(World(blank(), emptyMap())), actions(ru.log)); ru.shell.show(); ShotKit.layout(ru.shell.root, ru.a.resources.displayMetrics.widthPixels, ru.a.resources.displayMetrics.heightPixels)
            assertTrue(tags(ru.shell.root) { it == "eq-on-speaker" || it == "eq-undo" }.isEmpty()); assertFalse(texts(ru.shell.root).contains("On the speaker now"))
            // this session's node is on the speaker but the last undo entry is not its apply: the card, no Undo
            val ro = rig(); ro.screen.bind(state(w).let { st -> CurvesState(st.session, st.speaker, outcome = st.outcome, canUndo = true, undoBeforeMs = UNDO_AT, undoIsApplyOf = { false }) }, actions(ro.log)); ro.shell.show(); ShotKit.layout(ro.shell.root, ro.a.resources.displayMetrics.widthPixels, ro.a.resources.displayMetrics.heightPixels)
            assertEquals(1, tags(ro.shell.root) { it == "eq-on-speaker" }.size); assertTrue(tags(ro.shell.root) { it == "eq-undo" }.isEmpty())
        }
        // row -> node -> tree (the way back is the header's ‹, wired by the activity: SessionActivity tests)
        click(r, "node-curve-2"); assertEquals("curve-2", r.screen.openNodeId); assertEquals("node:curve-2", r.log.last())
        assertEquals("Harman", r.screen.nodeName("curve-2")); assertTrue("the name is in the header now", tags(r.shell.root) { it == "node-name" || it == "back" || it == "menu" }.isEmpty())
        assertTrue(texts(r.shell.root).contains("Other EQ: switched off (1 filter) · limiter kept"))
        assertTrue(texts(r.shell.root).any { it.replace('\u00A0', ' ').startsWith("Measured (dashed) · predicted with this fit and the 30 Hz high-pass (solid)") })
        assertTrue(texts(r.shell.root).map { it.replace('\u00A0', ' ') }.any { Regex("\\d+ filters? · boost up to 3 dB per filter · combined never above 0 dB · listed low to high").matches(it) })
        assertTrue(texts(r.shell.root).contains("Apply to Living Room"))
        r.screen.showTree(); assertNull(r.screen.openNodeId); assertEquals("node:null", r.log.last())
        // pass node: named under its curve, footer names the curve
        click(r, "node-curve-2-pass-1"); assertEquals("Harman · refine pass 1", r.screen.nodeName("curve-2-pass-1")); assertTrue(texts(r.shell.root).contains("Apply to Living Room"))
        r.screen.showTree()
        // seg buttons
        click(r, "node-curve-2")
        click(r, "seg-0"); assertEquals("choose:curve-2:accurate", r.log.last())
        click(r, "seg-1"); assertTrue(r.log.last(), r.log.last().startsWith("choose:curve-2:peaks_"))
        // the nodes re-bind keeps the open node
        r.screen.bind(state(w), actions(r.log)); assertEquals("curve-2", r.screen.openNodeId)
        // a rebind with a shown choice marks it
        r.screen.bind(state(w, shown = mapOf("curve-2" to "accurate")), actions(r.log)); assertEquals("curve-2", r.screen.openNodeId)

        // sheets open from the detail: fit settings, refine, menu, apply
        click(r, "fit-settings"); assertTrue(r.screen.lastSheet!!.isShowing); assertNotNull(tags(r.screen.lastSheet!!.root) { it == "fit-again" }.firstOrNull()); r.screen.lastSheet!!.dismiss()
        // refine: settings first; nothing starts until Start refine, which hands back the settings
        val n0 = r.log.size
        click(r, "refine"); assertTrue(r.screen.lastSheet!!.isShowing); assertEquals("opening the refine sheet starts nothing", n0, r.log.size)
        clickIn(r.screen.lastSheet!!, "refine-new-filters-plus"); clickIn(r.screen.lastSheet!!, "refine-main")
        clickIn(r.screen.lastSheet!!, "start-refine"); assertEquals("refine:curve-2:1:true", r.log.last())
        var sh = openMenu(r); assertTrue(sh.isShowing)
        assertEquals(setOf("menu-compare", "menu-counts", "menu-reenable", "menu-preset", "menu-rename", "menu-delete-curve"), tags(sh.root) { it.startsWith("menu-") && !it.endsWith("-label") && it != "menu-group" }.toSet())
        assertFalse("Undo is the footer's button", texts(sh.root).any { it.contains("Undo") })
        clickIn(sh, "menu-reenable"); assertEquals("reenable", r.log.last())
        clickIn(openMenu(r), "menu-preset"); assertEquals("preset:curve-2", r.log.last())
        // the delete item is the last one and red; Export is a session item (added by the activity: SessionActivity tests)
        run {
            val m = openMenu(r)
            val items = tags(m.root) { it.startsWith("menu-") && !it.endsWith("-label") }
            assertEquals("menu-delete-curve", items.last())
            assertEquals(Pal.of(r.a).danger, (ShotKit.tagged(m.root, "menu-delete-curve-label") as TextView).currentTextColor)
            m.dismiss()
        }
        clickIn(openMenu(r), "menu-compare"); assertTrue(r.screen.lastSheet!!.root.tag == "sheet-compare"); r.screen.lastSheet!!.dismiss()
        clickIn(openMenu(r), "menu-counts"); assertTrue(r.screen.lastSheet!!.root.tag == "sheet-counts")
        run { // a row of the counts table picks that many filters
            val table = ShotKit.tagged(r.screen.lastSheet!!.root, "counts-table")
            val rows = ShotKit.findAll(table, { it.isClickable })
            assertTrue(rows.isNotEmpty()); val n0 = r.log.size
            rows.forEach { if (r.log.size == n0) it.performClick() }   // the "no EQ" row cannot be picked; the next ones can
            assertTrue(r.log.last(), r.log.last().startsWith("choose:curve-2:"))
        }
        // apply sheet (speaker not read): says so, lists what the curve writes and the rows that stay
        click(r, "apply"); sh = r.screen.lastSheet!!
        val f = texts(ShotKit.tagged(sh.root, "apply-diff")).map { it.replace('\u00A0', ' ') }
        assertTrue(f.toString(), f.contains("Fit") && f.contains("High-pass") && f.contains("Safety limiter") && f.any { it.startsWith("+ added ") })
        assertTrue(texts(sh.root).any { it.startsWith("The speaker could not be read just now") })
        clickIn(sh, "apply-confirm"); assertTrue(r.log.last(), r.log.last().startsWith("apply:curve-2:"))
        val before = r.log.size; click(r, "apply"); clickIn(r.screen.lastSheet!!, "apply-cancel"); assertEquals(before, r.log.size)   // Cancel calls nothing
        // menu hides Re-enable when not offered
        val r2 = rig(); r2.screen.bind(state(w, canUndo = false, reenable = false), actions(r2.log)); r2.screen.openNode("curve-2")
        val m = r2.screen.menuSheet("curve-2")
        assertEquals(setOf("menu-compare", "menu-counts", "menu-preset", "menu-rename", "menu-delete-curve"), tags(m.root) { it.startsWith("menu-") && !it.endsWith("-label") }.toSet())

        // tree: add a curve
        val r3 = rig(); r3.screen.bind(state(w), actions(r3.log)); bar(r3); r3.shell.show()
        click(r3, "add-curve"); var add = r3.screen.lastSheet!!; assertTrue(add.isShowing)
        assertFalse(ShotKit.tagged(add.root, "add-curve-confirm").isEnabled)
        val names = tags(add.root) { it.startsWith("opt-") }
        assertEquals(BuiltInTargets.all(48_000.0).map { "opt-${it.name}" } + "opt-import", names.filter { it != "opt-Fake" })
        clickIn(add, "opt-B&K"); assertTrue(ShotKit.tagged(add.root, "add-curve-confirm").isEnabled)
        clickIn(add, "add-curve-confirm"); assertEquals("add:B&K:false", r3.log.last())
        // import: the picker is called, the imported curve then comes back
        click(r3, "add-curve"); clickIn(r3.screen.lastSheet!!, "opt-import"); assertEquals("pick", r3.log.last())
        r3.screen.curveImported("My room curve", "20 -3\n20000 -6\n"); add = r3.screen.lastSheet!!
        assertTrue(ShotKit.tagged(add.root, "add-curve-confirm").isEnabled)
        clickIn(add, "add-curve-confirm"); assertEquals("add:My room curve:true", r3.log.last())
        // compare button
        click(r3, "compare"); assertEquals("sheet-compare", r3.screen.lastSheet!!.root.tag)
        // empty tree: only + Add a curve
        val r4 = rig(); r4.screen.bind(state(World(blank(), emptyMap())), actions(r4.log)); bar(r4); r4.shell.show()
        assertEquals(listOf("add-curve"), tags(r4.shell.root) { it.startsWith("node-") || it == "add-curve" || it == "compare" })
        // legacy: no add curve, no refine
        val r5 = rig(); r5.screen.bind(state(legacy()), actions(r5.log)); bar(r5); r5.shell.show()
        assertTrue(tags(r5.shell.root) { it == "add-curve" }.isEmpty()); assertTrue(tags(r5.shell.root) { it == "legacy-note" }.isNotEmpty())
        click(r5, "node-curve-1"); assertTrue(tags(r5.shell.root) { it == "refine" }.isEmpty()); assertTrue(tags(r5.shell.root) { it == "legacy-note" }.isNotEmpty())
        // unfitted curve: its settings, editable, and "Fit this curve" in the footer; opening it fits nothing; no chart, no Apply
        val beforeOpen = r.log.size
        r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-3")
        assertTrue(r.log.drop(beforeOpen).none { it.startsWith("fit:") })
        assertTrue(tags(r.shell.root) { it == "chart" || it == "apply" }.isEmpty())
        click(r, "set-max-filters-plus"); assertEquals("settings:curve-3:11", r.log.last())
        click(r, "fit-now"); assertEquals("fit:curve-3:11", r.log.last())
        // fitting: progress replaces the chart; buttons
        r.screen.bind(state(w, fitting = "Fitting: 3 of 10", fittingNode = "curve-2"), actions(r.log)); r.screen.openNode("curve-2")
        assertTrue(tags(r.shell.root) { it == "chart" }.isEmpty()); click(r, "best-so-far"); assertEquals("best", r.log.last()); click(r, "cancel-fit"); assertEquals("cancel", r.log.last())
        // refine block shows its message and Restore buttons, and disables the primary
        val blk = RefineBlock("The volume is 60 %.", listOf(RestoreAction("VOLUME", "Restore volume")))
        r.screen.bind(state(w, block = blk), actions(r.log)); r.screen.openNode("curve-2")
        val rs = r.screen.refineSheet("curve-2"); assertFalse(ShotKit.tagged(rs.root, "start-refine").isEnabled)
        clickIn(rs, "restore-VOLUME"); assertEquals("restore:VOLUME", r.log.last())
        // fit settings: "Fit with these settings" is quiet while nothing differs (a repeat is never the default), filled once a setting
        // changes, quiet again when it is put back; it fits either way
        val fs = r.screen.fitSettingsSheet("curve-2")
        val fit = ShotKit.tagged(fs.root, "fit-again") as android.widget.Button
        assertEquals("Fit with these settings", fit.text.toString())
        assertFalse("nothing changed: Fit with these settings is not filled", isFilled(fit, r.screen.pal.accent))
        val maxFilters = ShotKit.find(fs.root) { it is android.widget.EditText && it.text.toString() == "10" } as android.widget.EditText
        maxFilters.setText("11")
        assertTrue("a setting changed: Fit with these settings is filled", isFilled(fit, r.screen.pal.accent))
        maxFilters.setText("10")
        assertFalse("put back: quiet again", isFilled(fit, r.screen.pal.accent))
        clickIn(fs, "fit-again"); assertEquals("fit:curve-2:10", r.log.last())
        // a field that cannot be read counts as changed: the tap then says why
        val fs2 = r.screen.fitSettingsSheet("curve-2")
        (ShotKit.find(fs2.root) { it is android.widget.EditText && it.text.toString() == "10" } as android.widget.EditText).setText("")
        assertTrue(isFilled(ShotKit.tagged(fs2.root, "fit-again") as android.widget.Button, r.screen.pal.accent))
        // a change to the boost limit alone counts too (it was once missing from the watched fields), and putting it back quiets the button
        val fs3 = r.screen.fitSettingsSheet("curve-2")
        val fit3 = ShotKit.tagged(fs3.root, "fit-again") as android.widget.Button
        val boost = fieldAfter(fs3.root, "Largest boost of one filter (dB, above 0)")
        assertFalse(isFilled(fit3, r.screen.pal.accent))
        val boostWas = boost.text.toString()
        boost.setText("4.5")
        assertTrue("only the boost limit changed: Fit with these settings is filled", isFilled(fit3, r.screen.pal.accent))
        boost.setText(boostWas)
        assertFalse("boost limit put back: quiet again", isFilled(fit3, r.screen.pal.accent))
        // a main-spot weight outside 1 to 3 says so in words, not Kotlin's "Failed requirement."
        val fs4 = r.screen.fitSettingsSheet("curve-2")
        fieldAfter(fs4.root, "Main spot weight (1 to 3)").setText("5")
        clickIn(fs4, "fit-again")
        val msg = (ShotKit.tagged(fs4.root, "fit-error") as android.widget.TextView).text.toString()
        assertFalse(msg, "Failed requirement" in msg)
        assertTrue(msg, "Main spot weight" in msg && "1 to 3" in msg)
        // an unfitted curve's sheet: "Save settings" is the expected step, filled
        val unfitted = r.screen.fitSettingsSheet("curve-2", fitNow = false)
        assertEquals("Save settings", (ShotKit.tagged(unfitted.root, "fit-again") as android.widget.Button).text.toString())
        assertTrue(isFilled(ShotKit.tagged(unfitted.root, "fit-again") as android.widget.Button, r.screen.pal.accent))
    }

    /** The EditText that follows the label [text] in its parent (the form's fields are a label, then the field). */
    private fun fieldAfter(root: android.view.View, text: String): android.widget.EditText {
        val label = ShotKit.find(root) { it is android.widget.TextView && it !is android.widget.EditText && it.text.toString() == text }!!
        val parent = label.parent as android.view.ViewGroup
        return parent.getChildAt(parent.indexOfChild(label) + 1) as android.widget.EditText
    }

    /** The rounded rectangle a sheet button is drawn with (Buttons.style / Buttons.danger: a ripple over a state list, the enabled look is state 1). */
    private fun shape(b: android.widget.Button): android.graphics.drawable.GradientDrawable =
        (((b.background as android.graphics.drawable.RippleDrawable).getDrawable(0) as android.graphics.drawable.StateListDrawable).getStateDrawable(1)) as android.graphics.drawable.GradientDrawable

    /** A sheet button is filled when its shape is the accent colour. */
    private fun isFilled(b: android.widget.Button, accent: Int): Boolean = shape(b).color?.defaultColor == accent

    /** A red outline button: not filled with the accent or the danger colour, its text the danger colour. */
    private fun isRedOutline(b: android.widget.Button, pal: Pal): Boolean =
        !isFilled(b, pal.accent) && shape(b).color?.defaultColor != pal.danger && b.textColors.defaultColor == pal.danger

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the delete sheets show a red outline Delete and a quiet Keep, and no filled button`() {
        val w = world(); val r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        val pal = r.screen.pal
        listOf(r.screen.deleteCurveSheet("curve-2") to "delete", r.screen.deletePassesSheet("curve-2") to "delete-all", r.screen.deletePassSheet("curve-2-pass-1") to "delete").forEach { (sh, tag) ->
            val del = ShotKit.tagged(sh.root, tag) as android.widget.Button; val keep = ShotKit.tagged(sh.root, "keep") as android.widget.Button
            assertTrue("${del.text} is a red outline", isRedOutline(del, pal))
            assertFalse("Keep is quiet", isFilled(keep, pal.accent)); assertFalse("Keep is not red", isRedOutline(keep, pal))
        }
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun `the apply sheet fills Apply and keeps Cancel quiet`() {
        val w = world(); val r = rig(); r.screen.bind(state(w), actions(r.log)); r.screen.openNode("curve-2")
        val sh = r.screen.applySheet("curve-2"); val pal = r.screen.pal
        assertTrue(isFilled(ShotKit.tagged(sh.root, "apply-confirm") as android.widget.Button, pal.accent))
        assertFalse(isFilled(ShotKit.tagged(sh.root, "apply-cancel") as android.widget.Button, pal.accent))
    }
}
