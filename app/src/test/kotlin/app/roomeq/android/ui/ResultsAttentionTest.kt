package app.roomeq.android.ui

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.Distortion
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.SessionMath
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * The Results screen's "Needs attention" block above the tabs, the tappable Quality rows, the pinned "Fit a curve" button and the
 * distortion row that says the bass H2 exemption itself. Screenshots go to app/build/screenshots-0.2.9/{light,dark}/results-attn-*.png.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ResultsAttentionTest {
    private val rangeHz = SessionMath.rangeHz(Fake.cal)
    private val light = "w412dp-h915dp-notnight-420dpi"

    private class Rig(val a: Activity) {
        val ui = Ui(a)
        val shell = Shell(a, ui)
        val screen = ResultsScreen(a, ui)
        var volumeTaps = 0
        var fitTaps = 0
        val sideTaps = ArrayList<Int>()
        var volumeText = ResultsActions.VOLUME_GO
        /** Like the activity: the footer holds the "Fit a curve" button that calls ResultsActions.onFitCurve. */
        fun show(state: ResultsState, tab: Int, spot: Int, name: String? = null, tag: String = "light") {
            screen.tab = tab; screen.spot = spot
            val acts = ResultsActions(onVolume = { volumeTaps++ }, onSide = { sideTaps += it }, onFitCurve = { fitTaps++ }, volumeText = volumeText)
            screen.bind(state, acts)
            shell.footer(shell.footerButton("Fit a curve") { acts.onFitCurve?.invoke() }.apply { this.tag = "fit-a-curve" })
            shell.header("Living Room", null, "volume 85 % · high-pass 30 Hz 24 dB · other EQ off")
            val b = screen.badge()
            shell.bar(listOf(BarItem("measure", "Measure", "◉", "✓"), BarItem("results", "Results", "▤", b?.first, b?.second ?: Tone.OK), BarItem("eq", "EQ", "≋")), "results") {}
            shell.show()
            if (name != null) ShotKit.screen(a, shell, name, tag)
        }
    }

    private fun rig() = Rig(Robolectric.buildActivity(Activity::class.java).setup().get())
    private fun state(ps: List<PositionResult>, comp: CompressionResult? = null, settings: app.roomeq.android.engine.SessionSettings = Fake.settings) =
        ResultsState(ps, settings, rangeHz, "Living Room", SessionMath.combine(ps, settings, Fake.cal), null, comp?.let { CompressionCheck(it, null, null) }, null, emptyList())

    /** Red (very low SNR) and amber (compression found) findings. */
    private fun flagged() = state(Fake.lowSnrPositions, Fake.compFlagged())
    /** Nothing red or amber: one spot, no settings (so no SNR or volume checks), compression OK. */
    private fun clean() = ResultsState(Fake.positions.take(1), null, rangeHz, "Living Room", null, null, CompressionCheck(Fake.compOk(), null, null), null, emptyList())
    /** Loose distortion limits: no harmonic over its limit (the SNR findings of the fixture stay). */
    private fun loose() = state(Fake.positions, Fake.compOk(), Fake.settings.copy(distH2Pct = 30.0, distH3Pct = 30.0, distH45Pct = 30.0))
    /** H2 over its 3 % limit below 200 Hz, but only a note; H3 and H4/H5 loose: the green "No distortion warning" row with the exemption sentence. */
    private fun h2Over() = state(Fake.positions, Fake.compOk(), Fake.settings.copy(distH3Pct = 30.0, distH45Pct = 30.0))

    private fun tagged(r: Rig, prefix: String) = ShotKit.findAll(r.ui.root, { (it.tag as? String)?.startsWith(prefix) == true })
    private fun tap(r: Rig, tag: String) { ShotKit.layout(r.shell.root, r.a.resources.displayMetrics.widthPixels, r.a.resources.displayMetrics.heightPixels); ShotKit.tagged(r.shell.root, tag).performClick() }
    private fun texts(v: View): List<String> = (if (v is TextView) listOf(v.text.toString()) else emptyList()) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { texts(g.getChildAt(it)) } } ?: emptyList())
    private fun all(r: Rig) = texts(r.ui.root).joinToString("\n")
    /** An item's title: the bold lead of its one line (\"Compression found\", \"Right: Clipping\"). */
    private fun itemTitle(v: View): String {
        val tv = ShotKit.find(v) { it is TextView } as TextView
        val sp = tv.text as android.text.Spanned
        val b = sp.getSpans(0, sp.length, android.text.style.StyleSpan::class.java).first()
        return sp.subSequence(0, sp.getSpanEnd(b)).toString().removeSuffix(":")
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun attentionBlockShowsRedThenAmberAboveTheTabsOnEveryTab() {
        val r = rig()
        for (t in 0..3) {
            r.show(flagged(), t, 0)
            val boxes = tagged(r, "attention-box-")
            assertEquals("tab $t: one amber card", 1, boxes.size)
            val title = tagged(r, "attention-title"); assertEquals(1, title.size)
            val n = tagged(r, "attention-item-").size
            assertEquals("$n things to look at", (title[0] as TextView).text.toString())
            assertTrue("the heading sits in the card", ((title[0].parent as View).parent as View) === boxes[0])
            val col = r.ui.col
            val idxBox = col.indexOfChild(boxes[0]); val idxTabs = (0 until col.childCount).first { col.getChildAt(it) is app.roomeq.android.ui.kit.SegmentedControl }
            assertTrue("tab $t: card above the segments", idxBox in 0 until idxTabs)
        }
        val items = tagged(r, "attention-item-")
        val titles = items.map { itemTitle(it) }
        println("attention items: $titles")
        assertTrue(titles.first().startsWith("Very low SNR"))               // red first
        assertTrue(titles.contains("Compression found"))                     // the title that already exists, not a new one
        val block = tagged(r, "attention-box-").joinToString("\n") { texts(it).joinToString("\n") }
        assertFalse(block.contains("compresses at this volume")); assertFalse(block.contains("Turn down 6 dB"))
        // every item and button is a 48 dp tap target; text is at least 14 sp
        val dm = r.a.resources.displayMetrics
        r.shell.root.let { ShotKit.layout(it, dm.widthPixels, dm.heightPixels) }
        items.forEach { assertTrue("item ${it.tag} >= 48 dp", it.height >= r.a.dp(48)) }
        val sizes = items.flatMap { ShotKit.findAll(it, { v -> v is TextView }) }.map { (it as TextView).textSize / dm.scaledDensity }
        assertTrue("text >= 14 sp: $sizes", sizes.all { it >= 13.99f })
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun attentionBlockIsAbsentForACleanSession() {
        val r = rig()
        for (t in 0..3) { r.show(clean(), t, 0); assertTrue("tab $t", tagged(r, "attention-").isEmpty()); assertFalse(all(r).contains("to look at")) }
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun attentionBlockDoesNotChangeWithTheChip() {
        val r = rig()
        r.show(flagged(), 0, 0); val all0 = tagged(r, "attention-item-").map { texts(it).first() }
        r.show(flagged(), 0, 2); assertEquals(all0, tagged(r, "attention-item-").map { texts(it).first() })
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun tapOnAnItemGoesToItsTabOrSpot() {
        val r = rig()
        r.show(flagged(), 0, 0)
        val items = tagged(r, "attention-item-"); val titles = items.map { itemTitle(it) }
        // compression: its tab, chips untouched
        tap(r, "attention-item-${titles.indexOf("Compression found")}")
        assertEquals(3, r.screen.tab)
        // the block is still there on the new tab
        assertTrue(tagged(r, "attention-box-").isNotEmpty())
        // the SNR finding names all three spots: Quality tab, all spots
        r.show(flagged(), 0, 2)
        tap(r, "attention-item-0")
        assertEquals(1, r.screen.tab); assertEquals(0, r.screen.spot)
        // the default fixture: print what it reports (the spot-specific finding is checked below if there is one)
        val one = state(Fake.positions, Fake.compOk())
        r.show(one, 0, 0)
        val rows = tagged(r, "attention-item-").map { it.tag as String to itemTitle(it) }
        println("default fixture items: $rows")
        val vol = rows.first { it.second == "Turn the volume down" }.first
        tap(r, vol); println("after tapping the volume item: tab ${r.screen.tab} spot ${r.screen.spot}")
        assertEquals(1, r.screen.tab)
        // a finding that names one spot selects that spot's chip on the Quality tab
        r.show(state(Fake.positions.mapIndexed { i, p -> if (i == 2) p.copy(clippedSamples = 12) else p }, Fake.compOk()), 0, 0)
        val clip = tagged(r, "attention-item-").first { itemTitle(it) == "Clipping" }
        tap(r, clip.tag as String)
        assertEquals(1, r.screen.tab); assertEquals(3, r.screen.spot)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun compressionItemHasTheVolumeButton() {
        val r = rig()
        r.show(flagged(), 0, 0)
        val btn = tagged(r, "attention-volume-")
        assertEquals("one button for the volume and compression findings together", 1, btn.size)
        assertEquals("Go to the volume control", (btn[0] as TextView).text.toString())
        tap(r, btn[0].tag as String); assertEquals(1, r.volumeTaps)
        val dm = r.a.resources.displayMetrics
        assertTrue(btn[0].height >= r.a.dp(48))
        // no callback: no button
        r.screen.bind(flagged(), ResultsActions(null)); assertTrue(tagged(r, "attention-volume-").isEmpty())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun theVolumeButtonSaysWhatItDoesOnceTheVolumeIsFixed() {
        val r = rig()
        r.show(flagged(), 0, 0)
        assertEquals("Go to the volume control", (tagged(r, "attention-volume-")[0] as TextView).text.toString())
        // a spot has been kept: the host starts a new session instead, and the buttons say so
        r.volumeText = ResultsActions.VOLUME_NEW_SESSION
        r.show(flagged(), 0, 0)
        val b = tagged(r, "attention-volume-")
        assertEquals(1, b.size); assertEquals("New session at a lower volume", (b[0] as TextView).text.toString())
        tap(r, b[0].tag as String); assertEquals(1, r.volumeTaps)
        r.show(flagged(), 1, 0)
        assertEquals("New session at a lower volume", (tagged(r, "go-volume")[0] as TextView).text.toString())
        assertFalse(all(r).contains("Go to the volume control"))
    }

    /** Individual stereo: the Left chip is selected and Left is clean; the Right side's spots are the flagged ones. */
    private fun individual(sel: Int, left: ResultsState, right: ResultsState): ResultsState =
        (if (sel == 1) right else left).let { cur ->
            ResultsState(cur.positions, cur.settings, rangeHz, "Living Room", cur.combined, null, cur.compression, null, emptyList(), sideChips = true, sideSel = sel,
                sideStates = listOf("Left" to left, "Right" to right))
        }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun individualNeedsAttentionCoversBothSidesWhicheverChipIsSelected() {
        val r = rig()
        for (sel in 0..2) {
            r.show(individual(sel, clean(), flagged()), 0, 0)
            val items = tagged(r, "attention-item-").map { itemTitle(it) }
            assertTrue("chip $sel: the Right side's problems are listed: $items", items.isNotEmpty() && items.all { it.startsWith("Right: ") })
            assertTrue(items.toString(), items.any { it == "Right: Compression found" })
        }
        // and the other way round, and both sides at once
        r.show(individual(1, flagged(), clean()), 0, 0)
        assertTrue(tagged(r, "attention-item-").map { itemTitle(it) }.all { it.startsWith("Left: ") })
        r.show(individual(0, flagged(), flagged()), 0, 0)
        val both = tagged(r, "attention-item-").map { itemTitle(it) }
        assertTrue(both.toString(), both.any { it.startsWith("Left: ") } && both.any { it.startsWith("Right: ") })
        // nothing wrong on either side: no block
        r.show(individual(0, clean(), clean()), 0, 0); assertTrue(tagged(r, "attention-").isEmpty())
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun tapOnTheOtherSidesItemSwitchesToThatSideAndOpensItsTab() {
        val r = rig()
        r.show(individual(0, clean(), flagged()), 0, 0)
        val titles = tagged(r, "attention-item-").map { itemTitle(it) }
        tap(r, "attention-item-${titles.indexOf("Right: Compression found")}")
        assertEquals(listOf(1), r.sideTaps); assertEquals(3, r.screen.tab)
        // an item of the side already shown stays on this screen
        r.sideTaps.clear()
        r.show(individual(1, clean(), flagged()), 0, 0)
        tap(r, "attention-item-${tagged(r, "attention-item-").map { itemTitle(it) }.indexOf("Right: Compression found")}")
        assertTrue(r.sideTaps.isEmpty()); assertEquals(3, r.screen.tab)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun fitACurveFooterIsFilledAndCallsBack() {
        val r = rig()
        r.show(flagged(), 1, 0)
        val b = ShotKit.tagged(r.shell.root, "fit-a-curve") as android.widget.Button
        assertEquals("Fit a curve", b.text.toString())
        tap(r, "fit-a-curve"); assertEquals(1, r.fitTaps)
        // the actions carry the callback the activity wires
        var n = 0; ResultsActions(onFitCurve = { n++ }).onFitCurve!!.invoke(); assertEquals(1, n)
        assertNull(ResultsActions().onFitCurve)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun qualityRowWithTapHasChevronAndMinHeightAndPlainRowDoesNot() {
        val r = rig()
        r.show(flagged(), 1, 0)
        val dm = r.a.resources.displayMetrics
        ShotKit.layout(r.shell.root, dm.widthPixels, dm.heightPixels)
        val rows = tagged(r, "find-").filter { (it.tag as String).matches(Regex("find-\\d+")) }
        assertTrue(rows.size >= 2)
        val tappable = rows.filter { it.hasOnClickListeners() }; val plain = rows.filter { !it.hasOnClickListeners() }
        println("tappable ${tappable.map { texts(it) }} plain ${plain.map { texts(it) }}")
        assertTrue(tappable.isNotEmpty() && plain.isNotEmpty())
        // kit rows: a tappable one ends in a chevron icon and has a ripple; a plain one ends in its texts
        fun last(v: View) = (v as ViewGroup).getChildAt(v.childCount - 1)
        tappable.forEach { row ->
            assertTrue("chevron: ${texts(row)}", last(row) is android.widget.ImageView)
            assertTrue("48 dp: ${row.height}", row.height >= r.a.dp(48))
            assertTrue("ripple", row.background is android.graphics.drawable.RippleDrawable)
        }
        plain.forEach { row -> assertFalse("no chevron: ${texts(row)}", last(row) is android.widget.ImageView) }
        // a one-line row is centered in its 48 dp
        val card = RowCard(r.a, r.ui.pal)
        val one = card.finding(Tone.WARN, "Short", null, tag = "x", onClick = {})
        ShotKit.layout(card, dm.widthPixels, dm.heightPixels)
        assertTrue(one.height >= r.a.dp(48)); assertEquals("›", texts(one).last())
        val two = RowCard(r.a, r.ui.pal).finding(Tone.WARN, "Short", null, tag = "y")
        assertFalse(texts(two).contains("›"))
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun distortionRowSaysTheExemptionWhenH2IsOverItsLimit() {
        val r = rig()
        r.show(h2Over(), 2, 0)
        val txt = all(r)
        println("distortion: " + txt.lines().filter { it.contains("harmonic") || it.contains("distortion", true) })
        assertTrue(txt, txt.contains("No distortion warning"))
        assertTrue(txt, Regex("2nd harmonic max [0-9.]+.%.at .* \\(limit 3\\.0.%\\)\\.").containsMatchIn(txt))
        val hz = Distortion.H2_NOTE_BELOW_HZ.toInt(); val pct = Distortion.H2_BASS_WARN_PCT.toInt()
        assertTrue(txt, txt.contains("Below $hz\u00A0Hz the 2nd harmonic may pass its limit: it warns only above $pct\u00A0% or when it rises sharply with level."))
        assertTrue("the separate H2 note stays", txt.contains("Second harmonic (H2) note"))
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun distortionRowHasNoExemptionSentenceWithinTheLimit() {
        val r = rig()
        r.show(loose(), 2, 0)
        val txt = all(r)
        assertTrue(txt, txt.contains("No distortion warning"))
        assertFalse(txt, txt.contains("may pass its limit"))
        assertFalse(txt, txt.contains("Second harmonic (H2) note"))
    }

    // ---- the real activity: footer button and its tap

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun live(): SessionActivity {
        val i = Intent(RuntimeEnvironment.getApplication(), SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "up_living").putExtra("name", "Living Room")
        return Robolectric.buildActivity(SessionActivity::class.java, i).setup().get().also { settle() }
    }
    private fun has(v: View, tag: String) = ShotKit.find(v) { it.tag == tag } != null

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun activityFooterOpensTheAddCurveSheet() {
        val a = live()
        a.showScreen("results"); settle()
        assertFalse("nothing measured yet: no footer button", has(a.shellView.root, "fit-a-curve"))
        a.previewSession(Fake.liveSession(Fake.positions.take(2))); settle()
        a.showScreen("results"); settle()
        val b = ShotKit.tagged(a.shellView.root, "fit-a-curve") as android.widget.Button
        assertEquals("Fit a curve", b.text.toString()); assertTrue(b.isEnabled)
        b.performClick(); settle()
        assertEquals("eq", a.screenKey)
        assertNull(a.curvesScreen.openNodeId)
        // the Add a curve sheet is a kit sheet over the activity's content (a view overlay, not a dialog)
        val sheet = ShotKit.tagged(a.findViewById<ViewGroup>(android.R.id.content), "sheet-add-curve")
        assertTrue(texts(sheet).joinToString("|"), texts(sheet).any { it.contains("Add a curve", true) })
        assertTrue(ShotKit.find(sheet) { it.tag == "add-curve-confirm" } != null)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun activityVolumeButtonGoesToMeasureWhileTheConditionsAreEditable() {
        val a = live()   // no spot kept yet: volume, high-pass and other EQ can still be set on the Measure tab
        val acts = a.resultsTab.actions()
        assertEquals(ResultsActions.VOLUME_GO, acts.volumeText)
        acts.onVolume!!.invoke(); settle()
        assertEquals("measure", a.screenKey)
        // once a spot is kept the volume is fixed: the button says so and no longer goes to the Measure tab
        a.previewSession(Fake.liveSession(Fake.positions.take(2))); settle()
        assertEquals(ResultsActions.VOLUME_NEW_SESSION, a.resultsTab.actions().volumeText)
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun activityIndividualListsTheRightSidesProblemWhileLeftIsShown() {
        val (s, _) = FakeSession.stereoSession(withFit = false)
        val ps = s.positions.toList(); s.positions.clear()
        s.positions += ps.map { if (it.side == app.roomeq.android.engine.Side.R) it.copy(clippedSamples = 12) else it.copy(clippedSamples = 0) }   // a problem on the Right side only
        val a = live(); a.previewSession(s); settle()
        for (side in 0..2) {
            a.resultsSide = side; a.showScreen("results"); settle()
            val items = ShotKit.findAll(a.shellView.root, { (it.tag as? String)?.startsWith("attention-item-") == true }).map { itemTitle(it) }
            assertTrue("chip $side: $items", items.contains("Right: Clipping"))
            assertTrue("chip $side: every item names its side: $items", items.all { it.startsWith("Left: ") || it.startsWith("Right: ") })
            assertFalse("chip $side: Left has no clipping: $items", items.contains("Left: Clipping"))
        }
    }

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun activityVolumeButtonStartsANewSessionOnceASpotIsKept() {
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(2))); settle()
        a.showScreen("results"); settle()
        val btn = ShotKit.findAll(a.shellView.root, { (it.tag as? String)?.startsWith("attention-volume-") == true })
        assertTrue("the default fixture advises a lower volume", btn.isNotEmpty())
        assertEquals("New session at a lower volume", (btn[0] as TextView).text.toString())
        assertFalse(texts(a.shellView.root).joinToString("|").contains("Go to the volume control"))
    }

    // ---- screenshots

    @Test @Config(qualifiers = "w412dp-h915dp-notnight-420dpi") fun shotsLight() = shots("light")
    @Test @Config(qualifiers = "w412dp-h915dp-night-420dpi") fun shotsDark() = shots("dark")

    private fun shots(tag: String) {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        val r = rig()
        r.show(flagged(), 0, 0, "results-attn-01-needs-attention", tag)
        ShotKit.full(r.a, r.shell, "results-attn-01-needs-attention", tag)
        r.show(flagged(), 1, 0, "results-attn-03-quality-tappable-rows", tag)
        r.show(h2Over(), 2, 0, "results-attn-04-distortion-exemption", tag)
        ShotKit.full(r.a, r.shell, "results-attn-04-distortion-exemption", tag)
        // the real activity: the footer button
        val a = live(); a.previewSession(Fake.liveSession(Fake.positions.take(2))); settle(); a.showScreen("results"); settle()
        ShotKit.screen(a, a.shellView, "results-attn-02-footer-fit-a-curve", tag)
    }
}
