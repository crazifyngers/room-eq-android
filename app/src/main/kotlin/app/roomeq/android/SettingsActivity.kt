package app.roomeq.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.capture.displayNameOf
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.engine.CalNames
import app.roomeq.android.engine.EventLog
import app.roomeq.android.ui.Buttons
import app.roomeq.android.ui.DefaultsEntry
import app.roomeq.android.ui.DialogButton
import app.roomeq.android.ui.DialogRole
import app.roomeq.android.ui.FitText
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.HomeText
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.Shell
import app.roomeq.android.ui.Sheet
import app.roomeq.android.ui.Tone
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp

/**
 * Settings (redesign 2026-12, mockup screen 3), opened from the gear of the speakers list. Everything set once, grouped by what it is about:
 * Music Assistant (address, token, Forget token), Microphones (one entry per input with its calibration file and dB SPL calibration, and the
 * stand-alone mic check), Test sounds (source and check), New curves start with (fit defaults, distortion limits) and Diagnostics (connection
 * log, crash report, heap dump). Each row shows its value; a tap opens its sheet.
 */
class SettingsActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var shell: Shell
    private lateinit var am: AudioManager
    private var devices: List<AudioDeviceInfo> = emptyList()
    private var connecting = false
    private var connectError = false
    private var soundsResult: String? = null
    private var soundsAtMs: Long? = null
    /** The input whose calibration file is being picked. */
    private var pickingFor: AudioDeviceInfo? = null
    private val preview get() = intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)
    private val calPrefs by lazy { getSharedPreferences("cal", MODE_PRIVATE) }
    /** "Now" for the dates; the screenshot test fixes it. */
    internal var nowMs: () -> Long = System::currentTimeMillis
    internal val shellView: Shell get() = shell
    /** The sheet last opened by this screen (tests read it). */
    internal var lastSheet: Sheet? = null; private set
    private var lastSheetKind: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        ui = Ui(this, AppState.connLog)
        shell = Shell(this, ui)
        shell.header("Settings", null, null)
        shell.onBack { finish() }
        shell.backDescription("Back to the speakers")
        shell.bar(emptyList(), "") {}
        shell.show()
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (!preview) devices = AudioInputs.list(am)
        AppState.connLog.addListener(connListener)
        render()
    }

    private val connListener: (String) -> Unit = { ui.main.post { if (lastSheet?.isShowing == true && lastSheetKind == "diagnostics") diagnosticsSheet() } }

    override fun onDestroy() { AppState.connLog.removeListener(connListener); ui.shutdown(); super.onDestroy() }

    private fun connected() = AppState.connection.serverInfo != null && !connectError

    // ------------------------------------------------------------------------------------------------ the screen

    internal fun render() {
        ui.reset()
        ui.cap("Connection")
        val ma = ui.rowCard()
        val (maText, maTone) = HomeText.maValue(connected() && !preview, connecting, AppState.secure.hasToken() || preview, AppState.connection.serverInfo?.serverVersion?.toString(), connectError)
        ma.row("Music Assistant", AppState.maUrl.removePrefix("https://").ifEmpty { "Address not set" } + " · " + (if (AppState.secure.hasToken() || preview) "token stored" else "no token"),
            maText, valueTone = maTone, tag = "row-ma") { maSheet() }
        ma.row("Forget token", "Removes the stored token from this phone", titleColor = ui.pal.danger, enabled = AppState.secure.hasToken() || preview, chevron = false, tag = "row-forget-token") { askForgetToken() }

        ui.cap("Microphones")
        val mics = ui.rowCard()
        if (devices.isEmpty()) mics.row("No microphone found", "Plug in the USB measurement mic.", chevron = false, tag = "no-mic")
        devices.forEachIndexed { i, d -> mics.row(AudioInputs.label(d), micLine(d), tag = "mic-$i") { micSheet(d) } }
        mics.row("Mic check and live meter", "Level, RTA and input details · no sound is played", tag = "row-mic-check") { startActivity(Intent(this, MainActivity::class.java)) }

        ui.cap("Test sounds")
        val snd = ui.rowCard()
        snd.row("Source", if (AppState.useHostedFallback) "Hosted https folder (fallback)" else "Served by this phone over https", tag = "row-sounds-source") { soundsSheet() }
        snd.row("Check test sounds", soundsResult?.let { r -> "$r · checked ${FitText.timeShort(soundsAtMs ?: nowMs())}" } ?: "Makes them on this phone and fetches one over https. No sound is played.",
            if (soundsResult != null) "\u2713 Checked" else null, valueTone = if (soundsResult != null) Tone.OK else Tone.NEUTRAL, tag = "row-sounds-check") { checkSounds() }

        ui.cap("New curves start with")
        val defs = ui.rowCard()
        defs.row("Fit defaults", DefaultsEntry.FIT_DEFAULTS_LINE, tag = "row-fit-defaults") { DefaultsEntry.openFitDefaults(this, ui) }
        defs.row("Distortion limits", DefaultsEntry.DISTORTION_LIMITS_LINE, tag = "row-distortion-limits") { DefaultsEntry.openDistortionLimits(this, ui) }

        ui.cap("Help")
        val help = ui.rowCard()
        val crashed = AppState.crashes(this).last() != null
        help.row("Diagnostics", "Connection log, crash report, heap dump", if (crashed) "Crash report" else null, valueTone = if (crashed) Tone.ERROR else Tone.NEUTRAL, tag = "row-diagnostics") { diagnosticsSheet() }
        shell.footer()
    }

    /** "Calibration mic.txt · 4.68 Hz–19.2 kHz · dB SPL calibrated" / "No calibration file". */
    private fun micLine(d: AudioDeviceInfo): String {
        val (cal, name, bad) = calOf(d)
        val spl = MeterCalActivity.micIdOf(cal, d)?.let { AppState.splCalibrations.get(it) } != null
        val file = when {
            cal != null -> "Calibration ${CalNames.shown(name, cal.headerLines.firstOrNull())} · ${Fmt.hzRange(cal.minHz, cal.maxHz)}"
            bad -> "The stored calibration file cannot be read"
            else -> "No calibration file"
        }
        return file + if (spl) " · dB SPL calibrated" else ""
    }

    /** The stored calibration of [d] (the keys the session and the mic check use), its file name, and whether a stored file could not be read. */
    private fun calOf(d: AudioDeviceInfo): Triple<MicCal?, String?, Boolean> {
        val key = AudioInputs.key(d)
        val t = calPrefs.getString("text.$key", null) ?: return Triple(null, null, false)
        val c = runCatching { MicCal.parse(t) }.getOrNull()
        return Triple(c, calPrefs.getString("name.$key", null), c == null)
    }

    // ------------------------------------------------------------------------------------------------ sheets

    private fun show(sh: Sheet, kind: String): Sheet { lastSheetKind = kind; lastSheet = sh; sh.onDismiss = { render() }; return sh.show() }

    internal fun maSheet(): Sheet {
        val sh = ui.sheet().title("Music Assistant")
        sh.root.tag = "sheet-ma"
        val (t, _) = HomeText.maValue(connected(), connecting, AppState.secure.hasToken() || preview, AppState.connection.serverInfo?.serverVersion?.toString(), connectError)
        sh.text(t)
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
            // a pending heap dump holds the old token and address, which a later save can no longer name: cleaned of them (or deleted) before they change
            HeapEvidence.replaceCredentials(this, u, tk)
            AppState.credentialsVersion++
            sh.dismiss(); connect()
        }.tag = "ma-save"
        sh.secondary("Close").tag = "close"
        return show(sh, "ma")
    }

    /** Checks the stored address and token (the speakers list connects again when it comes back). */
    private fun connect() {
        if (!AppState.secure.hasToken() || AppState.maUrl.isEmpty()) { render(); return }
        connecting = true; connectError = false; render()
        ui.run("Connecting to Music Assistant", { AppState.connect() }, always = { connecting = false }, failed = { connectError = true; render() }, retry = { connect() }) { info ->
            ui.status("Connected to Music Assistant ${info.serverVersion}.", Tone.OK); render()
        }
    }

    /** "Forget the token?": a red Forget token beside a quiet Keep. Only the token on this phone is removed. Returns the dialog (for the tests). */
    internal fun askForgetToken(): android.app.AlertDialog? = ui.roleDialog("Forget the token?",
        listOf(ui.dialogText("The Music Assistant token is removed from this phone. The app cannot reach Music Assistant until you enter a token again. Nothing changes on Music Assistant or on the speakers.")),
        listOf(DialogButton("Keep", DialogRole.CANCEL), DialogButton("Forget token", DialogRole.DESTRUCTIVE) { forgetToken() }))

    private fun forgetToken() {
        // a pending heap dump holds the token, which a later save can no longer name: cleaned of it (or deleted) first
        val old = if (HeapEvidence.dumpFile(this).isFile) runCatching { HeapEvidence.secretsToScrub() }.getOrNull() else null
        AppState.secure.clear()
        AppState.background.execute { runCatching { AppState.connection.close() } }
        HeapEvidence.credentialsChanged(this, old)
        AppState.credentialsVersion++
        AppState.connLog.add("Music Assistant token removed from this phone (Settings, Forget token)")
        connectError = false
        ui.status("The token was removed from this phone.", Tone.OK)
        render()
    }

    private fun connEvents(n: Int): String {
        val l = AppState.connLog.lines.takeLast(n).reversed()
        return if (l.isEmpty()) "No events yet." else l.joinToString("\n") { EventLog.plain(it) }
    }

    /** One microphone: its calibration file and dB SPL calibration (the session's Microphone row reaches the same file). */
    internal fun micSheet(d: AudioDeviceInfo): Sheet {
        val sh = ui.sheet().title(AudioInputs.label(d))
        sh.root.tag = "sheet-mic"
        val (cal, name, bad) = calOf(d)
        val micId = MeterCalActivity.micIdOf(cal, d)
        val spl = micId?.let { AppState.splCalibrations.get(it) }
        ui.within(sh.body) {
            ui.kv().set(listOf(
                "Calibration file" to when { cal != null -> CalNames.shown(name, cal.headerLines.firstOrNull()); bad -> "Cannot be read"; else -> "None" },
            ) + (cal?.let { c -> listOf("Calibration range" to Fmt.hzRange(c.minHz, c.maxHz), "Calibration points" to c.freqHz.size.toString()) } ?: emptyList()) + listOf(
                "dB SPL" to if (spl != null) "Calibrated with a meter, ${FitText.dateTime(spl.atMs)}" else if (cal?.sensFactorDb != null) "Estimate from the calibration file" else "Not available (dBFS only)",
            ))
            ui.caption("New sessions with this input use its file. Without one the result is relative to the mic.")
        }
        sh.secondary("Load calibration file") { pickingFor = d; sh.dismiss(); pickCal() }.tag = "mic-load-cal"
        sh.secondary("Calibrate dB SPL with an SPL meter") { sh.dismiss(); openMeterCal(d) }.tag = "mic-spl-cal"
        sh.secondary("Close").tag = "close"
        return show(sh, "mic")
    }

    private fun openMeterCal(d: AudioDeviceInfo) {
        val p = AppState.lastPlayer ?: run { ui.toast("Open a speaker first: the calibration plays its test noise on the speaker you opened last."); return }
        startActivity(MeterCalActivity.intent(this, p.first, p.second, AudioInputs.key(d)))
    }

    private fun pickCal() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, REQ_CAL)
    }

    @Deprecated("simple Activity result")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(req, res, data)
        if (req != REQ_CAL || res != RESULT_OK) return
        val d = pickingFor ?: return
        val uri = data?.data ?: return
        val name = displayNameOf(contentResolver, uri)
        val text = try { contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: throw IllegalStateException("the file could not be opened") }
        catch (e: Exception) { AppState.connLog.error("Reading $name", e); PlainError.say(e).let { ui.showError("Could not read $name", it.plain, details = it.details) }; return }
        val parsed = try { MicCal.parse(text) } catch (e: Exception) {
            AppState.connLog.error("Calibration file $name", e)
            ui.showError("Not a calibration file", "$name has no readable calibration lines. Expected lines of \"frequency dB\".", details = PlainError.say(e).details); return
        }
        calPrefs.edit().putString("text." + AudioInputs.key(d), text).putString("name." + AudioInputs.key(d), name).apply()
        AppState.connLog.add("calibration file loaded in Settings: $name, ${parsed.freqHz.size} points")
        render(); micSheet(d)
    }

    internal fun soundsSheet(): Sheet {
        val sh = ui.sheet().title("Test sounds")
            .text("The phone makes the test sounds itself, and Music Assistant fetches them from this phone over https, on your private network only. The server runs only while a measurement needs it.")
        sh.root.tag = "sheet-sounds"
        lateinit var hosted: CheckBox; lateinit var base: EditText
        ui.within(sh.body) {
            hosted = ui.check("Use a hosted https folder instead of the phone (fallback)", AppState.useHostedFallback)
            base = ui.edit("Hosted folder (https only)", AppState.stimulusBase, "https://…/room-eq/")
            ui.caption("Off by default. When on, a hosted file is used only if it is byte for byte the file this phone made.")
        }
        sh.primary("Save") {
            val b = base.text.toString().trim()
            if ((hosted.isChecked || b.isNotEmpty()) && !b.lowercase().startsWith("https://")) { ui.toast("The hosted folder must start with https://"); return@primary }
            AppState.stimulusBase = b; AppState.useHostedFallback = hosted.isChecked
            ui.toast(if (hosted.isChecked) "Music Assistant will fetch the test sounds from the hosted folder." else "Music Assistant will fetch the test sounds from this phone.")
            sh.dismiss()
        }.tag = "save-fallback"
        sh.secondary("Close").tag = "close"
        return show(sh, "sounds")
    }

    /** Makes the test sounds and fetches one from the phone's own https server; nothing is played. */
    private fun checkSounds() {
        ui.run("Making and checking the test sounds", { checkOnPhone() }) { r -> soundsResult = r; soundsAtMs = nowMs(); render() }
    }

    /** Screenshot test: the test-sound check as done. */
    internal fun previewSounds(result: String, atMs: Long) { soundsResult = result; soundsAtMs = atMs; render() }

    /** Blocking and never throws: the real https server on the private address, a real TLS handshake from the phone to itself and one Range request, without the foreground service. */
    private fun checkOnPhone(): String {
        val r = app.roomeq.android.engine.serve.SelfCheck.run(AppState.stimulusHost, AppState.lastStimulusRate)
        AppState.connLog.add("Test sounds check: " + r.text)
        return r.text
    }

    /** Diagnostics: the server facts, the connection log, the crash report and the heap dump. */
    internal fun diagnosticsSheet(): Sheet {
        lastSheet?.takeIf { it.isShowing && lastSheetKind == "diagnostics" }?.dismiss()
        val sh = ui.sheet().title("Diagnostics")
        sh.root.tag = "sheet-diagnostics"
        ui.within(sh.body) {
            val info = AppState.connection.serverInfo
            ui.kv().set(listOf(
                "Server" to AppState.maUrl.removePrefix("https://").ifEmpty { "Not set" },
                "Music Assistant version" to (info?.serverVersion?.toString() ?: "Not connected"),
                "API schema" to (info?.schemaVersion?.toString() ?: "-"),
            ))
            crashCard()
        }
        sh.note("Connection events", top = 14)
        sh.add(TextView(this).apply { text = connEvents(40); textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE; setTextColor(ui.pal.text2); setTextIsSelectable(true); tag = "details-events" })
        sh.secondary("Close").tag = "close"
        return show(sh, "diagnostics")
    }

    /** The last crash's report (Copy, Dismiss) and the heap dump written after running out of memory (Save). Built into the current [ui] target. */
    private fun crashCard() {
        val c = AppState.crashes(this).last()
        val card = ui.rowCard()
        fun b(t: String, tag: String, f: () -> Unit) = Button(this).apply { text = t; this.tag = tag; Buttons.style(this, ui.pal, false); setOnClickListener { f() } }
        if (c == null) card.finding(Tone.OK, "No crash report", "The app has not closed unexpectedly since the last report was dismissed.", tag = "crash-none")
        else {
            // the report's own text (a stack trace) is for the developer: it is copied with Copy, not read on the card
            card.finding(Tone.ERROR, "The app closed unexpectedly last time", "Copy the report and send it so the problem can be fixed.", tag = "crash")
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(14), 0, dp(14), dp(12)) }
            row.addView(b("Copy", "crash-copy") { ui.copy("Crash report", c) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(b("Dismiss", "crash-dismiss") { AppState.crashes(this).dismiss(); HeapEvidence.clear(this); lastSheet?.dismiss(); diagnosticsSheet() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
            card.custom(row)
        }
        // after running out of memory the app wrote a heap dump; it goes to Downloads compressed (often 20-60 MB)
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
        AppState.background.execute {
            val r = runCatching { HeapEvidence.saveDump(this, includeSensitive) }
            runOnUiThread {
                r.fold({ Toast.makeText(this, "Saved to $it", Toast.LENGTH_LONG).show() }, { e ->
                    val say = PlainError.say(e)
                    // a dump that cannot be cleaned fails the same way every time: say why, and offer no Retry
                    ui.showError("Could not save the heap dump", say.plain, retry = if (e is HeapEvidence.CannotCleanDump) null else ({ saveDump(includeSensitive) }), details = say.details)
                })
                render()
            }
        }
    }

    /** Screenshot and UI tests: the inputs as given. */
    internal fun previewDevices(list: List<AudioDeviceInfo>) { devices = list; render() }

    companion object { const val REQ_CAL = 12 }
}
