package app.roomeq.android.ui

import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.AppState
import app.roomeq.android.MeterCalActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.engine.CalNames
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.positionsOf
import app.roomeq.android.ma.OtherEqMode

/*
 * The Measure tab of a session (redesign 2026-12, mockup screens 4-6). Before the first spot it starts with the "Before you measure" checklist
 * (Microphone, Mic level, Volume, High-pass, Other EQ on the speaker, Method; Speakers for a stereo pair; the speaker type while it is unknown;
 * the sample rate while it needs confirming), each row showing its value and opening its sheet. Once the first spot is kept the checklist becomes
 * one read-only "Measured with" line. Under it: the spots, the running spot's card, and the forward buttons. The measuring itself (the engine,
 * the mic check, the volume writes) stays in SessionActivity; this file builds the tab and its sheets.
 */

/** One row of the "Before you measure" checklist. [tag] identifies the row for taps ("mic", "level", "vol", "hp", "oeq", "mode", "layout", "sweeps", "rate"). [editable] false: no chevron. */
class ChecklistRow(val tag: String, val title: String, val sub: String?, val value: String?, val editable: Boolean = true, val tone: Tone = Tone.NEUTRAL)

/** One spot of the Measure list: the title ("Spot 1 · main spot"), its second line, the verdict (a tick / "!" in its tone) and the line under it. */
class SpotRow(val title: String, val sub: String?, val verdictMark: String, val verdictTone: Tone)

class MeasureState(
    val spots: List<SpotRow>,
    /** A measurement (or any job) runs: the footer is empty, the spot card has its own Stop. */
    val busy: Boolean,
    val measuring: Boolean,
    /** "Measure another spot" / "Measure the first spot" / "Measure moving mic". */
    val measureLabel: String,
    val canMeasure: Boolean,
    /** The last spot can be removed (its row has a ⋯ menu with "Remove this spot"). */
    val canRemove: Boolean,
    /** The mic has to be checked first (a line under the list). */
    val hint: String? = null,
    /** Individual: the side check after the first spot (red: a silent side, amber: both sides the same), null = nothing to say. */
    val sideCheck: Pair<Tone, String>? = null,
    /** Its two buttons, the first keeps going ("Redo spot" / "Keep Individual"). */
    val sideActions: List<String> = emptyList(),
    /** The spot that is being measured now (null: none): shown as one card under the spots, it goes away by itself when the spot ends. */
    val card: SpotCard? = null,
    /** One line of advice on where to put the mic for the next spot; shown between spots, after at least one spot (null: none). */
    val nextSpotAdvice: String? = null,
    /** The "Before you measure" rows (empty once a spot is kept, and in a saved session). */
    val checklist: List<ChecklistRow> = emptyList(),
    /** The read-only "Measured with" line once the conditions are fixed (null while the checklist shows). */
    val measuredWith: String? = null,
)

class MeasureActions(
    val onSpot: (index: Int) -> Unit = {},
    val onMeasure: () -> Unit = {},
    /** The last spot's ⋯ menu: "Remove this spot". The activity asks first. */
    val onRemove: () -> Unit = {},
    val onStop: () -> Unit = {},
    /** A side-check button ([MeasureState.sideActions] index). */
    val onSideAction: (Int) -> Unit = {},
    /** "Done measuring → Results". */
    val onDone: () -> Unit = {},
    /** A checklist row ([ChecklistRow.tag]). */
    val onRow: (tag: String) -> Unit = {},
    /** "New session with other conditions" (under the Measured with line). */
    val onNewSession: () -> Unit = {},
)

class MeasureTab(private val s: SessionActivity) {
    /** The open Microphone sheet (null: none). */
    private var micSheetNow: Sheet? = null

    /** Builds the tab from the session's state into the shell. */
    fun bind() { draw(state(), actions()) }

    // ------------------------------------------------------------------------------------------------ state

