package app.roomeq.android.ui

import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import app.roomeq.android.core.loudness.AbxPlan
import app.roomeq.android.engine.ComparisonMusicText
import app.roomeq.android.engine.MusicKind

/** What the Compare hub's buttons do. [aIdx] and [bIdx] index [HubState.presets]; [onPick] and [onTrials] report a changed choice so a redraw keeps it. */
class HubActions(
    val onMatch: () -> Unit,
    val onStartAb: (aIdx: Int, bIdx: Int) -> Unit,
    val onStartBlind: (aIdx: Int, bIdx: Int, trials: Int) -> Unit,
    val onPick: (aIdx: Int, bIdx: Int) -> Unit = { _, _ -> },
    val onTrials: (Int) -> Unit = {},
)

/**
 * The controls of the hub the caller may read (tests and the activity). [picks] is the chosen (A, B) pair of indexes into [HubState.presets];
 * [presetsSheet] and [levelSheet] build the two sheets the summary rows open (not shown until [Sheet.show]).
 */
class HubViews(
    val presetsRow: View, val trialsValue: TextView, val trials: () -> Int, val picks: () -> Pair<Int, Int>,
    val presetsSheet: () -> Sheet, val levelSheet: () -> Sheet,
)

/**
 * v0.4 Compare screens: the hub (level match, A/B, blind test), the sighted A/B screen, the blind ABX screen with its result, and the
 * level-match progress view. Pure views over the [Ui] column: state in, callbacks out. The title of a screen is the session header's
 * (speaker, with the screen's name under it): each screen reports its name through [head].
 */
object CompareScreens {
    private val NB = Fmt.NB

    private fun big(ui: Ui, text: String, primary: Boolean, tag: String, enabled: Boolean = true, f: () -> Unit): Button =
        ui.btn(text, primary, f).apply {
            this.tag = tag; textSize = 20f; minHeight = ui.col.context.dp(72); minimumHeight = ui.col.context.dp(72); isEnabled = enabled
        }

    // ------------------------------------------------------------------ hub

    /** The \u22ef menu of the hub: the notes about level matching and about the song restarting (shown here and nowhere else on the hub). */
    fun menuSheet(ui: Ui): Sheet {
        val sh = ui.sheet().title("Details")
        sh.root.tag = "sheet-menu"
        fun note(t: String, tag: String) = sh.add(TextView(ui.col.context).apply { text = t; this.tag = tag; textSize = 14f; setTextColor(ui.pal.text) }, top = 12)
        note(CompareText.LEVEL_NOTE, "menu-level-note")
        note(CompareText.RESTART_NOTE, "menu-restart-note")
        sh.secondary("Close").tag = "close"
        return sh
    }

