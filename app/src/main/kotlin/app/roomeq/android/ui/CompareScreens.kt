package app.roomeq.android.ui

import android.app.AlertDialog
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.roomeq.android.core.loudness.AbxPlan
import app.roomeq.android.engine.ComparisonMusicText
import app.roomeq.android.ui.kit.AppScreen
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.BigAbButtons
import app.roomeq.android.ui.kit.BottomActionBar
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.ChainList
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.LeadState
import app.roomeq.android.ui.kit.ListGroup
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.SegmentedControl
import app.roomeq.android.ui.kit.StepProgress
import app.roomeq.android.ui.kit.Stepper
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow
import app.roomeq.android.ui.Fmt.NB

/**
 * What the Compare hub's controls do. [aIdx] and [bIdx] index [HubState.presets]; [onPick] and [onTrials] report a changed choice so a redraw keeps it.
 * [onStartAb] gets the tile that was tapped (0 = A, 1 = B).
 */
class HubActions(
    val onMatch: () -> Unit,
    val onStartAb: (aIdx: Int, bIdx: Int, first: Int) -> Unit,
    val onStartBlind: (aIdx: Int, bIdx: Int, trials: Int) -> Unit,
    val onPick: (aIdx: Int, bIdx: Int) -> Unit = { _, _ -> },
    val onTrials: (Int) -> Unit = {},
)

/**
 * The hub's state the caller reads back: [trials] and [picks] (the chosen (A, B) pair of indexes into [HubState.presets]); [pickSheet]
 * (false = A, true = B) and [startSheet] open the preset picker and the blind test's Start sheet over the screen and return them.
 */
class HubViews(
    val trials: () -> Int, val picks: () -> Pair<Int, Int>,
    val pickSheet: (forB: Boolean) -> BottomSheetView, val startSheet: () -> BottomSheetView,
)

/**
 * Compare screens (mockup 15 and 16) in the redesign kit: the hub with its three steps (level match, A/B, blind test), the sighted A/B screen,
 * the blind trial and its result, the level-match progress and the empty-queue screen. Pure views over an [AppScreen]: state in, callbacks out.
 * The title, the back arrow and the ⋯ action are the caller's: each screen reports its title and the line under it through [head].
 */
object CompareScreens {
    private fun lp(ctx: android.content.Context, top: Int = 0) = CompareParts.lp(ctx, top)

    // ------------------------------------------------------------------ hub