    internal fun state(): MeasureState = with(s) {
        val ses = session
        val busy = ui.busy || previewBusy
        val measuring = busy && !settingVolume
        val rows = positions.mapIndexed { i, p ->
            val (tone, text) = results.verdict(i)
            SpotRow(spotName(p), listOfNotNull(if (p.mode == MeasureMode.SWEEP_SPOTS) "${p.sweeps.size} sweeps" else "moving mic", text.takeIf { tone != Tone.OK && it.isNotEmpty() }).joinToString(" · "), if (tone == Tone.OK) "\u2713" else "!", if (tone == Tone.OK) Tone.OK else Tone.WARN)
        }
        val canAdd = !fromSaved && (ses == null || ses.passes.isEmpty())
        val canRemove = !fromSaved && positions.isNotEmpty() && ses?.passes.isNullOrEmpty() && ses?.fits.isNullOrEmpty()
        val hint = when {
            fromSaved -> "This is a saved session: the spots stay as measured. New spots or other conditions are a new session. Refine a curve from the EQ tab."
            ses != null && ses.passes.isNotEmpty() -> "A refine pass has been measured: more spots would not match it. Start a new session to measure more."
            !micReady() && positions.isEmpty() -> "Check the mic level first (Mic level, above)."
            positions.isEmpty() && setupBlocker() != null -> setupBlocker()
            else -> null
        }
        val first = positions.isEmpty()
        val gate = positions.isEmpty() && setupBlocker() != null
        val sc = ses?.sideCheck?.takeIf { !fromSaved && !sideCheckAck && ses.channelMode == ChannelMode.INDIVIDUAL && positions.size == 2 && ses.passes.isEmpty() && ses.fits.isEmpty() }
        val rows2 = if (ses?.channelMode == ChannelMode.INDIVIDUAL) sideRows() else rows
        val card = spotCard.takeIf { measuring || it?.failedShown == true }
        val advice = SessionActivity.NEXT_SPOT_ADVICE.takeIf { !measuring && !first && canAdd }
        val editable = conditionsEditable()
        val list = if (editable) checklist() else emptyList()
        val mw = if (editable || ses == null) null else measuredWithLine()
        val label = if (!canAdd) "" else if (first) (if (modeMoving) "Measure moving mic" else "Measure the first spot") else (if (modeMoving) "Measure another moving mic" else "Measure another spot")
        MeasureState(rows2, busy, measuring, label, canMeasure = canAdd && !busy && !gate, canRemove = canRemove && !busy, hint = hint,
            sideCheck = if (!canAdd) null else sc?.text()?.let { (if (sc.kind == app.roomeq.android.engine.SideCheck.Kind.SILENT_SIDE) Tone.ERROR else Tone.WARN) to it },
            sideActions = if (!canAdd) emptyList() else sc?.actions() ?: emptyList(),
            card = card, nextSpotAdvice = if (!canAdd) null else advice, checklist = list, measuredWith = mw)
    }

    private fun actions() = MeasureActions(
        onSpot = { i -> s.resultsSide = 0; s.render(); s.results.openSpot(i); s.showScreen("results") },
        onMeasure = { s.measure() },
        onRemove = { openSpotMenu() },
        onStop = { s.askStop() },
        onDone = { s.showScreen("results") },
        onSideAction = { i -> s.sideCheckAction(i) },
        onRow = { tag -> openRow(tag) },
        onNewSession = { s.startNewSession() },
    )

    /** "Measured with volume 90 % · high-pass 30 Hz · 24 dB · other EQ switched off: nothing was on · 48 kHz (from Music Assistant)". */
    internal fun measuredWithLine(): String? {
        val ses = s.session ?: return null
        // "Switched off: nothing was on" reads "switched off: ..." inside the line; an all-capitals word (a mic's name) stays as it is
        fun lower(v: String) = if (v.length > 1 && v[0].isUpperCase() && v[1].isLowerCase()) v.replaceFirstChar { it.lowercase() } else v
        return s.measuredFacts(ses).joinToString(" · ") { (k, v) -> "${if (k == "Other EQ") "other EQ" else k.replaceFirstChar { it.lowercase() }} ${lower(v)}" }
    }