    fun hub(ui: Ui, st: HubState, a: HubActions, selA: Int = 0, selB: Int = 1, trials: Int = AbxPlan.DEFAULT_TRIALS, head: (String) -> Unit = {}): HubViews {
        ui.reset()
        head("Compare presets")
        val ctx = ui.col.context
        val names = st.presets.map { it.curve }
        val matched = st.status == HubStatus.MATCHED
        val last = (names.size - 1).coerceAtLeast(0)
        var pa = selA.coerceIn(0, last); var pb = selB.coerceIn(0, last)
        var n = trials.coerceIn(AbxPlan.MIN_TRIALS, AbxPlan.MAX_TRIALS)

        // the sheet of the level-match row: the set with its gains, why a match is due, and the notes about the set
        fun levelSheet(): Sheet {
            val sh = ui.sheet().title("Level match")
            sh.root.tag = "sheet-level"
            sh.add(TableView(ctx, ui.pal).apply {
                tag = "hub-set"
                set(listOf("Preset", "Level-match gain"), st.presets.map { listOf(it.curve, it.gainText) }, numeric = setOf(1), empty = "No presets of this speaker yet.")
            }, top = 0)
            if (st.willCreateUncorrected && st.canMatch) sh.note("Uncorrected is not saved on this speaker yet; Match levels saves it as part of the set.", top = 12).tag = "hub-uncorrected-note"
            st.repairsUncorrected?.let { sh.note(CompareText.REPAIR_NOTE, top = 12).tag = "hub-uncorrected-repair" }
            st.setProblem?.let { sh.note(it, top = 12).tag = "hub-set-problem" }
            sh.secondary("Close").tag = "close"
            return sh
        }

        // 1. level match
        ui.section("1. Level match", "So that presets are judged by sound, not by loudness")
        val (tone, mark) = when (st.status) { HubStatus.MATCHED -> Tone.OK to "\u2713 "; HubStatus.NEEDS_REMATCH -> Tone.WARN to "! "; HubStatus.TOO_SMALL -> Tone.NEUTRAL to "" }
        ui.rowCard().row(
            title = mark + st.statusText, sub = st.reason?.takeIf { st.status == HubStatus.NEEDS_REMATCH }?.let { "Because $it." },
            titleColor = when (tone) { Tone.OK -> ui.pal.okFg; Tone.WARN -> ui.pal.warnFg; else -> ui.pal.text },
            tag = "hub-status",
        ) { levelSheet().show() }
        ui.btn("Match levels", primary = st.status == HubStatus.NEEDS_REMATCH && st.canMatch) { a.onMatch() }.apply { tag = "match-levels"; isEnabled = st.canMatch }

        // the two presets of A/B and of the blind test: one row, one sheet with two lists (A and B are never the same preset)
        lateinit var presetsCard: RowCard
        ui.within(ui.col) { presetsCard = ui.rowCard() }
        lateinit var presetsRow: View
        var openPresets: () -> Unit = {}
        fun drawPresets() {
            presetsCard.removeAllViews()
            presetsRow = presetsCard.row(
                title = "Presets", sub = "Used by A/B and the blind test", value = if (names.isEmpty()) "" else "A${NB}${names[pa]} \u00b7 B${NB}${names[pb]}", tag = "hub-presets", enabled = names.size >= 2,
            ) { openPresets() }
        }
        fun presetsSheet(): Sheet {
            val sh = ui.sheet().title("Presets")
            sh.root.tag = "sheet-presets"
            fun build() {
                sh.body.removeAllViews()
                sh.note("Preset A", top = 0)
                names.forEachIndexed { i, nm -> sh.option(nm, on = i == pa, tag = "pick-a-$i") { if (i == pb) pb = pa; pa = i; build(); drawPresets(); a.onPick(pa, pb) } }
                sh.note("Preset B", top = 12)
                names.forEachIndexed { i, nm -> sh.option(nm, on = i == pb, tag = "pick-b-$i") { if (i == pa) pa = pb; pb = i; build(); drawPresets(); a.onPick(pa, pb) } }
            }
            build()
            sh.secondary("Close").tag = "close"
            return sh
        }
        openPresets = { presetsSheet().show() }
        drawPresets()

        // 2. A/B
        ui.section("2. A/B", "You see which preset plays")
        ui.body("Pick two presets of the set and switch between them while your own music plays.")
        ui.btn("Start A/B", primary = matched && st.canCompare) { a.onStartAb(pa, pb) }.apply { tag = "start-ab"; isEnabled = st.canCompare }
        if (!matched && st.canCompare) ui.caption("Levels are matched first, so the comparison is fair.")

        // 3. blind test
        ui.section("3. Blind test", "ABX: you do not see which preset plays")
        ui.body("X is one of the two presets, chosen at random. For each trial you say which one X is. The score is shown at the end.")
        val value = TextView(ctx).apply { tag = "trials-value"; textSize = 16f; setTextColor(ui.pal.text); gravity = Gravity.CENTER; minWidth = ctx.dp(96) }
        fun showN() { value.text = "$n${NB}trials" }
        fun stepBtn(label: String, tag: String, desc: String, delta: Int) = Button(ctx).apply {
            text = label; this.tag = tag; contentDescription = desc; Buttons.style(this, ui.pal, false); textSize = 20f
            minWidth = context.dp(56); minimumWidth = context.dp(56)
            setOnClickListener { n = (n + delta).coerceIn(AbxPlan.MIN_TRIALS, AbxPlan.MAX_TRIALS); showN(); a.onTrials(n) }
        }
        ui.add(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(TextView(ctx).apply { text = "Number of trials (${AbxPlan.MIN_TRIALS}\u00A0to\u00A0${AbxPlan.MAX_TRIALS})"; textSize = 14f; setTextColor(ui.pal.text) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(stepBtn("\u2212", "trials-minus", "Fewer trials", -1)); addView(value); addView(stepBtn("+", "trials-plus", "More trials", 1))
        }, top = 12)
        showN()
        ui.btn("Start blind test", primary = false) { a.onStartBlind(pa, pb, n) }.apply { tag = "start-blind"; isEnabled = st.canCompare }
        return HubViews(presetsRow, value, { n }, { pa to pb }, ::presetsSheet, ::levelSheet)
    }

    // ------------------------------------------------------------------ sighted A/B

    class AbActions(val onA: () -> Unit, val onB: () -> Unit, val onStop: () -> Unit, val onPlay: () -> Unit = {})

    /** The speaker's own queue: what plays, or what is queued with a Play button (nothing plays before the tap). */
    private fun musicPanel(ui: Ui, m: MusicPanel?, onPlay: () -> Unit) {
        m ?: return
        when (m.kind) {
            MusicKind.PLAYING -> { ui.section("Music", "Your own queue on ${m.speaker}"); ui.body("Playing: ${m.nowText ?: "your music"}") }
            MusicKind.QUEUED -> {
                ui.section("Music", "Paused: nothing plays until you press Play")
                ui.body("Queued on ${m.speaker}: ${m.nowText ?: "your music"}")
                ui.btn("Play", primary = true) { onPlay() }.apply { tag = "music-play"; textSize = 18f }
            }
            MusicKind.EMPTY -> { ui.section("Music", "Nothing is queued"); ui.body(ComparisonMusicText.startSomeMusic(m.speaker)) }
        }
    }

    /** The queue is empty: say so in plain words, no Play button, and nothing was changed on the speaker. */
    fun noMusic(ui: Ui, title: String, speaker: String, onCheckAgain: () -> Unit, onBack: () -> Unit, head: (String) -> Unit = {}) {
        ui.reset()
        head(title)
        ui.status(ComparisonMusicText.startSomeMusic(speaker), Tone.WARN)
        ui.section("Music", "Nothing is queued")
        ui.body(ComparisonMusicText.startSomeMusic(speaker) + ". Nothing was changed on the speaker.")
        ui.btn("Check again", primary = true) { onCheckAgain() }.tag = "music-recheck"
        ui.btn("Back") { onBack() }.tag = "music-back"
    }

    fun ab(ui: Ui, s: AbState, a: AbActions, head: (String) -> Unit = {}) {
        ui.reset()
        head("A/B comparison")
        val waiting = s.music?.canPlay == true
        ui.status(if (waiting) "Press Play to start your music" else if (s.busy) "Switching\u2026" else s.liveName?.let { "Now playing: $it" } ?: "Starting\u2026", if (s.busy || waiting) Tone.NEUTRAL else Tone.OK)
        ui.body(CompareText.OWN_MUSIC_NOTE)
        musicPanel(ui, s.music, a.onPlay)
        ui.section("Listen", "Press A or B to switch")
        big(ui, "A: ${s.presetA}", s.live == "A", "ab-a", !s.busy && !waiting) { a.onA() }
        big(ui, "B: ${s.presetB}", s.live == "B", "ab-b", !s.busy && !waiting) { a.onB() }
        ui.caption(CompareText.RESTART_NOTE)
        ui.section("When you are done")
        ui.body("Stop and restore puts the speaker back as it was and switches the level-match gain off.")
        ui.btn("Stop and restore") { a.onStop() }.tag = "ab-stop"
    }

    // ------------------------------------------------------------------ blind ABX

    class BlindActions(val onA: () -> Unit, val onB: () -> Unit, val onX: () -> Unit, val onAnswer: (xIsA: Boolean) -> Unit, val onStop: () -> Unit, val onPlay: () -> Unit = {})

    fun blind(ui: Ui, s: BlindState, a: BlindActions, head: (String) -> Unit = {}) {
        ui.reset()
        head("Blind test \u00b7 Which preset is X?")
        ui.status(if (s.music?.canPlay == true) "Press Play to start your music" else if (s.switching) "Switching\u2026" else "Trial ${s.trial} of ${s.trials}")
        musicPanel(ui, s.music, a.onPlay)
        ui.section("Trial ${s.trial} of ${s.trials}", "${s.answered}${NB}of${NB}${s.trials}${NB}trials answered")
        ui.body("Play A, B and X as often as you like. X is the same sound as A or as B. Then say which one X is. Nothing tells you whether you were right until the end.")
        big(ui, "A", false, "blind-a", s.canPressA) { a.onA() }
        big(ui, "B", false, "blind-b", s.canPressB) { a.onB() }
        big(ui, "X", false, "blind-x", s.canPressX) { a.onX() }
        ui.caption(CompareText.RESTART_NOTE)
        ui.section("Your answer", "Press X at least once first")
        ui.btn("X is A", primary = s.canAnswer) { a.onAnswer(true) }.apply { tag = "answer-a"; isEnabled = s.canAnswer; textSize = 18f }
        ui.btn("X is B", primary = s.canAnswer) { a.onAnswer(false) }.apply { tag = "answer-b"; isEnabled = s.canAnswer; textSize = 18f }
        ui.btn("Stop the test") { a.onStop() }.tag = "blind-stop"
    }

    class ResultActions(val onDone: () -> Unit, val onAgain: () -> Unit)

    fun blindResult(ui: Ui, r: BlindResultState, a: ResultActions, head: (String) -> Unit = {}) {
        ui.reset()
        head((if (r.stoppedEarly) "Blind test stopped" else "Blind test finished") + " \u00b7 A is ${r.presetA}; B is ${r.presetB}")
        ui.section("Score")
        if (r.answered == 0) ui.body("No trial was answered, so there is no score.").tag = "blind-score"
        else {
            ui.body("${r.scoreText} trials right" + if (r.stoppedEarly) " (stopped after ${r.answered}${NB}of${NB}${r.planned}${NB}trials)" else "").apply { tag = "blind-score"; textSize = 20f; setTypeface(typeface, Typeface.BOLD) }
            r.verdict?.let { ui.body(it).tag = "blind-verdict" }
            ui.caption("The chance is the chance of scoring this well or better by guessing alone (one-sided).")
        }
        ui.section("Trial by trial")
        ui.table().apply { tag = "blind-trials" }.set(listOf("Trial", "X was", "Your answer", "Right?"), r.rows, numeric = setOf(0), empty = "No trials answered.")
        ui.section("Next")
        ui.btn("Done", primary = true) { a.onDone() }.tag = "result-done"
        ui.btn("Run again") { a.onAgain() }.tag = "result-again"
    }

    // ------------------------------------------------------------------ level match progress

    fun matchProgress(ui: Ui, p: MatchProgressState, onStop: () -> Unit, head: (String) -> Unit = {}) {
        ui.reset()
        head("Matching levels")
        ui.status("Pink noise is playing at ${p.volumeText}. Keep the room quiet.", Tone.NEUTRAL)
        ui.section("Progress", "${p.presetCount}${NB}presets, each measured more than once")
        ui.add(ProgressBar(ui.col.context).apply { isIndeterminate = true; tag = "match-bar" })
        ui.body("Time so far: ${p.elapsedSeconds}${NB}s").tag = "match-elapsed"
        ui.table().apply { tag = "match-table" }.set(listOf("Preset", "Pass", "Last reading"), p.rows, empty = "The first measurement is running.")
        p.lastLine?.let { ui.caption(it) }
        ui.section("Stop")
        ui.btn("Stop the level match") { onStop() }.tag = "match-stop"
    }
}

/** The dialogs of the Compare screens, in the app's dialog look: the filled button is the expected next step; repeat and destructive actions never are. */
object CompareDialogs {
    /** "Match levels?": [Start] is filled, the other button ("Cancel", or "Later" for an automatic re-match) is plain. */
    fun matchStart(ui: Ui, i: MatchStartInfo, onStart: () -> Unit, onLater: () -> Unit = {}): AlertDialog? =
        ui.roleDialog(if (i.auto) "Match levels again?" else "Match levels?", listOf(scroll(ui, ui.dialogText(CompareText.startText(i)))),
            listOf(DialogButton(if (i.auto) "Later" else "Cancel", DialogRole.CANCEL) { onLater() }, DialogButton("Start", DialogRole.EXPECTED) { onStart() }))

