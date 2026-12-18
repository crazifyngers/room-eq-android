package app.roomeq.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.ma.MaPlayer
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.HomeText
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.kit.AppScreen
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.BottomActionBar
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.LeadState
import app.roomeq.android.ui.kit.ListGroup
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow

/**
 * The first screen: the speakers list (redesign 2026-12, mockup screen 1). One row per Music Assistant player with what Room EQ has on it,
 * taken from this phone's own records (the sessions' Apply and Undo events); nothing is read from or written to a speaker for the list.
 * Below them, a row per speaker this phone has sessions of that Music Assistant does not list (not connected, renamed or removed there,
 * or imported), so those sessions stay reachable. Players Music Assistant disables or hides ([MaPlayer.hiddenInMa]) are left out unless
 * Settings › Show hidden speakers is on; then each says so in a muted line. A row opens that speaker's page. The connection is one quiet
 * line under the list; when it is down the line becomes a banner with Reconnect. Before Music Assistant is set up, an empty state explains it, with the one filled
 * button, Connect Music Assistant, at the bottom (it opens Settings). The gear at the top right opens Settings.
 */
class HomeActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var screen: AppScreen
    private var players: List<MaPlayer> = emptyList()
    private var serverVersion: String? = null
    private var connecting = false
    private var connectError = false
    private var sessions: List<SessionSummary> = emptyList()
    /** [AppState.showHiddenSpeakers] as the last render used it: the list draws again on its return from Settings when it changed. */
    private var shownHidden: Boolean? = null
    /** The [AppState.credentialsVersion] the list last connected with: Settings bumps it, and the list connects again on its return. */
    private var credentialsSeen = -1
    private val preview get() = intent.getBooleanExtra(EXTRA_PREVIEW, false)
    /** Screenshot and UI tests: Music Assistant is not set up (the preview otherwise counts as set up). */
    private var previewNotSetUp = false
    /** "Now" for the dates; the screenshot test fixes it. */
    internal var nowMs: () -> Long = System::currentTimeMillis
    internal val screenView: AppScreen get() = screen

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        ui = Ui(this, AppState.connLog)
        screen = AppScreen(this, big = true)
        screen.title("Room EQ", BuildConfigCompat.version(this).ifEmpty { null })
        screen.action(Icon.GEAR, "Settings", "header-settings") { openSettings() }
        screen.show()
        render()
        if (!preview) { credentialsSeen = AppState.credentialsVersion; if (hasCredentials()) connect() }
    }

    override fun onResume() {
        super.onResume()
        if (!preview) {
            loadSessions()
            // Settings stored or forgot the address or token: connect again with what is stored now
            if (credentialsSeen != AppState.credentialsVersion) {
                credentialsSeen = AppState.credentialsVersion
                players = emptyList(); serverVersion = null; connectError = false
                if (hasCredentials()) connect() else render()
            }
        }
        // Settings › Show hidden speakers changed while this list was not shown
        if (shownHidden != null && shownHidden != AppState.showHiddenSpeakers) render()
        showSafetyNotice()
    }

    private fun hasCredentials() = AppState.secure.hasToken() && AppState.maUrl.isNotEmpty()

    /** The dialog of the level-match gain that was found on and switched off: shown once (the notice is taken). */
    internal var safetyDialog: android.app.AlertDialog? = null; private set
    internal fun showSafetyNotice() {
        val msg = SafetyNotice.take() ?: return
        AppState.connLog.add(msg)
        safetyDialog = app.roomeq.android.ui.CompareDialogs.safety(ui, msg)
    }

    override fun onDestroy() { ui.shutdown(); super.onDestroy() }

    // ------------------------------------------------------------------------------------------------ the screen

    /** True while the list is connected: Music Assistant answered, and no later connect has failed. */
    private val connected get() = serverVersion != null && !connectError

    internal fun render() {
        val stored = AppState.secure.hasToken() || (preview && !previewNotSetUp)
        val others = storedOnly()
        val showHidden = AppState.showHiddenSpeakers
        shownHidden = showHidden
        val shown = HomeText.listed(players, showHidden)
        val left = players.size - shown.size
        screen.clear()
        crashNotice()
        if (!stored) emptyState()
        else if (connectError && !connecting) connectionBanner()
        if (shown.isEmpty() && others.isEmpty()) {
            if (stored) noSpeakers(left)
        } else {
            val list = ListGroup(this)
            shown.forEach { p -> list.add(speakerRow(p)) }
            others.forEach { s -> list.add(storedOnlyRow(s)) }
            screen.add(list, 12)
        }
        connectionLine(shown.size, left)
        screen.setBar(if (stored) null else BottomActionBar(this).also { bar ->
            bar.primary("Connect Music Assistant") { openSettings() }.tag = "open-settings"
        })
    }

    private fun speakerRow(p: MaPlayer): View {
        val why = when { p.dspForcedOffByGroup -> "Grouped"; !p.available -> "Unavailable"; else -> null }
        return row(p.name, p.playerId, why, HomeText.hiddenNote(p)) {
            openSpeaker(p.playerId, p.name, p.dspForcedOffByGroup, arrayOf(p.playbackState ?: "unknown", app.roomeq.android.core.DisplayFmt.volume(p.volumeText), p.provider))
        }
    }

    /**
     * The speakers this phone has sessions of that are not in Music Assistant's list: every one while it is not connected, and one renamed or
     * removed there or imported from another phone. One per speaker, named as in its newest session, so its sessions stay reachable. A player
     * Music Assistant disables or hides is in its list, so it is not one of these (Show hidden speakers lists it with its sessions).
     */
    private fun storedOnly(): List<SessionSummary> {
        val listed = players.map { it.playerId }.toSet()
        return sessions.filter { it.playerId.isNotEmpty() && it.playerId !in listed }.sortedByDescending { it.createdAtMs }.distinctBy { it.playerId }
            .sortedBy { it.speakerName.lowercase() }
    }

    private fun storedOnlyRow(s: SessionSummary): View =
        row(s.speakerName, s.playerId, if (connected) "Not in Music Assistant" else "Not connected") { openSpeaker(s.playerId, s.speakerName, grouped = false, facts = null) }

    /**
     * One speaker's row: its icon tile (teal while Room EQ is on it), the name, the state line (ink when Room EQ is on, else muted), the
     * measured line, muted, [hidden] (Disabled / Hidden in Music Assistant) and, in amber, [note] (Grouped, Unavailable, Not connected, Not in
     * Music Assistant).
     */
    private fun row(name: String, playerId: String, note: String?, hidden: String? = null, onClick: () -> Unit): View {
        val s = screen.s
        val st = HomeText.speakerState(playerId, sessions, AppState.snapshots.last(playerId)?.label, nowMs(),
            stereoPair = AppState.speakerLayouts.get(playerId) == app.roomeq.android.engine.SpeakerLayout.TWO_SIDES)
        val text = SpannableStringBuilder()
        fun line(t: String, color: Int) {
            if (text.isNotEmpty()) text.append('\n')
            val at = text.length
            text.append(t)
            text.setSpan(ForegroundColorSpan(color), at, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        line(st.state, if (st.onSpeaker) s.ink else s.muted)
        st.measured?.let { line(it, s.muted) }
        hidden?.let { line(it, s.muted) }
        note?.let { line(it, s.warn) }
        val r = ValueRow(this, name, text, Icon.SPEAKER, if (st.onSpeaker) LeadState.OK else LeadState.NEUTRAL, Trailing.Chevron, onClick = onClick)
        r.tag = "speaker-$playerId"
        return r
    }

    /** A crash last time: one row that leads to Settings \u203A Diagnostics (the report and the heap dump are there). */
    private fun crashNotice() {
        if (AppState.crashes(this).last() == null) return
        val list = ListGroup(this)
        list.add(ValueRow(this, "The app closed unexpectedly last time", "Open Settings \u203A Diagnostics to copy the report.", Icon.WARN, LeadState.WARN, Trailing.Chevron) { openSettings() }.also { it.tag = "crash" })
        screen.add(list, 12)
    }

    /** Before Music Assistant is set up: what it is for. The one action, Connect Music Assistant, is the bottom bar's filled button. */
    private fun emptyState() {
        val card = KitCard(this).lines("Not set up yet", "Connect Music Assistant", "Room EQ finds your speakers through Music Assistant. Add its address and token in Settings, and they appear here.")
        card.tag = "no-speakers"
        screen.add(card, 12)
    }

    /** Music Assistant is set up but there is nothing to list yet; [left] players are not listed because Music Assistant hides them. */
    private fun noSpeakers(left: Int) {
        val list = ListGroup(this)
        val r = when {
            connecting -> ValueRow(this, "Looking for speakers…", "Asking Music Assistant", Icon.SPEAKER)
            connected && left > 0 -> ValueRow(this, "No speakers", HomeText.allHidden(left), Icon.SPEAKER)
            connected -> ValueRow(this, "No speakers", "Music Assistant reports no players.", Icon.SPEAKER)
            else -> ValueRow(this, "No speakers yet", "Not connected to Music Assistant.", Icon.SPEAKER)
        }
        r.tag = "no-speakers"
        list.add(r)
        screen.add(list, 12)
    }

    /** The banner of a connection that is down, with Reconnect (the quiet line turned into a card). */
    private fun connectionBanner() {
        val card = AttentionCard(this, "Music Assistant", "Not connected to Music Assistant. The connection log is in Settings \u203A Diagnostics.")
        card.tag = "conn-banner"
        val b = KitButton(this, "Reconnect", KitButton.Kind.OUTLINE, small = true, onColor = screen.s.ink)
        b.tag = "reconnect"
        b.setOnClickListener { connect() }
        card.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        screen.add(card, 12)
    }

    /** The one quiet connection line under the list: [shown] speakers listed from Music Assistant, [left] of its players left out. */
    private fun connectionLine(shown: Int, left: Int) {
        val s = screen.s
        val text: CharSequence = when {
            connecting -> "Connecting to Music Assistant…"
            connected -> SpannableStringBuilder("${Fmt.count(shown, "speaker")} from Music Assistant · ${if (left > 0) "$left hidden · " else ""}").also { b ->
                val at = b.length
                b.append("connected")
                b.setSpan(ForegroundColorSpan(s.ok), at, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            else -> return
        }
        screen.caption(text, 12, "conn-line")
    }

    // ------------------------------------------------------------------------------------------------ navigation

    private fun openSettings() { startActivity(Intent(this, SettingsActivity::class.java)) }

    /** [facts]: what Music Assistant said about the player (null for a speaker that is not in its list). */
    private fun openSpeaker(playerId: String, name: String, grouped: Boolean, facts: Array<String?>?) {
        AppState.lastPlayer = playerId to name
        startActivity(SpeakerActivity.intent(this, playerId, name, grouped = grouped).apply { if (facts != null) putExtra(SpeakerActivity.EXTRA_FACTS, facts) })
    }

    // ------------------------------------------------------------------------------------------------ data

    private fun loadSessions() { AppState.loadSessions(this, ui) { sessions = it; render() } }

    /** Screenshot and UI tests: the sessions list as given. */
    internal fun previewSessions(list: List<SessionSummary>) { sessions = list; render() }

    /** Screenshot and UI tests: the first connect failed (the banner with Reconnect; no speakers listed from Music Assistant). */
    internal fun previewConnectError() { players = emptyList(); serverVersion = null; connecting = false; connectError = true; render() }

    /** Screenshot and UI tests: a later connect failed after the list was shown: the speakers and the server version stay, as in a real failure. */
    internal fun previewConnectFailedAgain() = connectFailed()

    /** Screenshot and UI tests: the list is connecting. */
    internal fun previewConnecting() { connecting = true; connectError = false; render() }

    /** Screenshot and UI tests: Music Assistant is not set up yet (no address and token): the empty state with Connect Music Assistant. */
    internal fun previewNoMusicAssistant() { players = emptyList(); serverVersion = null; connecting = false; connectError = false; previewNotSetUp = true; render() }

    /** What a failed connect does (connect() calls it after clearing [connecting]): it only marks the error, so the speakers and the version stay. */
    private fun connectFailed() { connecting = false; connectError = true; render() }

    private fun connect() {
        connecting = true; connectError = false; render()
        ui.run("Connecting to Music Assistant", {
            val info = AppState.connect()
            val list = AppState.connection.players().sortedBy { it.name.lowercase() }
            // on every connect, a level-match gain a comparison left on is switched off (once, with a notice)
            // (players/all now returns disabled players too: they stay out of the check, as before)
            runCatching { AppState.safetyCheck(list.filter { it.enabled && it.available && !it.dspForcedOffByGroup }.map { it.playerId }) }.onFailure { AppState.connLog.error("Level match gain check", it) }
            info to list
        }, always = { connecting = false }, failed = { connectFailed() }, retry = { connect() }) { (info, list) ->
            showPlayers(info.serverVersion.toString(), list)
            showSafetyNotice()
        }
    }

    /** The connection facts and the speaker list (also used by the screenshot test with fake players). */
    internal fun showPlayers(serverVersion: String, list: List<MaPlayer>) {
        this.serverVersion = serverVersion; players = list; connecting = false; connectError = false
        render()
    }

    companion object { const val EXTRA_PREVIEW = "preview" }
}
