package app.roomeq.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.capture.displayNameOf
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.SessionFileException
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.engine.enabledChainBands
import app.roomeq.android.engine.parametricBandsLenient
import app.roomeq.android.ui.Buttons
import app.roomeq.android.ui.CompareBack
import app.roomeq.android.ui.FitText
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.HomeText
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.ResultsView
import app.roomeq.android.ui.Shell
import app.roomeq.android.ui.Sheet
import app.roomeq.android.ui.Tone
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.UndoFlow
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.menuItem
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One speaker's page (redesign 2026-12, mockup screen 2), opened from a row of the speakers list. From the top: what is on the speaker now
 * (from this phone's records, plus the speaker's DSP read once when the page opens: read only) with Undo beside it, the sessions of this speaker
 * (row ⋯ and press-and-hold: Export, Delete), the tools (Listen and compare, Speaker DSP) and a filled New measurement at the bottom. The header ⋯
 * holds Speaker type and Import session. Back returns to the speakers list.
 */
class SpeakerActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var shell: Shell
    internal var playerId = ""; private set
    internal var speaker = ""; private set
    private var grouped = false
    private var sessions: List<SessionSummary> = emptyList()
    /** The speaker's DSP config as read when the page opened (read only; null: not read yet or the read failed). */
    private var dsp: JsonObject? = null
    private var dspError: String? = null
    private val preview get() = intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)
    /** "Now" for the dates; the screenshot test fixes it. */
    internal var nowMs: () -> Long = System::currentTimeMillis
    internal val shellView: Shell get() = shell
    internal val uiView: Ui get() = ui
    /** The sheet last opened by this screen (tests tap inside it). */
    internal var lastSheet: Sheet? = null; private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        playerId = intent.getStringExtra(EXTRA_PLAYER) ?: ""
        speaker = intent.getStringExtra(EXTRA_NAME) ?: playerId
        grouped = intent.getBooleanExtra(EXTRA_GROUPED, false)
        ui = Ui(this, AppState.connLog)
        shell = Shell(this, ui)
        shell.onBack { finish() }
        shell.backDescription("Back to the speakers")
        shell.onMenu { speakerMenu() }
        shell.bar(emptyList(), "") {}
        shell.show()
        render()
        if (!preview) readSpeaker()
    }

    override fun onResume() { super.onResume(); if (!preview) loadSessions() }
    override fun onDestroy() { ui.shutdown(); super.onDestroy() }

    private fun layoutText(): String = when (AppState.speakerLayouts.get(playerId)) {
        SpeakerLayout.ONE -> "One speaker"
        SpeakerLayout.TWO_SIDES -> "Stereo pair"
        else -> "Speaker type not set"
    }

    // ------------------------------------------------------------------------------------------------ the screen

    internal fun render() {
        shell.header(speaker, null, "${layoutText()} · Music Assistant")
        ui.reset()
        stateCard()
        ui.cap("Sessions")
        val card = ui.rowCard()
        val mine = sessions.filter { it.playerId == playerId }.sortedByDescending { it.createdAtMs }
        val on = HomeText.onSpeaker(mine)
        if (mine.isEmpty()) card.row("No sessions yet", "New measurement starts one. Import a session file from ⋯.", chevron = false, tag = "no-sessions")
        mine.forEach { s ->
            card.row(HomeText.whenText(s.createdAtMs, nowMs()), sessionLine(s), pill = if (s.id in on) "Applied" else null, tag = "session-${s.id}",
                more = { sessionMenu(s) }, onLongClick = { sessionMenu(s) }) { openSaved(s.id) }
        }
        ui.cap("Tools")
        val tools = ui.rowCard()
        tools.row("Listen and compare", "Level match, A/B, blind test", enabled = !grouped, tag = "row-compare") { openCompare() }
        tools.row("Speaker DSP", dspLine(), tag = "row-dsp") { dspSheet() }
        shell.footer(shell.footerButton("New measurement") { openSession() }.also { it.tag = "new-measurement" })
    }

    /** "3 spots · 1 curve", and "stopped partway" for a session that did not end. */
    private fun sessionLine(s: SessionSummary): String = listOfNotNull(
        Fmt.count(s.positions, "spot"),
        (s.curves ?: 0).takeIf { it > 0 }?.let { Fmt.count(it, "curve") } ?: if (s.fits > 0) Fmt.count(s.fits, "fit") else "no curve yet",
        if (s.status == SessionStatus.IN_PROGRESS) "stopped partway" else null,
    ).joinToString(" · ")

    /** "On the speaker now", from this phone's records; the DSP read adds what the speaker reported. Undo sits beside it and names what it restores. */
    private fun stateCard() {
        val snap = AppState.snapshots.last(playerId)
        val st = HomeText.speakerState(playerId, sessions, snap?.label, nowMs(), stereoPair = AppState.speakerLayouts.get(playerId) == SpeakerLayout.TWO_SIDES)
        ui.cap("On the speaker now")
        val card = ui.rowCard()
        val from = st.applied?.let { a -> " from the session of ${HomeText.whenInline(a.createdAtMs, nowMs())}" } ?: ""
        val sub = listOfNotNull(
            st.applied?.appliedAtMs?.let { "Applied ${HomeText.whenInline(it, nowMs())}$from" },
            readBackLine(),
        ).joinToString("\n").ifEmpty { null }
        card.row(st.state.removePrefix("Room EQ on · ").let { if (st.onSpeaker) it else st.state }, sub, chevron = false, tag = "state-now")
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(14), 0, dp(14), dp(12)) }
        row.addView(android.widget.Button(this).apply {
            text = snap?.let { "Undo: back to before ${FitText.timeShort(it.takenAtMillis)}" } ?: "Nothing to undo"
            tag = "undo"; isEnabled = snap != null && !grouped; Buttons.style(this, ui.pal, false); setOnClickListener { undo() }
        }, LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.custom(row)
    }

    /** What the DSP read says about this app's filter (null: not read). */
    private fun readBackLine(): String? {
        val d = dsp ?: return dspError?.let { "The speaker could not be read: $it" }
        val idx = runCatching { AppState.editor.locate(playerId, d) }.getOrNull()
        val bands = idx?.let { i -> runCatching { parametricBandsLenient(AppState.editor.filters(d)[i] as JsonObject).bands.size }.getOrNull() }
        return if (bands != null) "Read from the speaker: this app's fit, ${Fmt.count(bands, "filter")}" else "Read from the speaker: no fit from this app"
    }

    private fun dspLine(): String {
        val d = dsp ?: return "The speaker's filter chain, read only"
        val n = AppState.editor.filters(d).size
        val enabled = (d["enabled"] as? JsonPrimitive)?.content == "true"
        return "${Fmt.count(n, "filter")} in the chain · DSP ${if (enabled) "on" else "off"}"
    }

    // ------------------------------------------------------------------------------------------------ sheets and menus

    private fun show(sh: Sheet): Sheet { lastSheet = sh; sh.onDismiss = { render() }; return sh.show() }

    /** The header ⋯: Speaker type and Import session. */
    internal fun speakerMenu(): Sheet {
        val sh = ui.sheet().title(speaker)
        sh.root.tag = "sheet-speaker-menu"
        menuItem(this, ui.pal, sh, "Speaker type", "menu-speaker-type", layoutText()) { sh.dismiss(); speakerTypeSheet() }
        menuItem(this, ui.pal, sh, "Import session", "menu-import", "A session file exported from this app") { sh.dismiss(); pickImport() }
        sh.secondary("Close").tag = "close"
        return show(sh)
    }

    internal fun speakerTypeSheet(): Sheet = show(speakerTypeSheet(this, ui, playerId, speaker, AppState.connLog) {})

    /** A session row's ⋯ (and press-and-hold): Export and a red Delete that asks first. */
    internal fun sessionMenu(s: SessionSummary): Sheet {
        val sh = ui.sheet().title(HomeText.whenText(s.createdAtMs, nowMs())).text(sessionLine(s))
        sh.root.tag = "sheet-session-menu"
        menuItem(this, ui.pal, sh, "Export session", "menu-export", "Opens the session and saves it to Downloads/RoomEQ") { sh.dismiss(); exportSaved(s.id) }
        menuItem(this, ui.pal, sh, "Delete session", "menu-delete-session", "Removes it from this phone.", ui.pal.danger) { sh.dismiss(); askDelete(s) }
        sh.secondary("Close").tag = "close"
        return show(sh)
    }

    /** "Delete this session?" with a red Delete and a quiet Keep. Never touches the speaker. Returns the dialog (for the tests). */
    internal fun askDelete(s: SessionSummary) = ui.confirmDestructive("Delete this session?", "${s.speakerName}, ${HomeText.whenText(s.createdAtMs, nowMs())}. This can't be undone. The speaker's EQ is not changed.", "Delete", cancel = "Keep") { delete(s.id) }

    private fun delete(id: String) {
        val existed = AppState.sessionStore.delete(id)
        ui.toast(if (existed) "Session deleted." else "That session was already gone.")
        sessions = sessions.filter { it.id != id }
        render()
        if (!preview) loadSessions()
    }

    /** The speaker's DSP chain, read only: its state, the filters in order and this app's fit. */
    internal fun dspSheet(): Sheet {
        val sh = ui.sheet().title("Speaker DSP").text("What $speaker has now, as Music Assistant reported it when this page opened. Nothing here changes the speaker.")
        sh.root.tag = "sheet-dsp"
        val d = dsp
        if (d == null) sh.note(dspError?.let { "The speaker could not be read: $it" } ?: if (AppState.secure.hasToken()) "Reading the speaker…" else "Connect Music Assistant in Settings first.")
        else ui.within(sh.body) { speakerFacts(d) }
        sh.secondary("Close").tag = "close"
        return show(sh)
    }

    /** The speaker's notes, DSP chain and this app's EQ (built into the current [ui] target). */
    private fun speakerFacts(d: JsonObject) {
        val enabled = (d["enabled"] as? JsonPrimitive)?.content == "true"
        val oursIdx = runCatching { AppState.editor.locate(playerId, d) }.getOrNull()
        val undoSteps = (AppState.snapshots as? PrefsSnapshotStore)?.count(playerId) ?: 0
        val facts = intent.getStringArrayExtra(EXTRA_FACTS)
        ui.kv().set(listOfNotNull(
            facts?.getOrNull(0)?.let { "State" to it },
            facts?.getOrNull(1)?.let { "Volume" to it },
            "DSP" to (if (enabled) "On" else "Off"),
            "Speaker type" to layoutText(),
            facts?.getOrNull(2)?.let { "Player provider (Music Assistant)" to it },
            "Undo steps stored" to undoSteps.toString(),
        ))
        val notes = ArrayList<Pair<Tone, String>>()
        if (grouped) notes += Tone.WARN to "Grouped: Music Assistant turns DSP off for grouped players. Ungroup it to measure."
        if (oursIdx == null) notes += Tone.INFO to (
            if (AppState.editor.hasFingerprint(playerId)) "This app's fit on this speaker was changed or removed in Music Assistant, so it is treated as yours and left alone. The next Apply adds a new one."
            else "No fit from this app on this speaker yet.")
        ui.callouts().set(notes)
        val filters = AppState.editor.filters(d)
        val rows = filters.mapIndexed { i, f ->
            val o = f as JsonObject
            val type = (o["type"] as? JsonPrimitive)?.content ?: "?"
            val on = (o["enabled"] as? JsonPrimitive)?.content != "false"
            val bands = if (type == "parametric_eq") parametricBandsLenient(o).let { lb -> "${lb.bands.size}${if (lb.skipped > 0) " (+${lb.skipped} unknown)" else ""}" } else "-"
            listOf("${i + 1}", type.replace('_', ' ') + if (i == oursIdx) " (this app)" else "", if (on) "On" else "Off", bands)
        }
        ui.caption("DSP filters on this speaker").apply { textSize = 14f; setTextColor(ui.pal.text) }
        ui.table().set(listOf("#", "Filter", "State", "Bands"), rows, numeric = setOf(0, 3), highlight = setOfNotNull(oursIdx), empty = "No filters.")
        val ourBands = oursIdx?.let { parametricBandsLenient(filters[it] as JsonObject).bands } ?: emptyList()
        if (ourBands.isNotEmpty()) {
            ui.caption("This app's fit").apply { textSize = 14f; setTextColor(ui.pal.text) }
            ui.table().set(listOf("#", "Type", "Frequency", "Gain (dB)", "Q"),
                ourBands.mapIndexed { i, b -> listOf("${i + 1}", ResultsView.typeName(b.type), Fmt.hzU(b.frequency), Fmt.dbSigned(b.gain), Fmt.q(b.q)) }, numeric = setOf(0, 2, 3, 4))
        }
    }

    // ------------------------------------------------------------------------------------------------ data and navigation

    private fun loadSessions() {
        AppState.background.execute {
            val l = runCatching { AppState.sessionStore.list() }.getOrDefault(emptyList())
            ui.main.post { if (!isDestroyed) { sessions = l; render() } }
        }
    }

    /** Screenshot and UI tests: the sessions as given. */
    internal fun previewSessions(list: List<SessionSummary>) { sessions = list; render() }
    /** Screenshot and UI tests: the speaker's DSP as if read. */
    internal fun previewDsp(d: JsonObject?) { dsp = d; render() }

    /** One read of the speaker's DSP (read only), for the state card and the Speaker DSP sheet. */
    private fun readSpeaker() {
        if (!AppState.secure.hasToken() || playerId.isEmpty()) return
        AppState.background.execute {
            val r = runCatching { AppState.connection.getDsp(playerId) }
            ui.main.post {
                if (isDestroyed) return@post
                r.onSuccess { dsp = it; dspError = null }.onFailure { dspError = PlainError.say(it).plain; AppState.connLog.error("Reading $speaker", it) }
                render()
            }
        }
    }

    private fun openSession() {
        if (grouped) { ui.toast("$speaker is grouped: ungroup it in Music Assistant first."); return }
        startActivity(Intent(this, SessionActivity::class.java).putExtra("player_id", playerId).putExtra("name", speaker).putExtra("kind", "RAW"))
    }

    private fun openSaved(id: String) { startActivity(Intent(this, SessionActivity::class.java).putExtra("id", id)) }

    /** Export of a saved session: the session opens and saves its export to Downloads/RoomEQ (the same export as its own ⋯ menu). */
    private fun exportSaved(id: String) { startActivity(Intent(this, SessionActivity::class.java).putExtra("id", id).putExtra(SessionActivity.EXTRA_THEN, SessionActivity.THEN_EXPORT)) }

    private fun openCompare() {
        if (grouped) { ui.toast("$speaker is grouped: ungroup it in Music Assistant first."); return }
        startActivity(CompareActivity.intent(this, playerId, speaker, null, null, origin = CompareBack.ORIGIN_SPEAKER))
    }

    private fun undo() {
        val snap = AppState.snapshots.last(playerId) ?: run { ui.toast("Nothing to undo for $speaker."); return }
        val chainBands = enabledChainBands(snap.config).size
        ui.confirmFacts("Undo the last change on $speaker?", listOf(
            "Restores the setup from before" to snap.label,
            "Saved" to FitText.dateTime(snap.takenAtMillis),
            "Active EQ bands then" to chainBands.toString(),
        ), "If music is playing, Music Assistant restarts playback.", "Undo") { runUndo(snap.label, force = false) }
    }

    private fun runUndo(label: String, force: Boolean) {
        ui.run("Undoing", { AppState.dspService().undoChecked(playerId, force) }) { res ->
            UndoFlow.handle(ui, res, undoForced = { runUndo(label, force = true) },
                onNothing = { ui.status("Nothing was restored: no undo entry was left for $speaker.", Tone.WARN); render() },
                onRestored = { ui.status("Restored $speaker's setup from before \"$label\".", Tone.OK); render(); readSpeaker() })
        }
    }

    private fun pickImport() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, REQ_IMPORT)
    }

    @Deprecated("simple Activity result")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(req, res, data)
        if (req != REQ_IMPORT || res != RESULT_OK) return
        val uri = data?.data ?: return
        val name = displayNameOf(contentResolver, uri)
        ui.run("Importing $name", {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: throw IllegalStateException("the file could not be opened")
            try { AppState.sessionStore.import(text).let { (s, had) -> (if (had) "$name: this phone already has that session (${s.speakerName}); nothing was changed." else "Imported ${s.speakerName}: ${Fmt.count(s.positions.size, "spot")}, ${Fmt.count(s.fits.size, "fit")}.") to (null as SessionFileException?) } }
            catch (e: SessionFileException) { "" to e }
        }) { (msg, err) ->
            if (err != null) {
                // plain words in the banner and the dialog; the file's own error text sits under "Details"
                val say = PlainError.say(err)
                val plain = "$name was not imported and nothing on this phone was changed. ${say.plain}"
                ui.status(plain, Tone.ERROR); ui.showError("Session file", plain, details = say.details)
            } else { loadSessions(); ui.toast(msg) }
        }
    }

    companion object {
        const val EXTRA_PLAYER = "player_id"
        const val EXTRA_NAME = "name"
        const val EXTRA_GROUPED = "grouped"
        const val EXTRA_AVAILABLE = "available"
        /** What Music Assistant said about the player when the list was read: playback state, volume, player provider (shown in Speaker DSP). */
        const val EXTRA_FACTS = "facts"
        const val REQ_IMPORT = 31

        fun intent(ctx: Context, playerId: String, name: String, grouped: Boolean = false, available: Boolean = true): Intent =
            Intent(ctx, SpeakerActivity::class.java).putExtra(EXTRA_PLAYER, playerId).putExtra(EXTRA_NAME, name).putExtra(EXTRA_GROUPED, grouped).putExtra(EXTRA_AVAILABLE, available)

        /**
         * "Speaker type": one speaker, or a left and right pair (remembered per speaker). The same sheet on the speaker page (⋯) and on the
         * session's checklist; [onPicked] runs after the answer is stored.
         */
        internal fun speakerTypeSheet(a: Activity, ui: Ui, playerId: String, speaker: String, log: EventLog, onPicked: (String) -> Unit): Sheet {
            val sh = ui.sheet().title("Speaker type").text(app.roomeq.android.engine.ChannelPlan.LAYOUT_QUESTION + " Music Assistant sends stereo to it; this is remembered for $speaker.")
            sh.root.tag = "sheet-layout"
            var pick = AppState.speakerLayouts.get(playerId)
            lateinit var done: android.widget.Button
            fun draw() {
                sh.body.removeAllViews()
                sh.option("Left and right pair", "Two drivers or boxes that play different sides.", on = pick == SpeakerLayout.TWO_SIDES, tag = "layout-pair") { pick = SpeakerLayout.TWO_SIDES; draw() }
                sh.option("One speaker", "One box; both channels play the same thing (most single smart speakers).", on = pick == SpeakerLayout.ONE, tag = "layout-one") { pick = SpeakerLayout.ONE; draw() }
                done.isEnabled = pick != null
            }
            done = sh.primary("Done", enabled = pick != null) {
                pick?.let { AppState.speakerLayouts.put(playerId, it); log.add("Speaker type: ${if (it == SpeakerLayout.ONE) "one speaker" else "left and right pair"} (remembered for $speaker)"); onPicked(it) }
                sh.dismiss()
            }.also { it.tag = "done" }
            draw()
            return sh
        }
    }
}
