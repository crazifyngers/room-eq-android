package app.roomeq.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.roomeq.android.capture.displayNameOf
import app.roomeq.android.engine.SessionFileException
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.engine.enabledChainBands
import app.roomeq.android.engine.parametricBandsLenient
import app.roomeq.android.ma.DspSnapshot
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.PlayerChannels
import app.roomeq.android.ma.UndoResult
import app.roomeq.android.ui.CompareBack
import app.roomeq.android.ui.FitText
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.HomeText
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.ResultsView
import app.roomeq.android.ui.SpeakerTypeSheet
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.UndoFlow
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF
import app.roomeq.android.ui.kit.AppScreen
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.Badge
import app.roomeq.android.ui.kit.BottomActionBar
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.ChainList
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.LeadState
import app.roomeq.android.ui.kit.ListGroup
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.Snackbar
import app.roomeq.android.ui.kit.StateCard
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One speaker's page (redesign 2026-12, mockup screen 2), opened from a row of the speakers list. From the top: what is on the speaker now
 * (from this phone's records, plus the speaker's DSP read each time the page shows: read only) with Undo beside it, the sessions of this speaker
 * (tap opens; the row's ⋯ and press-and-hold give Export and Delete), the tools (Listen and compare, Speaker DSP) and a filled New measurement at
 * the bottom. The header ⋯ holds Speaker type and Import session. Undo and the Speaker DSP view are bottom sheets. Back returns to the speakers list.
 */
class SpeakerActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var screen: AppScreen
    internal var playerId = ""; private set
    internal var speaker = ""; private set
    private var grouped = false
    private var sessions: List<SessionSummary> = emptyList()
    /**
     * The speaker's DSP config as last read (read only; null: not read yet or the read failed). It may be older than a save made since, so
     * ownership is only looked up in it ([app.roomeq.android.ma.DspEditor.ownedIn]), never settled from it.
     */
    private var dsp: JsonObject? = null
    private var dspError: String? = null
    /** Music Assistant's output_channels of the speaker as last read (read only): "stereo", "left", ... null when it did not report one. */
    private var channels: String? = null
    private var channelsRead = false
    private var channelsFailed = false
    private val preview get() = intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)
    /** "Now" for the dates; the screenshot test fixes it. */
    internal var nowMs: () -> Long = System::currentTimeMillis
    internal val screenView: AppScreen get() = screen
    internal val uiView: Ui get() = ui
    /** The sheet last opened by this screen (tests tap inside it). */
    internal var lastSheet: BottomSheetView? = null; private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        playerId = intent.getStringExtra(EXTRA_PLAYER) ?: ""
        speaker = intent.getStringExtra(EXTRA_NAME) ?: playerId
        grouped = intent.getBooleanExtra(EXTRA_GROUPED, false)
        ui = Ui(this, AppState.connLog)
        screen = AppScreen(this)
        screen.onBack("Back to the speakers") { finish() }
        screen.action(Icon.MORE, "Speaker type and Import session", "header-menu") { speakerMenu() }
        screen.show()
        render()
    }

    /** The sessions and the DSP are read again every time the page shows (a session opened from here may have applied or undone since). */
    override fun onResume() { super.onResume(); if (!preview) { loadSessions(); readSpeaker() } }
    override fun onDestroy() { ui.shutdown(); super.onDestroy() }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        if (BottomSheetView.handleBack(screen.root)) return
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun layoutText(): String = when (AppState.speakerLayouts.get(playerId)) {
        SpeakerLayout.ONE -> "One speaker"
        SpeakerLayout.TWO_SIDES -> "Stereo pair"
        else -> "Speaker type not set"
    }

    // ------------------------------------------------------------------------------------------------ the screen

    internal fun render() {
        screen.title(speaker, "${layoutText()} · Music Assistant")
        screen.clear()
        stateCard()
        screen.label("Sessions")
        val list = ListGroup(this)
        val mine = sessions.filter { it.playerId == playerId }.sortedByDescending { it.createdAtMs }
        val on = HomeText.onSpeaker(mine)
        if (mine.isEmpty()) list.add(ValueRow(this, "No sessions yet", "New measurement starts one. Import a session file from ⋯.").also { it.tag = "no-sessions" })
        mine.forEach { x -> list.add(sessionRow(x, applied = x.id in on)) }
        screen.add(list)
        screen.label("Tools")
        val tools = ListGroup(this)
        val compare = ValueRow(this, "Listen and compare", "Level match, A/B, blind test", Icon.EAR, LeadState.NEUTRAL, Trailing.Chevron) { openCompare() }
        compare.tag = "tool-compare"
        if (grouped) compare.alpha = 0.5f   // still tappable: the tap says why it does not start
        tools.add(compare)
        tools.add(ValueRow(this, "Speaker DSP", dspLine(), Icon.LINK, LeadState.NEUTRAL, Trailing.Chevron) { dspSheet() }.also { it.tag = "tool-dsp" })
        screen.add(tools)
        val bar = BottomActionBar(this)
        // no icon: the kit draws a start icon at the far edge of a full-width button
        bar.primary("New measurement") { openSession() }.tag = "new-measurement"
        screen.setBar(bar)
    }

    /** A number and its unit never split across lines: "15 filters" with a non-breaking space. */
    private fun nb(s: String): String = s.replace(" ", Fmt.NB)

    /** "3 spots · 1 curve", and "stopped partway" for a session that did not end. */
    private fun sessionLine(s: SessionSummary): String = listOfNotNull(
        Fmt.count(s.positions, "spot"),
        (s.curves ?: 0).takeIf { it > 0 }?.let { Fmt.count(it, "curve") } ?: if (s.fits > 0) Fmt.count(s.fits, "fit") else "no curve yet",
        if (s.status == SessionStatus.IN_PROGRESS) "stopped partway" else null,
    ).joinToString(" · ")

    /** One session: the day and time, what it holds, "Applied" on the one that is on the speaker, and a ⋯ that opens its menu. Tap opens it; press and hold opens the menu too. */
    private fun sessionRow(s: SessionSummary, applied: Boolean): View {
        val title = HomeText.whenRow(s.createdAtMs, nowMs())
        val end = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (applied) end.addView(Badge(this, "Applied", Badge.Kind.ACCENT), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
        val more = FrameLayout(this)
        more.tag = "session-${s.id}-more"; more.isClickable = true; more.isFocusable = true
        more.contentDescription = "More for the session of $title"
        more.background = Kit.ripple(null)
        more.addView(Kit.icon(this, Icon.MORE, screen.s.faint), FrameLayout.LayoutParams(dp(Tokens.Size.ICON), dp(Tokens.Size.ICON), Gravity.CENTER))
        more.setOnClickListener { sessionMenu(s) }
        end.addView(more, LinearLayout.LayoutParams(dp(Tokens.Size.TOUCH), dp(Tokens.Size.TOUCH)))
        val row = ValueRow(this, title, sessionLine(s), trailing = Trailing.Control(end)) { openSaved(s.id) }
        row.tag = "session-${s.id}"
        row.setOnLongClickListener { sessionMenu(s); true }
        return row
    }

    /**
     * "On the speaker now", from this phone's records; the DSP read adds what the speaker reported. Undo sits in it and names what it restores.
     * One builder for both states: the kit's [StateCard] (same heading, line, note and Undo), in the accent colour when this app's EQ is on the
     * speaker and in the plain card colours when it is not ([plain]); an undo entry that is still stored stays reachable either way.
     */
    private fun stateCard() {
        val snap = AppState.snapshots.last(playerId)
        val st = HomeText.speakerState(playerId, sessions, snap?.label, nowMs(), stereoPair = AppState.speakerLayouts.get(playerId) == SpeakerLayout.TWO_SIDES)
        val undoLabel = snap?.takeIf { !grouped }?.let { undoLabelOf(it) }
        val readBack = readBackLine()
        val line: String; val sub: String?
        if (st.onSpeaker) {
            val from = st.applied?.let { a -> " from the session of ${HomeText.whenInline(a.createdAtMs, nowMs())}" } ?: ""
            line = st.state.removePrefix("Room EQ on · ")
            sub = listOfNotNull(st.applied?.appliedAtMs?.let { "Applied ${HomeText.whenInline(it, nowMs())}$from" }, readBack).joinToString("\n").ifEmpty { null }
        } else {
            line = st.state
            sub = readBack ?: if (st.measured == null) "Start with New measurement below." else null
        }
        val card = StateCard(this, line, sub, undoLabel) { undo() }
        if (!st.onSpeaker) plain(card)
        card.tag = "state-now"
        screen.add(card)
    }

    /** [card] in the plain card colours (surface, outline, ink and muted text): nothing of this app's is on the speaker. */
    private fun plain(card: StateCard) {
        val s = screen.s
        card.background = Kit.shape(s.surface, dpF(Tokens.Radius.CARD), s.border, dp(1))
        for (i in 0 until card.childCount) when (val v = card.getChildAt(i)) {
            is KitButton -> v.setTextKind(KitButton.Kind.OUTLINE, null)   // the kit's own outline (border and ink), not the on-accent one
            is android.widget.TextView -> v.setTextColor(if (i == 1) s.ink else s.muted)   // 0 the heading, 1 the line, then the note
        }
    }

    /** What Undo restores, in the button's words: the filters the stored setup had running, else the time it was taken. */
    private fun undoLabelOf(snap: DspSnapshot): String {
        val n = enabledChainBands(snap.config).size
        return if (n > 0) "Undo: restore ${nb(Fmt.count(n, "filter"))}" else "Undo: back to before ${FitText.timeShort(snap.takenAtMillis)}"
    }

    /** What the DSP read says about this app's filter (null: not read). */
    private fun readBackLine(): String? {
        val d = dsp ?: return dspError?.let { "The speaker could not be read: $it" }
        val bands = ownBands(d)
        return if (bands != null) "Read from the speaker: this app's fit, ${nb(Fmt.count(bands, "filter"))}" else "Read from the speaker: no fit from this app"
    }

    /** The number of filters in this app's fit inside [d] (null: none of this app's in it). Read only: nothing pending is settled. */
    private fun ownBands(d: JsonObject): Int? {
        val idx = runCatching { AppState.editor.ownedIn(playerId, d)?.filterIndex }.getOrNull() ?: return null
        return runCatching { parametricBandsLenient(AppState.editor.filters(d)[idx] as JsonObject).bands.size }.getOrNull()
    }

    /** The Speaker DSP row's line: "High-pass 24 dB/oct at 30 Hz · Room EQ 15 filters" (or the count of filters in the chain). */
    private fun dspLine(): String {
        val d = dsp ?: return "The speaker's filter chain, read only"
        val enabled = (d["enabled"] as? JsonPrimitive)?.content == "true"
        val hpAt = runCatching { AppState.editor.locateHp(playerId, d, resolve = false) }.getOrNull()
        val hp = hpAt?.let { HighPass.fromFilterJson(AppState.editor.filters(d).getOrNull(it)) }?.let { "High-pass ${it.slopeDb} dB/oct at ${it.frequencyText()}" }
        val eq = ownBands(d)?.let { "Room EQ ${nb(Fmt.count(it, "filter"))}" }
        val parts = listOfNotNull(hp, eq)
        if (parts.isEmpty()) return "${Fmt.count(AppState.editor.filters(d).size, "filter")} in the chain · DSP ${if (enabled) "on" else "off"}"
        return (if (enabled) parts else parts + "DSP off").joinToString(" · ")
    }

    // ------------------------------------------------------------------------------------------------ sheets and menus

    private fun show(sh: BottomSheetView): BottomSheetView { lastSheet = sh; sh.showIn(screen.root) { render() }; return sh }

    /** The header ⋯: Speaker type and Import session. */
    internal fun speakerMenu(): BottomSheetView {
        val sh = BottomSheetView(this, speaker, "${layoutText()} · Music Assistant")
        sh.tag = "sheet-speaker-menu"
        sh.row(ValueRow(this, "Speaker type", layoutText(), trailing = Trailing.Chevron, inSheet = true) { sh.dismiss(); speakerTypeSheet() }.also { it.tag = "menu-speaker-type" })
        sh.row(ValueRow(this, "Import session", "A session file exported from this app", trailing = Trailing.Chevron, inSheet = true) { sh.dismiss(); pickImport() }.also { it.tag = "menu-import" })
        sh.bar.button("Close", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
        return show(sh)
    }

    internal fun speakerTypeSheet(): BottomSheetView = show(SpeakerTypeSheet.buildView(this, playerId, speaker, AppState.connLog) {})

    /** A session row's ⋯ (and press-and-hold): Export and a red Delete that asks first. */
    internal fun sessionMenu(s: SessionSummary): BottomSheetView {
        val sh = BottomSheetView(this, HomeText.whenRow(s.createdAtMs, nowMs()), sessionLine(s))
        sh.tag = "sheet-session-menu"
        sh.row(ValueRow(this, "Export session", "Opens the session and saves it to Downloads/RoomEQ", trailing = Trailing.Chevron, inSheet = true) { sh.dismiss(); exportSaved(s.id) }.also { it.tag = "menu-export" })
        val del = ValueRow(this, "Delete session", "Removes it from this phone.", inSheet = true) { sh.dismiss(); askDelete(s) }
        del.tag = "menu-delete-session"
        del.labelView.setTextColor(screen.s.danger)
        sh.row(del)
        sh.bar.button("Close", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
        return show(sh)
    }

    /** "Delete this session?" with a red Delete and a quiet Keep. Never touches the speaker. Returns the dialog (for the tests). */
    internal fun askDelete(s: SessionSummary) = ui.confirmDestructive("Delete this session?",
        "${s.speakerName}, ${HomeText.whenText(s.createdAtMs, nowMs())}: its spots and curves are removed from this phone. This can't be undone. The speaker's EQ is not changed.", "Delete", cancel = "Keep") { delete(s.id) }

    private fun delete(id: String) {
        val existed = AppState.sessionStore.delete(id)
        ui.toast(if (existed) "Session deleted." else "That session was already gone.")
        sessions = sessions.filter { it.id != id }
        render()
        if (!preview) loadSessions()
    }

    /**
     * "Undo the last change?": a short sheet that says exactly what Undo restores (the setup from before this app's last change, with when it was
     * saved) and that it writes the speaker's DSP. Keep closes it; Undo runs the undo. Null (with a note) when no undo entry is stored.
     */
    internal fun undoSheet(): BottomSheetView? {
        val snap = AppState.snapshots.last(playerId) ?: run { ui.toast("Nothing to undo for $speaker."); return null }
        val bands = enabledChainBands(snap.config).size
        val sh = BottomSheetView(this, "Undo the last change?",
            "Puts $speaker back as it was at ${HomeText.whenInline(snap.takenAtMillis, nowMs())}, before this app's last change. This writes the speaker's DSP; if music is playing, Music Assistant restarts playback.")
        sh.tag = "sheet-undo"
        val facts = ChainList(this)
        facts.line("Undoes", HomeText.appliedCurve(snap.label)?.let { "Applying $it" } ?: snap.label, tag = "undo-restores")
        facts.line("Puts back", if (bands > 0) nb(Fmt.count(bands, "filter")) else "No EQ filters", tag = "undo-bands")
        facts.line("As it was at", HomeText.whenInline(snap.takenAtMillis, nowMs()), tag = "undo-saved")
        sh.add(facts, 4)
        sh.bar.button("Keep", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "undo-keep"
        sh.bar.primary("Undo") { sh.dismiss(); runUndo(snap.label, force = false) }.tag = "undo-confirm"
        return show(sh)
    }

    /** The speaker's whole chain, read only: its state, the filters in order as numbered steps, this app's fit and the speaker's channels. */
    internal fun dspSheet(): BottomSheetView {
        val sh = BottomSheetView(this, "Speaker DSP", "What $speaker has now, as Music Assistant reported it when this page was last shown. Nothing here changes the speaker.")
        sh.tag = "sheet-dsp"
        val s = screen.s
        val d = dsp
        if (d == null) sh.add(Kit.text(this, dspError?.let { "The speaker could not be read: $it" } ?: if (AppState.secure.hasToken()) "Reading the speaker…" else "Connect Music Assistant in Settings first.", Tokens.Type.BODY, s.muted).also { it.tag = "dsp-note" }, 4)
        else speakerFacts(sh, d)
        if (d == null) sh.add(factsList(null), 12)
        sh.bar.button("Close", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
        return show(sh)
    }

    /** The speaker's facts (state, DSP on or off, speaker type, channels, ...), one line each. [d] null: the DSP was not read. */
    private fun factsList(d: JsonObject?): ChainList {
        val facts = intent.getStringArrayExtra(EXTRA_FACTS)
        val undoSteps = (AppState.snapshots as? PrefsSnapshotStore)?.count(playerId) ?: 0
        val l = ChainList(this)
        facts?.getOrNull(0)?.let { l.line("State", it) }
        facts?.getOrNull(1)?.let { l.line("Volume", it) }
        if (d != null) l.line("DSP", if ((d["enabled"] as? JsonPrimitive)?.content == "true") "On" else "Off", tag = "dsp-enabled")
        l.line("Speaker type", layoutText())
        l.line("Speaker channels (read-only)", channelsText(), tag = "dsp-channels")
        facts?.getOrNull(2)?.let { l.line("Player provider (Music Assistant)", it) }
        l.line("Undo steps stored", undoSteps.toString())
        return l
    }

    /** What Music Assistant's output_channels says, as read with the DSP (read only). */
    private fun channelsText(): String {
        val c = channels
        return when {
            channelsFailed -> "Could not be read"
            !channelsRead -> if (AppState.secure.hasToken()) "Reading…" else "Not read"
            c == null -> "Not reported (Music Assistant's default is stereo)"
            else -> c.replaceFirstChar { it.uppercase() }
        }
    }

    /** The sheet's body for a DSP that was read: notes, the facts, the chain as numbered steps and this app's fit. */
    private fun speakerFacts(sh: BottomSheetView, d: JsonObject) {
        val s = screen.s
        val oursIdx = runCatching { AppState.editor.ownedIn(playerId, d)?.filterIndex }.getOrNull()
        val hpIdx = runCatching { AppState.editor.locateHp(playerId, d, resolve = false) }.getOrNull()
        if (grouped) sh.add(AttentionCard(this, "Grouped", "Music Assistant turns DSP off for grouped players. Ungroup it to measure.").also { it.tag = "dsp-grouped" }, 4)
        if (oursIdx == null) sh.add(Kit.text(this,
            if (AppState.editor.hasFingerprint(playerId)) "This app's fit on this speaker was changed or removed in Music Assistant, so it is treated as yours and left alone. The next Apply adds a new one."
            else "No fit from this app on this speaker yet.", Tokens.Type.VALUE, s.muted).also { it.tag = "dsp-note" }, 8)
        sh.add(factsList(d), 12)
        val filters = AppState.editor.filters(d)
        sh.add(SectionLabel(this, "Chain, in order"), 4)
        val chain = ChainList(this)
        filters.forEachIndexed { i, f ->
            val o = f as? JsonObject
            if (o == null) { chain.line("${i + 1} · unknown filter", null, tag = "chain-${i + 1}"); return@forEachIndexed }
            val on = (o["enabled"] as? JsonPrimitive)?.content != "false"
            if (i == oursIdx) {
                val n = runCatching { parametricBandsLenient(o).bands.size }.getOrDefault(0)
                chain.line("${i + 1} · Room EQ", nb(Fmt.count(n, "filter")) + if (on) "" else " · off", accent = on, tag = "chain-${i + 1}")
            } else {
                val what = AppState.editor.describeFilter(o, mine = i == hpIdx).replaceFirstChar { it.uppercase() }
                chain.line("${i + 1} · $what", if (on) "on" else "off", tag = "chain-${i + 1}")
            }
        }
        if (chain.count == 0) chain.line("No filters", null, tag = "chain-none")
        sh.add(chain, 0)
        val ourBands = oursIdx?.let { runCatching { parametricBandsLenient(filters[it] as JsonObject).bands }.getOrNull() } ?: emptyList()
        if (ourBands.isNotEmpty()) {
            sh.add(SectionLabel(this, "This app's fit"), 4)
            val fit = ChainList(this)
            ourBands.forEachIndexed { i, b -> fit.line("${i + 1} · ${ResultsView.typeName(b.type)} ${Fmt.hzU(b.frequency)}", "${Fmt.dbSignedU(b.gain)} · Q ${Fmt.q(b.q)}", tag = "fit-${i + 1}") }
            sh.add(fit, 0)
        }
    }

    // ------------------------------------------------------------------------------------------------ data and navigation

    private fun loadSessions() { AppState.loadSessions(this, ui) { sessions = it; render() } }

    /** Screenshot and UI tests: the sessions as given. */
    internal fun previewSessions(list: List<SessionSummary>) { sessions = list; render() }
    /** Screenshot and UI tests: the speaker's DSP as if read. */
    internal fun previewDsp(d: JsonObject?) { dsp = d; render() }
    /** Screenshot and UI tests: Music Assistant's output_channels as if read ("stereo", "left", "right", "mono"; null: not reported). */
    internal fun previewChannels(value: String?) { channels = value?.lowercase(); channelsRead = true; channelsFailed = false; render() }

    /**
     * One read of the speaker's DSP and of its output channels (both read only), for the state card and the Speaker DSP sheet; each time the
     * page shows. The channels come from the same player config the session reads (`config/players/get`); nothing is written.
     */
    private fun readSpeaker() {
        if (!AppState.secure.hasToken() || playerId.isEmpty()) return
        AppState.background.execute {
            val r = runCatching { AppState.connection.getDsp(playerId) }
            val c = runCatching { PlayerChannels.fromConfig(AppState.connection.playerConfig(playerId)) }
            ui.main.post {
                if (isDestroyed) return@post
                r.onSuccess { dsp = it; dspError = null }.onFailure { dspError = PlainError.say(it).plain; AppState.connLog.error("Reading $speaker", it) }
                c.onSuccess { channels = it; channelsRead = true; channelsFailed = false }.onFailure { channelsFailed = true; AppState.connLog.error("Reading $speaker's channels", it) }
                render()
            }
        }
    }

    private fun openSession() {
        if (grouped) { ui.toast("$speaker is grouped: ungroup it in Music Assistant first."); return }
        startActivity(Intent(this, SessionActivity::class.java).putExtra("player_id", playerId).putExtra("name", speaker))
    }

    private fun openSaved(id: String) { startActivity(Intent(this, SessionActivity::class.java).putExtra("id", id)) }

    /** Export of a saved session: the session opens and saves its export to Downloads/RoomEQ (the same export as its own ⋯ menu). */
    private fun exportSaved(id: String) { startActivity(Intent(this, SessionActivity::class.java).putExtra("id", id).putExtra(SessionActivity.EXTRA_THEN, SessionActivity.THEN_EXPORT)) }

    private fun openCompare() {
        if (grouped) { ui.toast("$speaker is grouped: ungroup it in Music Assistant first."); return }
        startActivity(CompareActivity.intent(this, playerId, speaker, null, null, origin = CompareBack.ORIGIN_SPEAKER))
    }

    /** The undo itself (the sheet's Undo runs it on the worker; [force] after "Undo anyway"). Tests replace it to see what is asked of the speaker. */
    internal var undoer: (force: Boolean) -> UndoResult = { force -> AppState.dspService().undoChecked(playerId, force) }

    /** Undo on the state card: the sheet says what it restores, and only its Undo button runs it. */
    private fun undo() { undoSheet() }

    /** A short confirmation at the bottom of the screen, above the bar. */
    private fun note(text: String, icon: Icon = Icon.CHECK) = Snackbar.show(screen.root, Snackbar(this, text, icon), dp(84))

    private fun runUndo(label: String, force: Boolean) {
        ui.run("Undoing", { undoer(force) }) { res ->
            UndoFlow.handle(ui, res, undoForced = { runUndo(label, force = true) },
                onNothing = { note("Nothing was restored: no undo entry was left for $speaker.", Icon.WARN); render() },
                onRestored = { note("Restored $speaker's setup from before \"$label\"."); render(); readSpeaker() })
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
            try {
                AppState.sessionStore.import(text).let { (s, had) ->
                    // a session of another speaker is listed under that speaker on the speakers list (a row is kept for it there)
                    val where = if (s.playerId != playerId) " It is under ${s.speakerName} on the speakers list." else ""
                    (if (had) "$name: this phone already has that session (${s.speakerName}); nothing was changed.$where" else "Imported ${s.speakerName}: ${Fmt.count(s.positions.size, "spot")}, ${Fmt.count(s.fits.size, "fit")}.$where") to (null as SessionFileException?)
                }
            }
            catch (e: SessionFileException) { "" to e }
        }) { (msg, err) ->
            if (err != null) showImportError(name, err) else { loadSessions(); ui.toast(msg) }
        }
    }

    /** A session file that was refused: plain words in the dialog, the file's own error text under "Details" (the gallery draws it too). */
    internal fun showImportError(name: String, err: SessionFileException) {
        val say = PlainError.say(err)
        ui.showError("Session file", "$name was not imported and nothing on this phone was changed. ${say.plain}", details = say.details)
    }

    companion object {
        const val EXTRA_PLAYER = "player_id"
        const val EXTRA_NAME = "name"
        const val EXTRA_GROUPED = "grouped"
        /** What Music Assistant said about the player when the list was read: playback state, volume, player provider (shown in Speaker DSP). */
        const val EXTRA_FACTS = "facts"
        const val REQ_IMPORT = 31

        fun intent(ctx: Context, playerId: String, name: String, grouped: Boolean = false): Intent =
            Intent(ctx, SpeakerActivity::class.java).putExtra(EXTRA_PLAYER, playerId).putExtra(EXTRA_NAME, name).putExtra(EXTRA_GROUPED, grouped)
    }
}