    /** The ⋯ menu of the hub: the notes about level matching and about the song restarting (shown here and nowhere else on the hub). Returned unshown. */
    fun menuSheet(screen: AppScreen): BottomSheetView {
        val ctx = screen.root.context; val s = screen.s
        val sh = BottomSheetView(ctx, "Details", "About the level match and the music")
        sh.tag = "sheet-menu"
        sh.add(Kit.text(ctx, CompareText.LEVEL_NOTE, Tokens.Type.BODY, s.ink).apply { tag = "menu-level-note" }, 8)
        sh.add(Kit.text(ctx, CompareText.RESTART_NOTE, Tokens.Type.BODY, s.ink).apply { tag = "menu-restart-note" }, 12)
        CompareParts.spacer(sh.bar)
        sh.bar.button("Close", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
        return sh
    }

    /**
     * The 'Level match' sheet (shown over [screen] and returned): what the match plays (the start text), the microphone choice ([picker]), the set
     * with its gains and the notes about the set. [onStart] gets the chosen microphone; [onLater] runs on the quiet button ("Cancel", or "Later" for an automatic re-match).
     * "Match levels" is filled for a first match and for the automatic re-match (the expected next step); from Redo, on a set that is
     * already matched, it repeats the match, so it is tonal (a repeat is never the filled default).
     */
    fun levelMatchSheet(
        screen: AppScreen, st: HubState, info: MatchStartInfo, picker: MicPicker, mics: List<PickerMic>, sessionKey: String?,
        onStart: (PickerMic) -> Unit, onLater: () -> Unit,
    ): BottomSheetView {
        val ctx = screen.root.context; val s = screen.s
        val sh = BottomSheetView(ctx, "Level match", info.speaker)
        sh.tag = "sheet-level"
        CompareText.startParagraphs(info).forEachIndexed { i, t -> sh.add(Kit.text(ctx, t, Tokens.Type.BODY, s.ink).apply { tag = "level-info-$i" }, if (i == 0) 4 else 8) }
        sh.add(SectionLabel(ctx, "Microphone"), 6)
        picker.addTo(sh, mics, sessionKey)
        if (st.presets.isNotEmpty()) {
            sh.add(SectionLabel(ctx, "Level match gain"), 6)
            sh.add(ChainList(ctx).apply { tag = "hub-set"; st.presets.forEach { line(it.curve, it.gainText) } }, 0)
            if (st.willCreateUncorrected && st.canMatch) sh.add(Kit.text(ctx, "Uncorrected is not saved on this speaker yet; Match levels saves it as part of the set.", Tokens.Type.VALUE, s.muted).apply { tag = "hub-uncorrected-note" }, 10)
            st.repairsUncorrected?.let { sh.add(Kit.text(ctx, CompareText.REPAIR_NOTE, Tokens.Type.VALUE, s.muted).apply { tag = "hub-uncorrected-repair" }, 10) }
            st.setProblem?.let { sh.add(Kit.text(ctx, it, Tokens.Type.VALUE, s.muted).apply { tag = "hub-set-problem" }, 10) }
        }
        // Later, Cancel, a tap on the scrim and Back all close the sheet the same way: as Later (the old dialog could only be left by its button)
        var started = false
        sh.bar.button(if (info.auto) "Later" else "Cancel", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "match-cancel"
        val repeat = !info.auto && st.status == HubStatus.MATCHED
        val go = sh.bar.button("Match levels", if (repeat) KitButton.Kind.TONAL else KitButton.Kind.FILLED, fill = true) {
            val m = picker.chosen ?: return@button
            started = true; sh.dismiss(); onStart(m)
        }
        go.tag = "match-go"; go.isEnabled = picker.hasChoice
        sh.showIn(screen.root) { if (!started) onLater() }
        return sh
    }

    /**
     * The hub (mockup 15): the A and B pickers, then the three steps in order. Steps 2 (A/B) and 3 (blind test) stay greyed until the set is level
     * matched (and has two presets); the level-match result stays visible. [note] says what is known of the stored level match.
     * [notStored]: a record could not be written to the phone's storage, so the hub says so in a card at the top instead of [CompareText.KEPT_NOTE].
     */
    fun hub(screen: AppScreen, st: HubState, note: MatchNote?, a: HubActions, selA: Int = 0, selB: Int = 1, trials: Int = AbxPlan.DEFAULT_TRIALS, notStored: Boolean = false): HubViews {
        val ctx = screen.root.context; val s = screen.s
        screen.clear(); screen.setBar(null)
        if (notStored) screen.add(notStoredCard(ctx, "hub-not-stored"), 0)
        val last = (st.presets.size - 1).coerceAtLeast(0)
        var pa = selA.coerceIn(0, last); var pb = selB.coerceIn(0, last)
        var n = trials.coerceIn(AbxPlan.MIN_TRIALS, AbxPlan.MAX_TRIALS)
        val matched = st.status == HubStatus.MATCHED
        val ready = matched && st.canCompare
        val canPick = st.presets.size >= 2

        fun valueOf(i: Int): String = st.presets.getOrNull(i)?.let { CompareText.presetLine(it) } ?: "No presets yet"
        fun blindText(): String = "Blind test, $n${NB}trials"
        val tileHost = FrameLayout(ctx)
        val blindLead = Kit.text(ctx, blindText(), Tokens.Type.LEAD, s.ink, medium = true).apply { tag = "blind-lead" }

        fun drawTiles() {
            tileHost.removeAllViews()
            val capA = st.presets.getOrNull(pa)?.let { CompareText.tileCaption(it) } ?: ""
            val capB = st.presets.getOrNull(pb)?.let { CompareText.tileCaption(it) } ?: ""
            val tiles = BigAbButtons(ctx, capA, capB, -1) { i -> a.onStartAb(pa, pb, i) }
            tiles.tag = "hub-ab"; tiles.getChildAt(0).tag = "hub-ab-a"; tiles.getChildAt(1).tag = "hub-ab-b"
            if (!ready) CompareParts.greyOut(tiles)
            tileHost.addView(tiles, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // ---- A and B: one picker row each; the same two presets drive A/B and the blind test (they are never the same preset)
        lateinit var rowA: ValueRow
        lateinit var rowB: ValueRow
        fun drawRows() { rowA.setValue(valueOf(pa)); rowB.setValue(valueOf(pb)); drawTiles() }

        fun pickSheet(forB: Boolean): BottomSheetView {
            val which = if (forB) "B" else "A"
            val sh = BottomSheetView(ctx, "Preset $which", "Used by A/B and the blind test")
            sh.tag = if (forB) "sheet-pick-b" else "sheet-pick-a"
            val current = if (forB) pb else pa
            st.presets.forEachIndexed { i, p ->
                val card = OptionCard(ctx, p.curve, CompareText.presetSub(p), i == current) {
                    if (forB) { if (i == pa) pa = pb; pb = i } else { if (i == pb) pb = pa; pa = i }
                    drawRows(); a.onPick(pa, pb); sh.dismiss()
                }
                card.tag = if (forB) "pick-b-$i" else "pick-a-$i"
                sh.add(card, if (i == 0) 6 else 8)
            }
            CompareParts.spacer(sh.bar)
            sh.bar.button("Close", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
            return sh
        }
        fun openPick(forB: Boolean): BottomSheetView = pickSheet(forB).also { it.showIn(screen.root) }

        rowA = ValueRow(ctx, "A", valueOf(pa), trailing = Trailing.Picker, onClick = if (canPick) ({ openPick(false); Unit }) else null).apply { tag = "hub-pick-a" }
        rowB = ValueRow(ctx, "B", valueOf(pb), trailing = Trailing.Picker, onClick = if (canPick) ({ openPick(true); Unit }) else null).apply { tag = "hub-pick-b" }
        screen.add(ListGroup(ctx).add(rowA).add(rowB).apply { tag = "hub-presets" }, 12)   // 12 dp under the not-saved card when there is one

        // ---- 1 · Level match: the result stays visible
        screen.label("1 \u00b7 Level match")
        val levelBtn = if (matched) KitButton(ctx, "Redo", KitButton.Kind.TEXT, small = true).apply { tag = "match-redo" }
        else KitButton(ctx, "Match levels", KitButton.Kind.TONAL, small = true).apply { tag = "match-start"; isEnabled = st.canMatch }
        levelBtn.setOnClickListener { a.onMatch() }
        val (icon, lead) = when (st.status) {
            HubStatus.MATCHED -> Icon.CHECK to LeadState.OK
            HubStatus.NEEDS_REMATCH -> Icon.WARN to LeadState.WARN
            HubStatus.TOO_SMALL -> Icon.MIC to LeadState.NEUTRAL
        }
        val leadText = if (matched) (note?.within ?: st.statusText) else st.statusText
        val sub: String? = when {
            matched -> listOfNotNull(note?.mic, note?.volume?.let { "volume $it" }, st.matchedAtText.takeIf { note?.within != null }).joinToString(" \u00b7 ").ifEmpty { null }
            st.status == HubStatus.NEEDS_REMATCH -> st.reason?.let { "Because $it." }
            else -> null
        }
        screen.add(CompareParts.leadCard(ctx, icon, lead, leadText, sub, levelBtn, "hub-status"))

        // ---- 2 · A/B: two big buttons; each starts the comparison on the picked presets (it begins on A, as before)
        screen.label("2 \u00b7 A/B")
        drawTiles()
        screen.add(tileHost)
        screen.caption(if (ready) CompareText.AB_NOTE else CompareText.AFTER_MATCH, 10, "hub-ab-note").apply { gravity = Gravity.CENTER_HORIZONTAL }

        // ---- 3 · Blind test: the trials are set in the Start sheet
        screen.label("3 \u00b7 Blind test")
        fun buildStart(): BottomSheetView {
            val sh = BottomSheetView(ctx, "Blind test", "X is one of the two presets, chosen at random. For each trial you say which one X is.")
            sh.tag = "sheet-blind-start"
            lateinit var stepper: Stepper
            fun sync() {
                stepper.setValue("$n"); stepper.setLimits(n > AbxPlan.MIN_TRIALS, n < AbxPlan.MAX_TRIALS)
                blindLead.text = blindText(); a.onTrials(n)
            }
            stepper = Stepper(ctx, "$n", "trials", { n = (n - 1).coerceIn(AbxPlan.MIN_TRIALS, AbxPlan.MAX_TRIALS); sync() }, { n = (n + 1).coerceIn(AbxPlan.MIN_TRIALS, AbxPlan.MAX_TRIALS); sync() })
            stepper.setLimits(n > AbxPlan.MIN_TRIALS, n < AbxPlan.MAX_TRIALS)
            sh.row(ValueRow(ctx, "Number of trials", "${AbxPlan.MIN_TRIALS}${NB}to${NB}${AbxPlan.MAX_TRIALS}", trailing = Trailing.Control(stepper), inSheet = true).apply { tag = "trials-row" })
            sh.add(Kit.text(ctx, "The score appears only after the last trial.", Tokens.Type.VALUE, s.muted).apply { tag = "blind-start-note" }, 8)
            sh.bar.button("Cancel", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "blind-cancel"
            sh.bar.primary("Start blind test") { sh.dismiss(); a.onStartBlind(pa, pb, n) }.tag = "start-blind"
            return sh
        }
        fun openStart(): BottomSheetView = buildStart().also { it.showIn(screen.root) }

        val startBtn = KitButton(ctx, "Start", KitButton.Kind.TONAL, small = true).apply { tag = "blind-start"; setOnClickListener { openStart() } }
        val blindCard = KitCard(ctx).apply { tag = "hub-blind" }
        val blindRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val blindTexts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        blindTexts.addView(blindLead)
        blindTexts.addView(Kit.text(ctx, if (ready) CompareText.BLIND_NOTE else CompareText.AFTER_MATCH, Tokens.Type.VALUE, s.muted).apply { tag = "blind-note" }, lp(ctx, 2))
        blindRow.addView(blindTexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        blindRow.addView(startBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ctx.dp(8) })
        blindCard.addView(blindRow, lp(ctx))
        if (!ready) CompareParts.greyOut(blindCard)
        screen.add(blindCard)

        if (!notStored) screen.caption(CompareText.KEPT_NOTE, 22, "hub-kept-note")
        return HubViews({ n }, { pa to pb }, ::openPick, ::openStart)
    }

    /** The amber card that says a record is only in memory ([CompareText.NOT_STORED_WARNING]); it stays until a later write works. */
    private fun notStoredCard(ctx: android.content.Context, tag: String): View =
        AttentionCard(ctx, CompareText.NOT_STORED_TITLE, CompareText.NOT_STORED_WARNING).apply { this.tag = tag }

    // ------------------------------------------------------------------ sighted A/B

    class AbActions(val onA: () -> Unit, val onB: () -> Unit, val onStop: () -> Unit, val onPlay: () -> Unit = {})

    /** The empty-queue screen: nothing was changed on the speaker; it says what to do. No Play button. */
    fun noMusic(screen: AppScreen, title: String, speaker: String, onCheckAgain: () -> Unit, onBack: () -> Unit, head: (String, String?) -> Unit = { _, _ -> }) {
        val ctx = screen.root.context
        head(title, speaker)
        screen.clear(); screen.setBar(null)
        screen.add(AttentionCard(ctx, "Nothing is queued", ComparisonMusicText.startSomeMusic(speaker) + ". Nothing was changed on the speaker.").apply { tag = "music-empty" })
        screen.add(KitButton(ctx, "Check again", KitButton.Kind.TONAL).apply { tag = "music-recheck"; setOnClickListener { onCheckAgain() } }, 16)
        screen.add(KitButton(ctx, "Back", KitButton.Kind.TEXT).apply { tag = "music-back"; setOnClickListener { onBack() } }, 4)
    }

    /** The sighted A/B screen: you see which preset plays. The two big buttons switch; Stop and restore puts the speaker back. */
    fun ab(screen: AppScreen, speaker: String, s: AbState, a: AbActions, head: (String, String?) -> Unit = { _, _ -> }) {
        val ctx = screen.root.context; val c = screen.s
        head("A/B comparison", speaker)
        screen.clear()
        val waiting = s.music?.canPlay == true
        val status = if (waiting) "Paused" else if (s.busy) "Switching\u2026" else s.liveName?.let { "Now playing: $it" } ?: "Starting\u2026"
        screen.add(Kit.text(ctx, status, Tokens.Type.LEAD, c.ink, medium = true).apply { tag = "ab-status"; setPadding(ctx.dp(4), ctx.dp(8), ctx.dp(4), 0) })
        screen.caption(CompareText.OWN_MUSIC_NOTE, 6, "ab-own-music")
        CompareParts.musicCard(ctx, s.music, a.onPlay)?.let { screen.add(it, 14) }
        screen.label("Listen")
        val tiles = BigAbButtons(ctx, s.presetA, s.presetB, when (s.live) { "A" -> 0; "B" -> 1; else -> -1 }) { i -> if (i == 0) a.onA() else a.onB() }
        tiles.getChildAt(0).tag = "ab-a"; tiles.getChildAt(1).tag = "ab-b"
        if (s.busy || waiting) CompareParts.greyOut(tiles)
        screen.add(tiles)
        screen.caption("Press A or B to switch", 10, "ab-hint").apply { gravity = Gravity.CENTER_HORIZONTAL }
        screen.caption(CompareText.RESTART_NOTE, 12, "ab-restart-note")
        screen.caption("Stop and restore puts the speaker back as it was and switches the level match gain off.", 8, "ab-stop-note")
        val bar = BottomActionBar(ctx)
        bar.button("Stop and restore", KitButton.Kind.OUTLINE, fill = true) { a.onStop() }.tag = "ab-stop"
        screen.setBar(bar)
    }

    // ------------------------------------------------------------------ blind ABX

    class BlindActions(val onA: () -> Unit, val onB: () -> Unit, val onX: () -> Unit, val onAnswer: (xIsA: Boolean) -> Unit, val onStop: () -> Unit, val onPlay: () -> Unit = {})

    /**
     * The blind trial (mockup 16): the steps (one per planned trial), the A / X / B control, the question, and two equal answer tiles of which
     * neither is ever filled. The score is not shown before the end; Stop test asks first.
     */
    fun blind(screen: AppScreen, speaker: String, s: BlindState, a: BlindActions, head: (String, String?) -> Unit = { _, _ -> }) {
        val ctx = screen.root.context; val c = screen.s
        head("Blind test", "$speaker \u00b7 trial ${s.trial} of ${s.trials}")
        screen.clear()
        screen.add(StepProgress(ctx, s.trials.coerceAtLeast(1), s.answered.coerceIn(0, s.trials), 0.5f).apply { tag = "blind-steps" })
        CompareParts.musicCard(ctx, s.music, a.onPlay)?.let { screen.add(it, 16) }
        val status = if (s.music?.canPlay == true) "Paused" else if (s.switching) "Switching\u2026" else null
        status?.let { screen.caption(it, 8, "blind-status") }
        screen.caption("Listen", 16, "blind-listen")
        val seg = SegmentedControl(ctx, listOf("A", if (s.heard == 1) "X (playing)" else "X", "B"), s.heard, 56) { i -> when (i) { 0 -> a.onA(); 1 -> a.onX(); else -> a.onB() } }
        listOf("blind-a", "blind-x", "blind-b").forEachIndexed { i, t -> seg.getChildAt(i).tag = t }
        listOf(s.canPressA, s.canPressX, s.canPressB).forEachIndexed { i, ok -> if (!ok) CompareParts.greyOut(seg.getChildAt(i)) }
        screen.add(seg, 6)
        screen.add(Kit.text(ctx, "Is X A or B?", Tokens.Type.INSTRUCTION, c.ink, medium = true).apply { gravity = Gravity.CENTER_HORIZONTAL; tag = "blind-question" }, 34)
        screen.add(Kit.text(ctx, CompareText.SWITCH_HINT, Tokens.Type.VALUE, c.muted).apply { gravity = Gravity.CENTER_HORIZONTAL; tag = "blind-hint" }, 6)
        lateinit var big: BigAbButtons
        big = BigAbButtons(ctx, "X is A", "X is B", -1) { i -> big.select(-1); a.onAnswer(i == 0) }   // an answer is not "the expected one": no tile stays filled
        big.getChildAt(0).tag = "answer-a"; big.getChildAt(1).tag = "answer-b"
        if (!s.canAnswer) CompareParts.greyOut(big)
        screen.add(big, 26)
        if (!s.canAnswer) screen.caption("Press X at least once before you answer.", 10, "blind-answer-hint").apply { gravity = Gravity.CENTER_HORIZONTAL }
        screen.caption(CompareText.RESTART_NOTE, 18, "blind-restart-note")
        val bar = BottomActionBar(ctx)
        bar.button("Stop test", KitButton.Kind.DESTRUCTIVE, small = true) { a.onStop() }.tag = "blind-stop"
        CompareParts.spacer(bar)
        bar.caption(CompareText.SCORE_LATER)
        screen.setBar(bar)
    }

    class ResultActions(val onDone: () -> Unit, val onAgain: () -> Unit)

    /**
     * The end of a blind run: the count, the p-value with its name, one plain sentence, the trial list, then Done (filled) and Run again (quiet).
     * [notStored]: the run could not be written to the phone's storage; the card says so in place of [CompareText.KEPT_NOTE].
     */
    fun blindResult(screen: AppScreen, r: BlindResultState, a: ResultActions, head: (String, String?) -> Unit = { _, _ -> }, notStored: Boolean = false) {
        val ctx = screen.root.context; val c = screen.s
        head(if (r.stoppedEarly) "Blind test stopped" else "Blind test finished", "A is ${r.presetA}; B is ${r.presetB}")
        screen.clear()
        if (r.answered == 0) {
            val card = KitCard(ctx)
            card.addView(Kit.text(ctx, "No trial was answered, so there is no score.", Tokens.Type.LEAD, c.ink, medium = true).apply { tag = "blind-score" })
            screen.add(card)
        } else {
            val card = KitCard(ctx)
            card.addView(Kit.text(ctx, r.scoreText ?: "${r.correct} of ${r.answered}", Tokens.Type.DISPLAY, c.ink, medium = true).apply { gravity = Gravity.CENTER_HORIZONTAL; tag = "blind-score" }, lp(ctx))
            val unit = "correct" + if (r.stoppedEarly) " \u00b7 stopped after ${r.answered}${NB}of${NB}${r.planned}${NB}trials" else ""
            card.addView(Kit.text(ctx, unit, Tokens.Type.BODY, c.muted).apply { gravity = Gravity.CENTER_HORIZONTAL; tag = "blind-score-unit" }, lp(ctx, 2))
            screen.add(card)
            screen.add(ChainList(ctx).apply {
                tag = "blind-facts"
                r.pValueText?.let { line("p-value", it, accent = true, tag = "blind-p") }
                line("Trials answered", "${r.answered}${NB}of${NB}${r.planned}")
            }, 12)
            r.verdict?.let { screen.add(Kit.text(ctx, "That is $it.", Tokens.Type.LEAD, c.ink, medium = true).apply { tag = "blind-verdict" }, 16) }
            screen.caption(CompareText.P_NOTE, 6, "blind-p-note")
        }
        if (r.rows.isNotEmpty()) {
            screen.label("Trial by trial")
            screen.add(ChainList(ctx).apply {
                tag = "blind-trials"
                r.rows.forEach { row -> line("Trial ${row[0]}", "X was ${row[1]} \u00b7 you said ${row[2]} \u00b7 ${if (row[3] == "Yes") "right" else "wrong"}") }
            })
        }
        if (notStored) screen.add(notStoredCard(ctx, "blind-not-stored"), 16) else screen.caption(CompareText.KEPT_NOTE, 16, "blind-kept-note")
        val bar = BottomActionBar(ctx)
        bar.button("Run again", KitButton.Kind.TEXT) { a.onAgain() }.tag = "result-again"
        bar.primary("Done") { a.onDone() }.tag = "result-done"
        screen.setBar(bar)
    }

    // ------------------------------------------------------------------ level match progress

    /** The level match while it runs: the noise is playing, how far it is, the finished measurements, and Stop (which asks first). */
    fun matchProgress(screen: AppScreen, p: MatchProgressState, onStop: () -> Unit, head: (String, String?) -> Unit = { _, _ -> }) {
        val ctx = screen.root.context
        head("Matching levels", p.speaker)
        screen.clear()
        screen.add(KitCard(ctx).lines(null, "Pink noise is playing at ${p.volumeText}", "Keep the room quiet.").apply { tag = "match-noise" })
        screen.label("Progress")
        screen.add(StepProgress(ctx, p.presetCount.coerceAtLeast(1), p.measured.coerceIn(0, p.presetCount.coerceAtLeast(1)), 0.5f).apply { tag = "match-bar" })
        screen.caption("${p.measured}${NB}of${NB}${p.presetCount}${NB}presets measured at least once; each is measured more than once", 8, "match-count")
        screen.caption("Time so far: ${CompareText.elapsed(p.elapsedSeconds)}", 4, "match-elapsed")
        if (p.rows.isEmpty()) screen.caption("The first measurement is running.", 12, "match-empty")
        else screen.add(ChainList(ctx).apply {
            tag = "match-table"
            p.rows.forEach { r -> line("${r[0]} \u00b7 ${r[1]}", r[2]) }
        }, 12)
        p.lastLine?.let { screen.caption(it, 8, "match-last") }
        val bar = BottomActionBar(ctx)
        bar.button("Stop level match", KitButton.Kind.DESTRUCTIVE, small = true) { onStop() }.tag = "match-stop"
        CompareParts.spacer(bar)
        bar.caption("Gains are saved when you confirm")
        screen.setBar(bar)
    }
}

/** The dialogs of the Compare screens, in the app's dialog look: the filled button is the expected next step; repeat and destructive actions never are. */
object CompareDialogs {
    /** The finished match: [Save] is filled, Discard is plain. One confirmation for the whole set. */
    fun matchResult(ui: Ui, r: MatchResultInfo, onSave: () -> Unit, onDiscard: () -> Unit): AlertDialog? {
        val ctx = ui.col.context; val s = Tokens.of(ctx)
        val parts = ArrayList<View>()
        parts += LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = "result-banner"
            addView(ValueRow.leadTile(ctx, s, if (r.matched) Icon.CHECK else Icon.WARN, if (r.matched) LeadState.OK else LeadState.WARN), LinearLayout.LayoutParams(ctx.dp(Tokens.Size.ICON_TILE), ctx.dp(Tokens.Size.ICON_TILE)).apply { marginEnd = ctx.dp(12) })
            addView(Kit.text(ctx, "Finished. ${r.summary}", Tokens.Type.ROW_LABEL, s.ink, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        parts += label(ctx, "Gain to save in each preset", 14).apply { tag = "result-gain-title" }
        parts += ChainList(ctx).apply {
            tag = "result-table"
            r.rows.forEach { row -> line(row.curve, row.gainText + if (row.checkText != "OK") " \u00b7 ${row.checkText}" else "", accent = row.gainText.contains("(reference)")) }
        }.also { it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) } }
        parts += label(ctx, "Level at 0 dB", 12).apply { tag = "result-levels-title" }
        parts += ChainList(ctx).apply {
            tag = "result-levels"
            r.rows.forEach { row -> line(row.curve, row.levelText) }
        }.also { it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) } }
        if (r.changes.isNotEmpty()) {
            parts += label(ctx, r.changesTitle, 12).apply { tag = "result-changes-title" }
            parts += ChainList(ctx).apply {
                tag = "result-changes"
                r.changes.forEach { c -> line(c[0], "${c[1]} measured \u00b7 ${c[2]} predicted") }
            }.also { it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) } }
            parts += ui.dialogText("Level while measuring: " + r.changes.joinToString("; ") { "${it[0]} ${it[3]}" }, s.muted, top = 6).apply { textSize = Tokens.Type.VALUE; tag = "result-spl" }
        }
        if (r.inputText.isNotBlank()) parts += ui.dialogText("Measured with: ${r.inputText}", s.muted, top = 8).apply { tag = "result-input" }
        if (r.details.isNotBlank()) parts += ui.dialogText(r.details, s.ink, top = 12).apply { tag = "result-details" }
        return ui.roleDialog("Level match finished", listOf(ScrollView(ctx).apply { addView(LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; parts.forEach { addView(it) } }) }),
            listOf(DialogButton("Discard", DialogRole.CANCEL) { onDiscard() }, DialogButton("Save", DialogRole.EXPECTED) { onSave() }))
    }

    /** The level match refused its own result: predicted against measured level changes. Nothing was saved; "Try again" is plain, Close is filled. */
    fun matchRefused(ui: Ui, r: RefusalInfo, onTryAgain: () -> Unit, onClose: () -> Unit, onExport: (() -> Unit)? = null): AlertDialog? {
        val ctx = ui.col.context; val s = Tokens.of(ctx)
        val parts = ArrayList<View>()
        parts += LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = "refusal-banner"
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10)); background = Kit.shape(s.dangerContainer, ctx.dpF(12))
            addView(Kit.icon(ctx, Icon.WARN, s.danger, Tokens.Size.ICON_SMALL), LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)).apply { marginEnd = ctx.dp(10) })
            addView(Kit.text(ctx, "Not trustworthy: ${r.title}", Tokens.Type.BODY, s.danger, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        parts += label(ctx, r.rowsTitle, 14).apply { tag = "refusal-table-title" }
        parts += ChainList(ctx).apply {
            tag = "refusal-table"
            r.rows.forEach { row -> line(row[0], "predicted ${row[1]} \u00b7 measured ${row[2]}") }
        }.also { it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ctx.dp(4) } }
        parts += ui.dialogText(r.message, s.ink, top = 12).apply { tag = "refusal-text" }
        val buttons = ArrayList<DialogButton>()
        if (onExport != null) buttons += DialogButton(EXPORT_DETAILS, DialogRole.ALTERNATIVE) { onExport() }
        buttons += DialogButton("Try again", DialogRole.ALTERNATIVE) { onTryAgain() }
        buttons += DialogButton("Close", DialogRole.EXPECTED) { onClose() }
        return ui.roleDialog("Level match stopped", listOf(ScrollView(ctx).apply { addView(LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; parts.forEach { addView(it) } }) }), buttons)
    }

    /** The label of the extra button on a refused or failed level match: it writes the attempt's details to a file. Never the filled button. */
    const val EXPORT_DETAILS = "Export details"

    /** A level match that did not finish (failed or stopped): nothing was saved. The plain button repeats it; the filled one closes. */
    fun matchEnded(ui: Ui, stopped: Boolean, message: String, onTryAgain: () -> Unit, onClose: () -> Unit, onExport: (() -> Unit)? = null, details: String? = null): AlertDialog? {
        val buttons = ArrayList<DialogButton>()
        if (onExport != null) buttons += DialogButton(EXPORT_DETAILS, DialogRole.ALTERNATIVE) { onExport() }
        buttons += DialogButton("Try again", DialogRole.ALTERNATIVE) { onTryAgain() }
        buttons += DialogButton("Close", DialogRole.EXPECTED) { onClose() }
        return ui.roleDialog(if (stopped) "Level match stopped" else "Level match failed", listOf(scroll(ui, ui.dialogText(message))), buttons, details = details)
    }

    /** "Stop the level match?": Stop throws the run away, so it is red and not filled; Keep going is quiet. No button is filled. */
    fun matchStop(ui: Ui, onStop: () -> Unit): AlertDialog? =
        ui.roleDialog("Stop the level match?", listOf(ui.dialogText("Nothing is saved and the speaker is put back as it was.")),
            listOf(DialogButton("Keep going", DialogRole.CANCEL), DialogButton("Stop", DialogRole.DESTRUCTIVE) { onStop() }))

    /** "Stop the blind test?": Stop ends the run, so it is red and not filled; Keep going is quiet. No button is filled. */
    fun blindStop(ui: Ui, onStop: () -> Unit, onKeep: () -> Unit = {}): AlertDialog? =
        ui.roleDialog("Stop the blind test?", listOf(ui.dialogText("The answers so far are kept on this phone with this speaker, and are added to its next saved session.")),
            listOf(DialogButton("Keep going", DialogRole.CANCEL) { onKeep() }, DialogButton("Stop", DialogRole.DESTRUCTIVE) { onStop() }))

    /** The level-match gain was found on and switched off: shown once. */
    fun safety(ui: Ui, message: String, onOk: () -> Unit = {}): AlertDialog? =
        ui.roleDialog(CompareText.SAFETY_TITLE, listOf(ui.dialogText("$message.").apply { tag = "safety-text" }, ui.dialogText("Your speaker's sound is as it was before the comparison.", ui.pal.text2, top = 8)),
            listOf(DialogButton("OK", DialogRole.EXPECTED) { onOk() }))

    /** An A/B or blind run could not start or was cut short: [message] says it in plain words, [details] (raw engine text, optional) sits under "Details". */
    fun problem(ui: Ui, title: String, message: String, details: String? = null): AlertDialog? =
        ui.roleDialog(title, listOf(scroll(ui, ui.dialogText(message))), listOf(DialogButton("OK", DialogRole.EXPECTED)), details = details)

    /** A match is due before the comparison can start: Match levels is filled. */
    fun matchFirst(ui: Ui, onMatch: () -> Unit): AlertDialog? =
        ui.roleDialog("Match levels first?", listOf(ui.dialogText("The presets need a level match before they are compared. Match levels now, then the comparison starts.")),
            listOf(DialogButton("Cancel", DialogRole.CANCEL), DialogButton("Match levels", DialogRole.EXPECTED) { onMatch() }))

    private fun label(ctx: android.content.Context, text: String, topDp: Int): TextView =
        Kit.text(ctx, text, Tokens.Type.CAPTION, Tokens.of(ctx).muted, medium = true).apply { setPadding(0, ctx.dp(topDp), 0, 0) }

    private fun scroll(ui: Ui, v: View): View = ScrollView(ui.col.context).apply { addView(v) }
}