    /** The "Before you measure" rows: what the first spot is measured with. */
    internal fun checklist(): List<ChecklistRow> = with(s) {
        val dev = devices.getOrNull(deviceIdx)
        val cs = calStatus()
        val rows = ArrayList<ChecklistRow>()
        rows += ChecklistRow("mic", "Microphone", dev?.let { AudioInputs.label(it) } ?: "No input chosen",
            when (cs.tone) { Tone.OK -> "Calibrated"; Tone.ERROR -> "Calibration not usable"; else -> "No calibration file" }, tone = if (cs.tone == Tone.OK) Tone.NEUTRAL else cs.tone)
        val lc = level
        rows += ChecklistRow("level", "Mic level", if (lc != null && micReady()) "Room noise ${Fmt.dbfsU(lc.noiseRmsDbfs)} · peak ${Fmt.dbfsU(lc.peakDbfs)}" else "Listens for ${Fmt.withUnit("3", "s")}; no sound is played",
            if (micReady()) "\u2713 Checked" else "Not checked", tone = if (micReady()) Tone.OK else Tone.WARN)
        rows += ChecklistRow("vol", "Volume", "Music Assistant volume", volumeNow?.let { DisplayFmt.volume(Math.round(it).toString()) } ?: "?")
        val hpNow = runCatching { highPassView.value() }
        rows += ChecklistRow("hp", "High-pass", if (otherEqView.adopt) "Uses the speaker's existing filter" else null,
            hpNow.getOrNull()?.let { hpShort(it) } ?: if (hpNow.isFailure) "Cutoff missing" else "Off", tone = if (hpNow.isFailure) Tone.WARN else Tone.NEUTRAL)
        val oeqOff = otherEqView.mode == OtherEqMode.OFF
        val offCount = liveOtherEq?.count { it.enabled }?.let { n -> (n - if (otherEqView.adopt) 1 else 0).coerceAtLeast(0) }
        rows += ChecklistRow("oeq", "Other EQ on the speaker", if (oeqOff && offCount != null && offCount > 0) "${Fmt.count(offCount, "filter")} will be switched off" else null, if (oeqOff) "Switch off while measuring" else "Keep")
        rows += ChecklistRow("mode", "Method", if (modeMoving) "Pink noise while you move the mic, ${Fmt.withUnit(mmSeconds.toInt().toString(), "s")}" else "${sweeps} sweeps per spot", if (modeMoving) "Moving mic" else "Spots")
        rows += channelRows()
        ratePick()?.let { pk ->
            // read from Music Assistant when the session opens; an ambiguous rate is confirmed in its sheet before the first sweep
            val ask = pk.needsConfirm && !pk.userConfirmed && engine?.rateLocked != true
            if (ask) rows += ChecklistRow("rate", "Sample rate", "Music Assistant does not say which rate is the speaker's own: confirm it", "Confirm ${app.roomeq.android.ma.NativeRate.khz(pk.rate)}", tone = Tone.WARN)
        }
        rows
    }

    /** Speakers (Individual / Combined) for a left and right pair, and the speaker type while it is unknown. Nothing before the channels are read. */
    private fun channelRows(): List<ChecklistRow> = with(s) {
        if (!channelsRead()) return@with emptyList<ChecklistRow>()
        val oc = engine?.outputChannels ?: previewOutputChannels
        if (!app.roomeq.android.ma.PlayerChannels.isStereo(oc)) return@with emptyList<ChecklistRow>()
        val layout = AppState.speakerLayouts.get(playerId)
        val rows = ArrayList<ChecklistRow>()
        if (layout == null) rows += ChecklistRow("layout", "Speaker type", "One speaker, or a left and right pair", "Choose", tone = Tone.WARN)
        if (layout == app.roomeq.android.engine.SpeakerLayout.TWO_SIDES) rows += ChecklistRow("sweeps", "Speakers", if (chosenSweeps == ChannelMode.INDIVIDUAL) "Each spot: left, then right" else "Left and right pair",
            when (chosenSweeps) { ChannelMode.INDIVIDUAL -> "Individual"; ChannelMode.COMBINED -> "Combined"; else -> "Choose" }, tone = if (chosenSweeps == null) Tone.WARN else Tone.NEUTRAL)
        rows
    }

