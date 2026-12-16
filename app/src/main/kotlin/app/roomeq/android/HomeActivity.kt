package app.roomeq.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.ma.MaPlayer
import app.roomeq.android.ui.Buttons
import app.roomeq.android.ui.HomeText
import app.roomeq.android.ui.Shell
import app.roomeq.android.ui.Tone
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp

/**
 * The first screen: the speakers list (redesign 2026-12, mockup screen 1). One row per Music Assistant player with what Room EQ has on it,
 * taken from this phone's own records (the sessions' Apply and Undo events); nothing is read from or written to a speaker for the list.
 * Below them, a row per speaker this phone has sessions of that Music Assistant does not list (not connected, renamed or removed there,
 * or imported), so those sessions stay reachable. A row opens that speaker's page. The connection is one quiet line at the bottom; when it is down a banner offers Reconnect. The gear
 * at the top right opens Settings. No bottom bar: the bar exists only inside a session.
 */
class HomeActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var shell: Shell
    private var players: List<MaPlayer> = emptyList()
    private var serverVersion: String? = null
    private var connecting = false
    private var connectError = false
    private var sessions: List<SessionSummary> = emptyList()
    /** The [AppState.credentialsVersion] the list last connected with: Settings bumps it, and the list connects again on its return. */
    private var credentialsSeen = -1
    private val preview get() = intent.getBooleanExtra(EXTRA_PREVIEW, false)
    /** "Now" for the dates; the screenshot test fixes it. */
    internal var nowMs: () -> Long = System::currentTimeMillis
    internal val shellView: Shell get() = shell

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        ui = Ui(this, AppState.connLog)
        shell = Shell(this, ui)
        shell.header("Room EQ", BuildConfigCompat.version(this).ifEmpty { null }, null)
        shell.onSettings { openSettings() }
        shell.bar(emptyList(), "") {}
        shell.show()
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

    internal fun render() {
        ui.reset()
        crashNotice()
        connectionBanner()
        val stored = AppState.secure.hasToken() || preview
        val others = storedOnly()
        if (players.isEmpty() && others.isEmpty()) {
            val card = ui.rowCard()
            when {
                connecting -> card.row("Looking for speakers…", "Asking Music Assistant", chevron = false, tag = "no-speakers")
                serverVersion != null -> card.row("No speakers", "Music Assistant reports no players.", chevron = false, tag = "no-speakers")
                !stored -> card.row("No speakers yet", "Connect Music Assistant in Settings first.", tag = "no-speakers") { openSettings() }
                else -> card.row("No speakers yet", "Not connected to Music Assistant.", chevron = false, tag = "no-speakers")
            }
        } else {
            val card = ui.rowCard()
            players.forEach { p -> speakerRow(card, p) }
            others.forEach { s -> storedOnlyRow(card, s) }
        }
        connectionLine()
        shell.footer()
    }

    private fun speakerRow(card: app.roomeq.android.ui.RowCard, p: MaPlayer) {
        val why = when { p.dspForcedOffByGroup -> "Grouped"; !p.available -> "Unavailable"; else -> null }
        card.row(p.name, stateLines(p.playerId), value = why, valueTone = if (why != null) Tone.WARN else Tone.NEUTRAL, tag = "speaker-${p.playerId}") {
            openSpeaker(p.playerId, p.name, p.dspForcedOffByGroup, arrayOf(p.playbackState ?: "unknown", app.roomeq.android.core.DisplayFmt.volume(p.volumeText), p.provider))
        }
    }

    /**
     * The speakers this phone has sessions of that are not in Music Assistant's list: every one while it is not connected, and one renamed or
     * removed there or imported from another phone. One per speaker, named as in its newest session, so its sessions stay reachable.
     */
    private fun storedOnly(): List<SessionSummary> {
        val listed = players.map { it.playerId }.toSet()
        return sessions.filter { it.playerId.isNotEmpty() && it.playerId !in listed }.sortedByDescending { it.createdAtMs }.distinctBy { it.playerId }
            .sortedBy { it.speakerName.lowercase() }
    }

    private fun storedOnlyRow(card: app.roomeq.android.ui.RowCard, s: SessionSummary) {
        card.row(s.speakerName, stateLines(s.playerId), value = if (serverVersion != null) "Not in Music Assistant" else "Not connected", valueTone = Tone.WARN,
            tag = "speaker-${s.playerId}") { openSpeaker(s.playerId, s.speakerName, grouped = false, facts = null) }
    }

    /** The state line and the measured line of a speaker's row. */
    private fun stateLines(playerId: String): String {
        val st = HomeText.speakerState(playerId, sessions, AppState.snapshots.last(playerId)?.label, nowMs(),
            stereoPair = AppState.speakerLayouts.get(playerId) == app.roomeq.android.engine.SpeakerLayout.TWO_SIDES)
        return listOfNotNull(st.state, st.measured).joinToString("\n")
    }

    /** A crash last time: one row that leads to Settings, Diagnostics (the report and the heap dump are there). */
    private fun crashNotice() {
        if (AppState.crashes(this).last() == null) return
        ui.rowCard().finding(Tone.ERROR, "The app closed unexpectedly last time", "Open Settings, Diagnostics to copy the report.", tag = "crash") { openSettings() }
    }

    /** The banner of a connection that is down, with Reconnect (none while connected, connecting, or before anything is set up). */
    private fun connectionBanner() {
        if (connecting || serverVersion != null) return
        val stored = AppState.secure.hasToken() || preview
        if (!stored) {
            ui.callouts().set(listOf(Tone.WARN to "Music Assistant is not set up. Enter its address and token in Settings."))
            ui.btn("Open Settings", primary = true) { openSettings() }.tag = "open-settings"
            return
        }
        if (!connectError) return
        ui.callouts().set(listOf(Tone.ERROR to "Not connected to Music Assistant. The connection log is in Settings, Diagnostics."))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; tag = "conn-banner" }
        row.addView(Button(this).apply { text = "Reconnect"; tag = "reconnect"; Buttons.style(this, ui.pal, true); setOnClickListener { connect() } },
            LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        ui.add(row)
    }

    /** The one quiet connection line under the list. */
    private fun connectionLine() {
        val text = when {
            connecting -> "Connecting to Music Assistant…"
            serverVersion != null -> "${app.roomeq.android.ui.Fmt.count(players.size, "speaker")} from Music Assistant · connected"
            else -> null
        } ?: return
        ui.add(TextView(this).apply { this.text = text; tag = "conn-line"; textSize = 12f; setTextColor(ui.pal.text2); setPadding(dp(4), 0, 0, 0) }, top = 12)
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

    /** Screenshot and UI tests: the connection failed (the banner with Reconnect). */
    internal fun previewConnectError() { players = emptyList(); serverVersion = null; connecting = false; connectError = true; render() }

    private fun connect() {
        connecting = true; connectError = false; render()
        ui.run("Connecting to Music Assistant", {
            val info = AppState.connect()
            val list = AppState.connection.players().sortedBy { it.name.lowercase() }
            // on every connect, a level-match gain a comparison left on is switched off (once, with a notice)
            runCatching { AppState.safetyCheck(list.filter { it.available && !it.dspForcedOffByGroup }.map { it.playerId }) }.onFailure { AppState.connLog.error("Level match gain check", it) }
            info to list
        }, always = { connecting = false }, failed = { connectError = true; render() }, retry = { connect() }) { (info, list) ->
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
