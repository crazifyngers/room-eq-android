package app.roomeq.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Toast
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.engine.enabledChainBands
import app.roomeq.android.engine.parametricBandsLenient
import app.roomeq.android.ma.MaPlayer
import app.roomeq.android.ui.Buttons
import app.roomeq.android.ui.CompareBack
import app.roomeq.android.ui.DialogButton
import app.roomeq.android.ui.DialogRole
import app.roomeq.android.ui.FitText
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.HomeText
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.ResultsView
import app.roomeq.android.ui.RowCard
import app.roomeq.android.ui.Shell
import app.roomeq.android.ui.Sheet
import app.roomeq.android.ui.Tone
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * v0.3.1 main screen (the first screen when the app opens), per the approved 0.3.1 mockup: one short screen of one-line rows, each opening a bottom
 * sheet. Music Assistant (connection), Speaker, one big New measurement button, Recent sessions (the last 3, each opening straight into its
 * session, with an "On speaker" marker, a ⋯ / press-and-hold Delete, and All sessions), then Tools: Mic check, Undo last change, Test sounds,
 * Details. No bottom bar here: it appears inside a session.
 */
class HomeActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var shell: Shell
    private var players: List<MaPlayer> = emptyList()
    private var serverVersion: String? = null
    private var schema: String? = null
    private var connecting = false
    private var connectError = false
    /** The speaker's DSP config last read (the Speaker sheet shows its chain). */
    private var dsp: Pair<String, JsonObject>? = null
    private var sessions: List<SessionSummary> = emptyList()
    private var soundsResult: String? = null
    private var soundsAtMs: Long? = null
    /** The sheet last opened by this screen (tests read it). */
    internal var lastSheet: Sheet? = null; private set
    private var lastSheetKind: String? = null
    private val preview get() = intent.getBooleanExtra(EXTRA_PREVIEW, false)
    /** "Now" for the session dates; the screenshot test fixes it. */
    internal var nowMs: () -> Long = System::currentTimeMillis
    internal val shellView: Shell get() = shell

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        ui = Ui(this, AppState.connLog)
        shell = Shell(this, ui)
        shell.header("Room EQ", BuildConfigCompat.version(this).ifEmpty { null }, "Measure a speaker and fit a curve to it")
        shell.bar(emptyList(), "") {}
        shell.show()
        AppState.connLog.addListener(connListener)
        render()
        if (!preview) {
            if (AppState.secure.hasToken() && AppState.maUrl.isNotEmpty()) connect() else ui.status("Set up Music Assistant: tap the Music Assistant row.")
        }
    }

    override fun onResume() { super.onResume(); if (!preview) loadSessions(); showSafetyNotice() }

    /** The dialog of the level-match gain that was found on and switched off: shown once (the notice is taken). */
    internal var safetyDialog: android.app.AlertDialog? = null; private set
    internal fun showSafetyNotice() {
        val msg = SafetyNotice.take() ?: return
        AppState.connLog.add(msg)
        safetyDialog = app.roomeq.android.ui.CompareDialogs.safety(ui, msg)
    }

    private val connListener: (String) -> Unit = { ui.main.post { if (lastSheet?.isShowing == true && lastSheetKind == "details") detailsSheet() } }

    override fun onDestroy() { AppState.connLog.removeListener(connListener); ui.shutdown(); super.onDestroy() }

    private fun selected(): MaPlayer? = players.firstOrNull { it.playerId == AppState.prefs.getString("last_player", null) } ?: players.firstOrNull()

    // ------------------------------------------------------------------------------------------------ the screen

    internal fun render() {
        ui.reset()
        crashCard()
        val (maText, maTone) = HomeText.maValue(serverVersion != null, connecting, AppState.secure.hasToken() || preview, serverVersion, connectError)
        val top = ui.rowCard()
        top.row("Music Assistant", null, maText, valueTone = maTone, tag = "row-ma") { maSheet() }
        val p = selected()
        top.row("Speaker", "Where the fit is applied", p?.name ?: if (players.isEmpty()) "None yet" else "Choose", valueTone = if (p == null) Tone.WARN else Tone.NEUTRAL, tag = "row-speaker") { speakerSheet() }
        ui.btn("New measurement", primary = true) { openSession() }.tag = "new-measurement"

        ui.cap("Recent sessions")
        val card = ui.rowCard()
        val on = HomeText.onSpeaker(sessions)
        if (sessions.isEmpty()) card.row("No sessions yet", "Measure a speaker to start one", chevron = false, tag = "no-sessions")
        sessions.take(3).forEach { s -> sessionRow(card, s, s.id in on) }
        card.row("All sessions", if (sessions.size > 3) "${sessions.size} on this phone · import a session file" else "Import a session file", titleColor = ui.pal.accent, tag = "all-sessions") {
            startActivity(Intent(this, SessionsActivity::class.java))
        }

        ui.cap("Tools")
        val tools = ui.rowCard()
        tools.row("Mic check", "No sound is played", tag = "row-mic") { startActivity(Intent(this, MainActivity::class.java)) }
        val snap = p?.let { AppState.snapshots.last(it.playerId) }
        tools.row(
            "Undo last change on ${p?.name ?: "the speaker"}",
            if (snap == null) "Nothing to undo" else "Restores the setup from before ${FitText.timeShort(snap.takenAtMillis)}: ${FitText.nbUnits(snap.label)}",
            enabled = snap != null, tag = "row-undo",
        ) { undo() }
        tools.row("Compare presets", "Match levels, A/B and blind test", enabled = p != null, tag = "row-compare") { openCompare() }
        tools.row("Calibrate dB SPL", "Optional: set the dB SPL numbers against an SPL meter", enabled = p != null, tag = "row-spl-cal") { openMeterCal() }
        tools.row("Test sounds", "Check them on this phone", if (soundsResult != null) "\u2713 Checked" else null, valueTone = if (soundsResult != null) Tone.OK else Tone.NEUTRAL, tag = "row-sounds") { soundsSheet() }
        tools.row("Details", "Server, speaker type, connection events", tag = "row-details") { detailsSheet() }
        shell.footer()
    }

    private fun sessionRow(card: RowCard, s: SessionSummary, onSpeaker: Boolean) {
        card.row(s.speakerName, HomeText.sessionLine(s, nowMs()), pill = if (onSpeaker) "Applied" else null, tag = "session-${s.id}",
            more = { sessionMenu(s) }, onLongClick = { sessionMenu(s) }) { openSaved(s.id) }
    }

    private fun crashCard() {
        val c = AppState.crashes(this).last() ?: return
        val card = ui.rowCard()
        // the report's own text (a stack trace) is for the developer: it is copied with Copy, not read on the card
        card.finding(Tone.ERROR, "The app closed unexpectedly last time", "Copy the report and send it so the problem can be fixed.", tag = "crash")
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(14), 0, dp(14), dp(12)) }
        fun b(t: String, tag: String, f: () -> Unit) = Button(this).apply { text = t; this.tag = tag; Buttons.style(this, ui.pal, false); setOnClickListener { f() } }
        row.addView(b("Copy", "crash-copy") { ui.copy("Crash report", c) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(b("Dismiss", "crash-dismiss") { AppState.crashes(this).dismiss(); HeapEvidence.clear(this); render() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
        card.custom(row)
        // v0.3.5.2: after running out of memory the app wrote a heap dump; it goes to Downloads compressed (often 20-60 MB)
        val dump = HeapEvidence.dumpFile(this)
        if (dump.isFile) {
            card.finding(Tone.NEUTRAL, "Heap dump", "A snapshot of the app's memory from the crash (${dump.length() / 1_048_576}\u00A0MB before compression). Save it to Downloads to attach to a bug report. The saved copy has the Music Assistant token and network addresses removed unless you choose to keep them.", tag = "heap-dump")
            val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(14), 0, dp(14), dp(12)) }
            row2.addView(b("Save heap dump", "heap-dump-save") { askSaveDump() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.custom(row2)
        }
    }

    internal var heapDialog: android.app.AlertDialog? = null; private set

    /** Save is the default action and cleans the dump; keeping the token and addresses is an explicit tick. */
    private fun askSaveDump() {
        val include = CheckBox(this).apply {
            text = "Include the Music Assistant token and network addresses (debugging your own setup only; never post publicly)"
            isChecked = false; tag = "heap-dump-include"; textSize = 14f; setTextColor(ui.pal.text); minHeight = dp(48)
        }
        heapDialog = ui.roleDialog("Save the heap dump", listOf(
            ui.dialogText("The heap dump is cleaned of the Music Assistant token and network addresses by default, so it is safer to attach to a bug report. Not removed: IPv6 addresses, IPv4 addresses stored as numbers, and the bare 32-character test-sound token.", ui.pal.text2),
            include),
            listOf(DialogButton("Cancel", DialogRole.CANCEL), DialogButton("Save", DialogRole.EXPECTED) { saveDump(include.isChecked) }))
    }

    private fun saveDump(includeSensitive: Boolean) {
        Toast.makeText(this, "Saving the heap dump…", Toast.LENGTH_SHORT).show()
        Thread {
            val r = runCatching { HeapEvidence.saveDump(this, includeSensitive) }
            runOnUiThread {
                r.fold({ Toast.makeText(this, "Saved to $it", Toast.LENGTH_LONG).show() }, { e ->
                    val say = PlainError.say(e)
                    ui.showError("Could not save the heap dump", say.plain, retry = { saveDump(includeSensitive) }, details = say.details)
                })
                render()
            }
        }.start()
    }

    // ------------------------------------------------------------------------------------------------ sheets

    private fun show(sh: Sheet, kind: String): Sheet { lastSheetKind = kind; lastSheet = sh; sh.onDismiss = { render() }; return sh.show() }

    internal fun maSheet(): Sheet {
        val sh = ui.sheet().title("Music Assistant")
        sh.root.tag = "sheet-ma"
        val (t, _) = HomeText.maValue(serverVersion != null, connecting, AppState.secure.hasToken() || preview, serverVersion, connectError)
        sh.text(t + if (serverVersion != null) " · ${Fmt.count(players.size, "speaker")} found" else "")
        lateinit var url: EditText; lateinit var token: EditText
        ui.within(sh.body) {
            url = ui.edit("Server address (https only)", AppState.maUrl, "https://your-music-assistant")
            token = ui.edit("Admin long-lived token", "", if (AppState.secure.hasToken()) "Stored (leave empty to keep it)" else "From Music Assistant: Settings, Profile", password = true)
                .apply { typeface = android.graphics.Typeface.DEFAULT }
        }
        sh.note("Connection events", top = 14)
        sh.add(TextView(this).apply { text = connEvents(3); textSize = 14f; setTextColor(ui.pal.text2); setTextIsSelectable(true); tag = "ma-events" })
        sh.primary("Save and connect") {
            val u = url.text.toString().trim()
            if (!u.lowercase().startsWith("https://")) { ui.toast("The address must start with https:// (TLS only)."); return@primary }
            val tk = token.text.toString().trim()
            if (tk.isNotEmpty()) AppState.secure.putToken(tk)
            // a pending heap dump holds the old token and address, which a later save can no longer name: clean it of them first, or delete it
            val changed = tk.isNotEmpty() || u != AppState.maUrl.trim()
            val old = if (changed && HeapEvidence.dumpFile(this).isFile) runCatching { HeapEvidence.secretsToScrub() }.getOrNull() else null
            AppState.maUrl = u
            sh.dismiss(); connect()
            if (changed) HeapEvidence.credentialsChanged(this, old)
        }.tag = "ma-save"
        sh.secondary("Close").tag = "close"
        return show(sh, "ma")
    }

    private fun connEvents(n: Int): String {
        val l = AppState.connLog.lines.takeLast(n).reversed()
        return if (l.isEmpty()) "No events yet." else l.joinToString("\n") { EventLog.plain(it) }
    }

    internal fun speakerSheet(): Sheet {
        val sh = ui.sheet().title("Speaker").text("The speaker that new measurements and Apply use.")
        sh.root.tag = "sheet-speaker"
        val cur = selected()
        if (players.isEmpty()) sh.note(if (serverVersion == null) "Connect to Music Assistant first (the Music Assistant row)." else "Music Assistant reports no speakers.")
        players.forEach { p ->
            val why = when { p.dspForcedOffByGroup -> "Grouped: not measurable (ungroup it in Music Assistant)"; !p.available -> "Unavailable"; else -> null }
            sh.option(p.name, why, on = p.playerId == cur?.playerId, tag = "speaker-${p.playerId}") {
                AppState.prefs.edit().putString("last_player", p.playerId).apply()
                dsp = null; sh.dismiss(); speakerSheet(); if (!preview) readSpeaker()
            }
        }
        val d = dsp?.takeIf { it.first == cur?.playerId }?.second
        if (cur != null && d != null) ui.within(sh.body) { speakerFacts(cur, d) }
        sh.secondary("Reload speakers") { sh.dismiss(); connect() }.tag = "reload"
        sh.primary("Done") { sh.dismiss() }.tag = "done"
        return show(sh, "speaker")
    }

    /** The speaker's facts, notes, DSP chain and this app's EQ (built into the current [ui] target). */
    private fun speakerFacts(p: MaPlayer, d: JsonObject) {
        val enabled = (d["enabled"] as? JsonPrimitive)?.content == "true"
        val oursIdx = AppState.editor.locate(p.playerId, d)
        val undoSteps = (AppState.snapshots as? PrefsSnapshotStore)?.count(p.playerId) ?: 0
        ui.subhead("On ${p.name}")
        ui.kv().set(listOf(
            "State" to (p.playbackState ?: "unknown"),
            "Volume" to DisplayFmt.volume(p.volumeText),
            "DSP" to (if (enabled) "On" else "Off"),
            "Undo steps stored" to undoSteps.toString(),
        ))
        val notes = ArrayList<Pair<Tone, String>>()
        if (p.dspForcedOffByGroup) notes += Tone.WARN to "Grouped: Music Assistant turns DSP off for grouped players. Ungroup it to measure."
        if (oursIdx == null) notes += Tone.INFO to (
            if (AppState.editor.hasFingerprint(p.playerId)) "This app's fit on this speaker was changed or removed in Music Assistant, so it is treated as yours and left alone. The next Apply adds a new one."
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

    internal fun soundsSheet(): Sheet {
        val sh = ui.sheet().title("Test sounds")
            .text("The phone makes the test sounds itself, and Music Assistant fetches them from this phone over https, on your private network only. The server runs only while a measurement needs it.")
        sh.root.tag = "sheet-sounds"
        sh.add(TextView(this).apply {
            tag = "sounds-result"; textSize = 14f
            text = soundsResult?.let { r -> "$r (checked ${FitText.timeShort(soundsAtMs ?: nowMs())})" } ?: "Not checked yet."
            setTextColor(if (soundsResult != null) ui.pal.okFg else ui.pal.text2); setTextIsSelectable(true)
        })
        lateinit var hosted: CheckBox; lateinit var base: EditText
        ui.within(sh.body) {
            hosted = ui.check("Use a hosted https folder instead of the phone (fallback)", AppState.useHostedFallback)
            base = ui.edit("Hosted folder (https only)", AppState.stimulusBase, "https://…/room-eq/")
            ui.caption("Off by default. When on, a hosted file is used only if it is byte for byte the file this phone made.")
            ui.btn("Save the fallback setting") {
                val b = base.text.toString().trim()
                if ((hosted.isChecked || b.isNotEmpty()) && !b.lowercase().startsWith("https://")) { ui.toast("The hosted folder must start with https://"); return@btn }
                AppState.stimulusBase = b; AppState.useHostedFallback = hosted.isChecked
                ui.toast(if (hosted.isChecked) "Music Assistant will fetch the test sounds from the hosted folder." else "Music Assistant will fetch the test sounds from this phone.")
            }.tag = "save-fallback"
        }
        sh.primary("Check the test sounds on this phone") {
            ui.run("Making and checking the test sounds", { checkOnPhone() }) { r -> soundsResult = r; soundsAtMs = nowMs(); sh.dismiss(); soundsSheet() }
        }.tag = "check-sounds"
        sh.secondary("Close").tag = "close"
        return show(sh, "sounds")
    }

    internal fun detailsSheet(): Sheet {
        lastSheet?.takeIf { it.isShowing && lastSheetKind == "details" }?.dismiss()
        val sh = ui.sheet().title("Details")
        sh.root.tag = "sheet-details"
        ui.within(sh.body) {
            ui.kv().set(listOf(
                "Server" to AppState.maUrl.removePrefix("https://").ifEmpty { "Not set" },
                "Music Assistant version" to (serverVersion ?: "Not connected"),
                "API schema" to (schema ?: "-"),
                "Player provider (Music Assistant)" to (selected()?.provider ?: "-"),
            ))
        }
        sh.note("Connection events", top = 14)
        sh.add(TextView(this).apply { text = connEvents(40); textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE; setTextColor(ui.pal.text2); setTextIsSelectable(true); tag = "details-events" })
        sh.secondary("Close").tag = "close"
        return show(sh, "details")
    }

    /** ⋯ or press and hold on a session: its name and date, and a red Delete session that asks first. */
    internal fun sessionMenu(s: SessionSummary): Sheet {
        val sh = ui.sheet().title(s.speakerName).text(HomeText.whenText(s.createdAtMs, nowMs()))
        sh.root.tag = "sheet-session-menu"
        sh.add(TextView(this).apply {
            text = "Delete session"; tag = "menu-delete-session"; textSize = 15f; setTextColor(ui.pal.danger); minHeight = dp(48); gravity = android.view.Gravity.CENTER_VERTICAL
            isClickable = true; setOnClickListener { sh.dismiss(); askDelete(s) }
        })
        sh.secondary("Close").tag = "close"
        return show(sh, "session")
    }

    /** "Delete this session?" with a red Delete and a quiet Keep. Never touches the speaker. */
    internal fun askDelete(s: SessionSummary): Sheet {
        val sh = ui.sheet().title("Delete this session?").text("${s.speakerName}, ${HomeText.whenText(s.createdAtMs, nowMs())}. This can't be undone. The speaker's EQ is not changed.")
        sh.root.tag = "sheet-delete-session"
        sh.danger("Delete") { sh.dismiss(); delete(s.id) }.tag = "delete"
        sh.secondary("Keep").tag = "keep"
        return show(sh, "delete")
    }

    private fun delete(id: String) {
        val existed = AppState.sessionStore.delete(id)
        ui.toast(if (existed) "Session deleted." else "That session was already gone.")
        sessions = sessions.filter { it.id != id }
        render()
        if (!preview) loadSessions()
    }

    // ------------------------------------------------------------------------------------------------ data

    private fun loadSessions() {
        Thread {
            val l = runCatching { AppState.sessionStore.list() }.getOrDefault(emptyList())
            ui.main.post { if (!isDestroyed) { sessions = l; render() } }
        }.start()
    }

    /** Screenshot and UI tests: the sessions list as given. */
    internal fun previewSessions(list: List<SessionSummary>) { sessions = list; render() }
    /** Screenshot test: the test-sound check as done. */
    internal fun previewSounds(result: String, atMs: Long) { soundsResult = result; soundsAtMs = atMs; render() }

    private fun connect() {
        connecting = true; connectError = false; render()
        ui.run("Connecting to Music Assistant", {
            val info = AppState.connect()
            val list = AppState.connection.players().sortedBy { it.name.lowercase() }
            // v0.4: on every connect, a level-match gain a comparison left on is switched off (once, with a notice)
            runCatching { AppState.safetyCheck(list.filter { it.available && !it.dspForcedOffByGroup }.map { it.playerId }) }.onFailure { AppState.connLog.error("Level match gain check", it) }
            info to list
        }, always = { connecting = false }, failed = { connectError = true; render() }, retry = { connect() }) { (info, list) ->
            showPlayers(info.serverVersion.toString(), info.schemaVersion.toString(), list)
            showSafetyNotice()
        }
    }

    /** The connection facts and the speaker list (also used by the screenshot test with fake players). */
    internal fun showPlayers(serverVersion: String, schema: String, list: List<MaPlayer>) {
        this.serverVersion = serverVersion; this.schema = schema; players = list; connecting = false; connectError = false
        render()
        if (!preview) readSpeaker()
    }

    private fun readSpeaker() {
        val p = selected() ?: return
        if (!AppState.secure.hasToken()) return
        ui.run("Reading ${p.name}", { AppState.connection.getDsp(p.playerId) }) { d -> describe(p, d) }
    }

    /** The speaker's DSP as read (the Speaker sheet shows it). */
    internal fun describe(p: MaPlayer, d: JsonObject) { dsp = p.playerId to d; render() }

    private fun openSession() {
        val p = selected() ?: run { ui.toast("Connect to Music Assistant and pick a speaker first."); speakerSheet(); return }
        if (p.dspForcedOffByGroup) { ui.toast("${p.name} is grouped: ungroup it in Music Assistant first."); return }
        startActivity(Intent(this, SessionActivity::class.java).putExtra("player_id", p.playerId).putExtra("name", p.name).putExtra("kind", "RAW"))
    }

    private fun openCompare() {
        val p = selected() ?: return
        if (p.dspForcedOffByGroup) { ui.toast("${p.name} is grouped: ungroup it in Music Assistant first."); return }
        startActivity(CompareActivity.intent(this, p.playerId, p.name, null, null, origin = CompareBack.ORIGIN_HOME))
    }

    private fun openMeterCal() {
        val p = selected() ?: return
        startActivity(MeterCalActivity.intent(this, p.playerId, p.name, null))
    }

    private fun openSaved(id: String) { startActivity(Intent(this, SessionActivity::class.java).putExtra("id", id)) }

    private fun undo() {
        val p = selected() ?: return
        val snap = AppState.snapshots.last(p.playerId) ?: run { ui.toast("Nothing to undo for ${p.name}."); return }
        val chainBands = enabledChainBands(snap.config).size
        ui.confirmFacts("Undo the last change on ${p.name}?", listOf(
            "Restores the setup from before" to snap.label,
            "Saved" to FitText.dateTime(snap.takenAtMillis),
            "Active EQ bands then" to chainBands.toString(),
        ), "If music is playing, Music Assistant restarts playback.", "Undo") { runUndo(p.playerId, p.name, snap.label, force = false) }
    }

    private fun runUndo(playerId: String, name: String, label: String, force: Boolean) {
        ui.run("Undoing", { AppState.dspService().undoChecked(playerId, force) }) { res ->
            when (res) {
                is app.roomeq.android.ma.UndoResult.LiveChanged ->
                    ui.confirmOverwrite("Undo?", "The speaker's DSP changed after this app applied its fit. Undo will replace those later changes with the settings from before Apply.",
                        ok = "Undo anyway", cancel = "Keep current settings") { runUndo(playerId, name, label, force = true) }
                is app.roomeq.android.ma.UndoResult.NothingToUndo -> { ui.status("Nothing was restored: no undo entry was left for $name.", Tone.WARN); render() }
                is app.roomeq.android.ma.UndoResult.Restored -> { ui.status("Restored $name's setup from before \"$label\".", Tone.OK); render(); readSpeaker() }
            }
        }
    }

    /** Blocking and never throws: the real https server on the private address, a real TLS handshake from the phone to itself and one Range request, without the foreground service. */
    private fun checkOnPhone(): String {
        val r = app.roomeq.android.engine.serve.SelfCheck.run(AppState.stimulusHost, AppState.lastStimulusRate)
        AppState.connLog.add("Test sounds check: " + r.text)
        return r.text
    }

    companion object { const val EXTRA_PREVIEW = "preview" }
}