    /** Measure rows of an Individual session: one per spot, with its left and right verdicts. */
    private fun sideRows(): List<SpotRow> = with(s) {
        val ses = session ?: return@with emptyList<SpotRow>()
        val st = ses.settings
        val bySide = Side.entries.associateWith { side ->
            val ps = ses.positionsOf(side)
            verdicts.setState(ResultsState(ps, st, SessionMath.rangeHz(cal), speaker, null, null, ses.compressionOf(side), null, emptyList(), spl = splScale()))
            ps.indices.map { verdicts.verdict(it) }
        }
        val names = ses.positionsOf(Side.L).map { it.name }
        if (names.isEmpty()) return@with emptyList<SpotRow>()
        names.mapIndexed { k, _ ->
            val l = bySide[Side.L]!!.getOrNull(k); val r = bySide[Side.R]!!.getOrNull(k)
            // one problem per side (the full list is on Results); "and N more" instead of a bare "+N"
            fun problem(v: Pair<Tone, String>?): String? = v?.takeIf { it.first != Tone.OK && it.second.isNotEmpty() }?.second?.let { t ->
                val more = Regex(""" · \+(\d+)$""").find(t)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val list = t.replace(Regex(""" · \+\d+$"""), "").split(" · ")
                list.first() + (if (list.size - 1 + more > 0) " and ${list.size - 1 + more} more" else "")
            }
            fun part(w: String, v: Pair<Tone, String>?, p: app.roomeq.android.engine.PositionResult?) = "$w: ${p?.let { if (it.mode == MeasureMode.SWEEP_SPOTS) "${it.sweeps.size} sweeps" else "moving mic" } ?: "-"}${problem(v)?.let { ", $it" } ?: ", OK"}"
            val ok = l?.first == Tone.OK && r?.first == Tone.OK
            SpotRow(spotName(ses.positionsOf(Side.L)[k]), part("Left", l, ses.positionsOf(Side.L).getOrNull(k)) + "\n" + part("Right", r, ses.positionsOf(Side.R).getOrNull(k)), if (ok) "\u2713" else "!", if (ok) Tone.OK else Tone.WARN)
        }
    }

    // ------------------------------------------------------------------------------------------------ the view