    /** The finished match: [Save] is filled, Discard is plain. One confirmation for the whole set. */
    fun matchResult(ui: Ui, r: MatchResultInfo, onSave: () -> Unit, onDiscard: () -> Unit): AlertDialog? {
        val ctx = ui.col.context
        val parts = ArrayList<View>()
        val (bg, fg) = if (r.matched) ui.pal.okBg to ui.pal.okFg else ui.pal.warnBg to ui.pal.warnFg
        parts += LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = "result-banner"
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10)); background = rounded(bg, ctx.dpF(10), fg, ctx.dp(1))
            addView(TextView(ctx).apply { text = if (r.matched) "\u2713" else "!"; textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(fg); setPadding(0, 0, ctx.dp(12), 0) })
            addView(TextView(ctx).apply { text = "Finished. ${r.summary}"; textSize = 15f; setTextColor(fg) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val table = TableView(ctx, ui.pal).apply {
            tag = "result-table"
            set(listOf("Preset", "Level at 0 dB", "Gain", "Check"), r.rows.map { listOf(it.curve, it.levelText, it.gainText, it.checkText) }, numeric = setOf(1, 2))
        }
        parts += LinearLayout(ctx).apply { setPadding(0, ctx.dp(12), 0, 0); addView(table, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        if (r.changes.isNotEmpty()) {
            parts += ui.dialogText(r.changesTitle, ui.pal.text2, top = 12).apply { tag = "result-changes-title" }
            parts += LinearLayout(ctx).apply { setPadding(0, ctx.dp(4), 0, 0); addView(TableView(ctx, ui.pal).apply {
                tag = "result-changes"
                set(listOf("Preset", "Measured", "Predicted", "Level"), r.changes, numeric = setOf(1, 2, 3))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        }
        if (r.inputText.isNotBlank()) parts += ui.dialogText("Measured with: ${r.inputText}", ui.pal.text2, top = 8).apply { tag = "result-input" }
        if (r.details.isNotBlank()) parts += ui.dialogText(r.details, ui.pal.text, top = 12).apply { tag = "result-details" }
        return ui.roleDialog("Level match finished", listOf(ScrollView(ctx).apply { addView(LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; parts.forEach { addView(it) } }) }),
            listOf(DialogButton("Discard", DialogRole.CANCEL) { onDiscard() }, DialogButton("Save", DialogRole.EXPECTED) { onSave() }))
    }

    /** The level match refused its own result: predicted against measured level changes. Nothing was saved; "Try again" is plain, Close is filled. */
    fun matchRefused(ui: Ui, r: RefusalInfo, onTryAgain: () -> Unit, onClose: () -> Unit, onExport: (() -> Unit)? = null): AlertDialog? {
        val ctx = ui.col.context
        val parts = ArrayList<View>()
        parts += LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = "refusal-banner"
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10)); background = rounded(ui.pal.errBg, ctx.dpF(10), ui.pal.errFg, ctx.dp(1))
            addView(TextView(ctx).apply { text = "!"; textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(ui.pal.errFg); setPadding(0, 0, ctx.dp(12), 0) })
            addView(TextView(ctx).apply { text = "Not trustworthy: ${r.title}"; textSize = 15f; setTextColor(ui.pal.errFg) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        parts += ui.dialogText(r.rowsTitle, ui.pal.text2, top = 12).apply { tag = "refusal-table-title" }
        parts += LinearLayout(ctx).apply { setPadding(0, ctx.dp(4), 0, 0); addView(TableView(ctx, ui.pal).apply {
            tag = "refusal-table"
            set(listOf("Preset", "Predicted", "Measured"), r.rows, numeric = setOf(1, 2))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        parts += ui.dialogText(r.message, ui.pal.text, top = 12).apply { tag = "refusal-text" }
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

    /** "Stop the test?": Stop ends the run, so it is red and not filled; Keep going is quiet. No button is filled. */
    fun blindStop(ui: Ui, onStop: () -> Unit, onKeep: () -> Unit = {}): AlertDialog? =
        ui.roleDialog("Stop the test?", listOf(ui.dialogText("The answers so far are kept on this phone with this speaker, and are added to its next saved session.")),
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
        ui.roleDialog("Match levels first?", listOf(ui.dialogText("The set needs a level match before presets are compared, so that a louder preset does not win. Match the levels now, then the comparison starts.")),
            listOf(DialogButton("Cancel", DialogRole.CANCEL), DialogButton("Match levels", DialogRole.EXPECTED) { onMatch() }))

    private fun scroll(ui: Ui, v: View): View = ScrollView(ui.col.context).apply { addView(v) }
}