    /** Draws [st] into the shell (checklist or Measured with, spots, the running spot's card, the footer). */
    fun draw(st: MeasureState, act: MeasureActions) {
        val ui = s.ui; val shell = s.shellView; val a = s
        ui.reset()
        if (st.checklist.isNotEmpty()) {
            ui.cap("Before you measure")
            val c = ui.rowCard()
            st.checklist.forEach { r -> c.row(r.title, r.sub, r.value, chevron = r.editable, valueTone = r.tone, tag = "row-${r.tag}", onClick = if (r.editable && !st.busy) ({ act.onRow(r.tag) }) else null) }
        } else if (st.measuredWith != null) {
            val c = ui.rowCard()
            c.row("Measured with", st.measuredWith, chevron = false, tag = "measured-with")
            if (!st.busy) c.row("New session with other conditions", "This session stays as it is", titleColor = ui.pal.accent, tag = "new-session") { act.onNewSession() }
        }
        val card = st.card
        if (st.spots.isEmpty() && card == null) {
            ui.cap("Spots")
            ui.rowCard().row("No spot measured yet", "Put the mic at ear height where you usually sit, then press the button below.", chevron = false)
        } else if (st.spots.isNotEmpty()) {
            ui.cap("Spots")
            val c = ui.rowCard()
            val last = st.spots.lastIndex
            val more: ((Int) -> (() -> Unit)?) = { i -> if (i == last && st.canRemove && !st.busy) ({ act.onRemove() }) else null }
            st.spots.forEachIndexed { i, r -> c.row(r.title, r.sub, r.verdictMark, valueTone = r.verdictTone, tag = "spot-$i", more = more(i), onClick = { act.onSpot(i) }) }
            if (card == null) ui.caption("Tap a spot to open its results.")
        }
        if (card != null) {
            (card.root.parent as? ViewGroup)?.removeView(card.root)
            ui.add(card.root, top = if (st.spots.isEmpty()) 8 else 12)
        }
        if (card == null) st.nextSpotAdvice?.let { ui.caption(it) }
        st.sideCheck?.let { (tone, msg) ->
            ui.callouts().set(listOf(tone to msg))
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; tag = "side-check" }
            st.sideActions.forEachIndexed { i, label ->
                row.addView(android.widget.Button(a).apply { text = label; tag = "side-action-$i"; Buttons.style(this, ui.pal, i == 0); setOnClickListener { act.onSideAction(i) } },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = a.dp(8) })
            }
            ui.add(row)
        }
        st.hint?.let { ui.callouts().set(listOf(Tone.INFO to it)) }
        if (st.measuring) {
            // the spot card has the Stop button; a job without a card (the screenshot harness, a refine pass) keeps the footer one
            if (card == null) shell.footer(shell.footerButton("Stop measuring", primary = false) { act.onStop() }.also { it.tag = "stop" }) else shell.footer()
        } else {
            val hasSpots = st.spots.isNotEmpty()
            val canGo = st.measureLabel.isNotBlank()
            // with a spot kept the filled button is the way forward (Results), measuring another spot is the quiet one
            val m = shell.footerButton(st.measureLabel, primary = !hasSpots) { act.onMeasure() }.also { it.tag = "measure"; it.isEnabled = st.canMeasure && !st.busy }
            // during an Individual side check the side-check buttons are the expected next step (one filled button), so Done is quiet then
            val d = shell.footerButton("Done measuring \u2192 Results", primary = st.sideActions.isEmpty()) { act.onDone() }.also { it.tag = "done"; it.isEnabled = !st.busy }
            // a saved session cannot take new spots: its measure button has no label, so it is left out (Done still leads on to Results)
            val buttons = if (hasSpots && canGo) listOf(d, m) else if (hasSpots) listOf(d) else listOfNotNull(m.takeIf { canGo })
            shell.footer(*buttons.toTypedArray())
        }
    }

    // ------------------------------------------------------------------------------------------------ the checklist's sheets

    /** A checklist row was tapped: its sheet (Mic level runs the check straight away). */
    internal fun openRow(tag: String) {
        when (tag) {
            "mic" -> micSheet()
            "level" -> s.levelCheck()
            "mode" -> modeSheet()
            "vol" -> holderSheet("Volume", null, listOf(s.volumeHolder), "Done") { s.refreshVolume(force = true) }.also { s.refreshVolume(force = true) }
            "hp" -> holderSheet("High-pass", null, listOf(s.hpHolder), "Done")
            "oeq" -> holderSheet("Other EQ on this speaker", null, listOf(s.oeqHolder), "Done")
            "layout" -> layoutSheet()
            "sweeps" -> sweepsSheet()
            "rate" -> rateSheet()
        }
    }

    /** A bottom sheet that hosts [holders] (views built once, moved in and out); closing hands them back and redraws. */
    private fun holderSheet(title: String, text: String?, holders: List<View>, done: String, onClose: () -> Unit = {}): Sheet {
        s.refreshHighPass()
        val sh = s.ui.sheet().title(title).text(text)
        holders.forEach { h -> (h.parent as? ViewGroup)?.removeView(h); sh.add(h, top = 0) }
        sh.primary(done) { sh.dismiss() }
        sh.onDismiss = { holders.forEach { h -> (h.parent as? ViewGroup)?.removeView(h) }; onClose(); s.render() }
        return sh.show()
    }

    /** Method: Spots or Moving mic, sweeps per spot or the moving-mic time, the main spot, and the test sounds' sample rate. */
    internal fun modeSheet(): Sheet = with(s) {
        val sh = ui.sheet().title("Method")
        sh.root.tag = "sheet-mode"
        var moving = modeMoving
        fun numberField(v: String) = android.widget.EditText(this).apply {
            setText(v); inputType = android.text.InputType.TYPE_CLASS_NUMBER; isSingleLine = true; textSize = 16f
            setTextColor(ui.pal.text); minHeight = dp(48)
        }
        val sweepsEdit = numberField(sweeps.toString())
        val mmEdit = numberField(mmSeconds.toInt().toString())
        val mlp = CheckBox(this).apply { text = "The next spot is the main spot"; isChecked = nextIsMlp; textSize = 14f; setTextColor(ui.pal.text) }
        fun draw() {
            sh.body.removeAllViews()
            sh.option("Spots (sweeps)", "A few sweeps per spot, the mic nudged a few inches between them.", on = !moving, tag = "mode-spots") { moving = false; draw() }
            sh.option("Moving mic (pink noise)", "Pink noise plays while you move the mic slowly around the listening area.", on = moving, tag = "mode-moving") { moving = true; draw() }
            sh.note(if (moving) "Moving-mic time (seconds)" else "Sweeps per spot")
            (if (moving) mmEdit else sweepsEdit).let { e -> (e.parent as? ViewGroup)?.removeView(e); sh.add(e) }
            if (positions.none { it.isMlp }) sh.add(mlp)
            sh.note(FitText.MLP_DEFINITION, top = 4)
            // the test sounds' sample rate (read from Music Assistant when the session opens)
            ratePick()?.let { pk ->
                sh.note("Advanced", top = 14)
                val r = engine?.sessionRate()
                val value = r?.let { rateValue(it) } ?: app.roomeq.android.ma.NativeRate.khz(pk.rate)
                // changeable only while Music Assistant leaves the speaker's own rate open (as the checklist's Sample rate row); otherwise read only
                val ask = pk.needsConfirm && !pk.userConfirmed && engine?.rateLocked != true
                if (ask) sh.option("Test-sound sample rate", "Confirm ${app.roomeq.android.ma.NativeRate.khz(pk.rate)}", on = false, tag = "mode-rate") { sh.dismiss(); rateSheet() }
                else sh.note("Test-sound sample rate: $value", top = 4).also { it.tag = "mode-rate-value" }
            }
        }
        draw()
        sh.primary("Done") {
            sweepsEdit.text.toString().toIntOrNull()?.takeIf { it in 1..10 }?.let { sweeps = it }
            mmEdit.text.toString().toDoubleOrNull()?.takeIf { it in 5.0..300.0 }?.let { mmSeconds = it }
            modeMoving = moving; nextIsMlp = mlp.isChecked
            sh.dismiss()
        }
        sh.onDismiss = { render() }
        sh.show()
    }

    /** Microphone: the input, its calibration file, and the last level check. */
    internal fun micSheet(): Sheet = with(s) {
        val sh = ui.sheet().title("Microphone")
        sh.root.tag = "sheet-mic"
        fun draw() {
            sh.body.removeAllViews()
            if (devices.isEmpty()) sh.note("No audio input found. Plug in the USB mic.")
            devices.forEachIndexed { i, d -> sh.option(AudioInputs.label(d), null, on = i == deviceIdx, tag = "mic-$i") { if (input.isOpen && positions.isNotEmpty()) ui.toast("The mic stays as it is for the whole session (fixed gain).") else { deviceIdx = i; loadCal(); draw() } } }
            val cs = calStatus()
            sh.add(Callouts.callout(this, ui.pal, cs.tone, cs.line, plain = true).apply { tag = "cal-status" }, top = 10)
            level?.let { l ->
                val sc = splScale()
                val kv = KvList(this, ui.pal).apply { set(listOf("Room noise (RMS)" to Fmt.dbfsU(l.noiseRmsDbfs), "Peak" to Fmt.dbfsU(l.peakDbfs)) + (if (sc != null) listOf("Room noise (${sc.unitTag()})" to sc.text(l.noiseRmsDbfs).substringBefore(" (")) else emptyList()) + listOf("Clipped samples" to l.clippedSamples.toString(), "Sample rate" to Fmt.hzU(l.sampleRate.toDouble()))) }
                sh.add(kv, top = 10)
                shownDriftNote()?.let { n -> sh.add(Callouts.callout(this, ui.pal, Tone.WARN, n, plain = true).apply { tag = "drift-note" }, top = 8) }
                sh.note(if (l.warnings.isEmpty()) "Keep the mic gain and the speaker volume the same for the whole session." else l.warnings.joinToString(" "), top = 6)
            }
        }
        draw()
        sh.secondary("Load calibration file") { pickFile(SessionActivity.REQ_CAL) }
        if (!fromSaved) sh.secondary("Calibrate dB SPL with an SPL meter") { startActivity(MeterCalActivity.intent(this, playerId, speaker, device()?.let { AudioInputs.key(it) })) }
        sh.primary("Check the mic level (no sound)") { levelCheck() }
        sh.onDismiss = { micSheetNow = null; render() }
        micSheetNow = sh
        sh.show()
    }

    /** Called after the level check or a calibration file: closes the mic sheet when it is open. */
    internal fun closeMicSheet() { micSheetNow?.let { micSheetNow = null; it.dismiss() } }
    /** True while the mic picker is open (tests). */
    internal fun micSheetOpen() = micSheetNow?.isShowing == true
    internal fun refreshMicSheet() { micSheetNow?.takeIf { it.isShowing }?.let { micSheet() } }

    internal fun layoutSheet(): Sheet = SpeakerTypeSheet.build(s.ui, s.playerId, s.speaker, s.log) { picked ->
        if (picked == app.roomeq.android.engine.SpeakerLayout.ONE) s.chosenSweeps = null
    }.also { it.onDismiss = { s.render() } }.show()

    /** Speakers of a pair: Individual (left, then right; recommended) or Combined (both at once). */
    internal fun sweepsSheet(): Sheet = with(s) {
        val sh = ui.sheet().title("Speakers").text("How each spot measures the left and right sides.")
        sh.root.tag = "sheet-sweeps"
        var pick = chosenSweeps
        lateinit var done: android.widget.Button
        fun draw() {
            sh.body.removeAllViews()
            sh.option("Individual (left, then right) · recommended", app.roomeq.android.engine.ChannelPlan.INDIVIDUAL_TEXT, on = pick == ChannelMode.INDIVIDUAL, tag = "sweeps-individual") { pick = ChannelMode.INDIVIDUAL; draw() }
            sh.option("Combined (both at once)", app.roomeq.android.engine.ChannelPlan.COMBINED_TEXT, on = pick == ChannelMode.COMBINED, tag = "sweeps-combined") { pick = ChannelMode.COMBINED; draw() }
            done.isEnabled = pick != null
        }
        done = sh.primary("Done", enabled = pick != null) { chosenSweeps = pick; pick?.let { log.add("Sweeps: ${it.key}") }; sh.dismiss() }.also { it.tag = "done" }
        draw()
        sh.onDismiss = { render() }
        sh.show()
    }

    /** The rate-confirm sheet: what Music Assistant reports, the candidates, "Use the selected rate". Before the first sweep only. */
    internal fun rateSheet(): Sheet? = with(s) {
        val e = engine
        val pk = ratePick() ?: return null
        val sh = ui.sheet().title("Sample rate").text("The test sounds should be made at the rate $speaker plays natively, so Music Assistant does not resample them. ${pk.reason.replaceFirstChar { it.uppercase() }}.")
        sh.root.tag = "sheet-rate"
        var pick = pk.rate
        fun draw() {
            sh.body.removeAllViews()
            sh.note("What Music Assistant reports", top = 0)
            sh.add(TextView(this).apply { text = reportedText(pk.reported); textSize = 14f; setTextColor(ui.pal.text); setTextIsSelectable(true) })
            pk.warnings.forEach { w -> sh.add(Callouts.callout(this, ui.pal, Tone.WARN, w)) }
            sh.note("Rate for the test sounds")
            (listOf(pk.rate) + pk.candidates).distinct().forEach { r ->
                sh.option(app.roomeq.android.ma.NativeRate.khz(r), if (r == pk.rate) "Suggested from what Music Assistant reports" else null, on = pick == r, tag = "rate-$r") { pick = r; draw() }
            }
        }
        draw()
        sh.primary("Use the selected rate") {
            runCatching { (e ?: throw IllegalStateException("not connected")).choosePlaybackRate(pick) }.onSuccess { log.add("Sample rate confirmed by you: ${app.roomeq.android.ma.NativeRate.khz(pick)}") }.onFailure { err -> val say = PlainError.say(err); ui.showError("Sample rate", say.plain, details = say.details) }
            sh.dismiss()
        }.tag = "rate-use"
        sh.secondary("Cancel").tag = "cancel"
        sh.onDismiss = { render() }
        sh.show()
    }

    /** What Music Assistant reports about the speaker's rates, in plain words (the raw line stays in the log and the export). */
    private fun reportedText(r: app.roomeq.android.ma.PlayerRates): String {
        val list = r.supported?.joinToString(", ") { "${app.roomeq.android.ma.NativeRate.khz(it.rate)} (${it.bits}-bit)" }
        return (if (list == null) "It does not list the rates this speaker takes." else "Rates this speaker takes: $list.") +
            (r.flowModeSampleRate?.let { " Stream rate setting: $it." } ?: "")
    }

    // ------------------------------------------------------------------------------------------------ the spots' menu

    /** The last spot's ⋯ menu: it holds Remove, which asks before anything is deleted (the recorder cannot bring a removed spot back, so no Undo). */
    internal fun openSpotMenu(): Sheet? = with(s) {
        if (ui.busy || positions.isEmpty()) return null
        val name = spotName(positions.last().name)
        ui.sheet().title(name).text("Its sweeps and results are part of this session.").also { sh ->
            sh.danger("Remove this spot") { sh.dismiss(); askRemoveLastSpot() }
            sh.secondary("Cancel")
        }.show()
    }

    internal fun askRemoveLastSpot(): android.app.AlertDialog? = with(s) {
        if (ui.busy || positions.isEmpty()) return null
        val name = spotName(positions.last().name)
        ui.confirmDestructive("Remove $name?", "Its sweeps and results are deleted from this session.", ok = "Remove", cancel = "Keep") { removeLastSpot() }
    }
}
