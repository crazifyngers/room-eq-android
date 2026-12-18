package app.roomeq.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.capture.displayNameOf
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.engine.CalNames
import app.roomeq.android.ui.DefaultsEntry
import app.roomeq.android.ui.DialogButton
import app.roomeq.android.ui.DialogRole
import app.roomeq.android.ui.FitText
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.KitField
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.SettingsText
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF
import app.roomeq.android.ui.kit.AppScreen
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.FactGrid
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.LeadState
import app.roomeq.android.ui.kit.ListGroup
import app.roomeq.android.ui.kit.OkLine
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.Snackbar
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow
import app.roomeq.android.ui.kit.ownWidth
import app.roomeq.android.ui.kit.switchRow

/**
 * Settings (redesign 2026-12, mockup screen 3), opened from the gear of the speakers list. Everything set once, grouped by what it is about:
 * Music Assistant (address, token, Forget token; Show hidden speakers), Microphones (one entry per input with its calibration file and dB SPL
 * calibration, and the stand-alone mic check), Test sounds (source and check), New curves start with (fit defaults, distortion limits) and Diagnostics (connection
 * log, crash report, heap dump). Each row shows its value; a tap opens its sheet (a [BottomSheetView] over the screen).
 */
class SettingsActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var screen: AppScreen
    private lateinit var am: AudioManager
    private var mics: List<MicEntry> = emptyList()
    private var connecting = false
    private var connectError = false
    private var checking = false
    private var soundsResult: String? = null
    private var soundsOk: Boolean = true
    private var soundsAtMs: Long? = null
    /** Screenshot tests: what the Music Assistant row shows without a connection (connected, version, token stored). */
    private var fakeMa: Triple<Boolean, String?, Boolean>? = null
    /** The input whose calibration file is being picked. */
    private var pickingFor: MicEntry? = null
    private val preview get() = intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)
    private val calPrefs by lazy { getSharedPreferences("cal", MODE_PRIVATE) }
    /** "Now" for the dates; the screenshot test fixes it. */
    internal var nowMs: () -> Long = System::currentTimeMillis
    internal val screenView: AppScreen get() = screen
    /** The sheet last opened by this screen (tests read it). */
    internal var lastSheet: BottomSheetView? = null; private set
    private var lastSheetKind: String? = null

    /** One microphone input: its name, the key its calibration is stored under, and the device (null in a screenshot test). */
    internal class MicEntry(val label: String, val key: String, val device: AudioDeviceInfo?)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        ui = Ui(this, AppState.connLog)
        screen = AppScreen(this)
        screen.title("Settings")
        screen.onBack("Back to the speakers") { finish() }
        screen.show()
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (!preview) mics = AudioInputs.list(am).map { MicEntry(SettingsText.micName(it), AudioInputs.key(it), it) }
        AppState.connLog.addListener(connListener)
        render()
    }

    /** The connection log in the open Diagnostics sheet: a new log line updates its text in place (the sheet is not rebuilt, so scroll and selection stay). */
    private var eventsView: TextView? = null
    private val connListener: (String) -> Unit = {
        ui.main.post { if (lastSheet?.isShowing == true && lastSheetKind == "diagnostics") eventsView?.text = SettingsText.events(AppState.connLog.lines, EVENT_LINES) }
    }

    override fun onDestroy() { AppState.connLog.removeListener(connListener); ui.shutdown(); super.onDestroy() }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        if (BottomSheetView.handleBack(screen.root)) return
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun connected() = (fakeMa?.first ?: (AppState.connection.serverInfo != null)) && !connectError
    private fun tokenStored() = fakeMa?.third ?: (AppState.secure.hasToken() || preview)
    private fun version(): String? = fakeMa?.second ?: AppState.connection.serverInfo?.serverVersion?.toString()
    private fun maLine() = SettingsText.maValue(connected(), connecting, tokenStored(), version())

    /** A short confirmation at the bottom of the screen. */
    private fun note(text: String) = Snackbar.show(screen.root, Snackbar(this, text), dp(16))

    // ------------------------------------------------------------------------------------------------ the screen

    private fun row(label: String, value: String?, tag: String, icon: Icon? = null, lead: LeadState = LeadState.NEUTRAL, onClick: (() -> Unit)? = null): ValueRow =
        ValueRow(this, label, value, icon = icon, lead = lead, trailing = if (onClick != null) Trailing.Chevron else Trailing.None, onClick = onClick).also { it.tag = tag }

    internal fun render() {
        screen.clear()

        screen.label("Connection")
        screen.add(ListGroup(this).add(row("Music Assistant", maLine(), "row-ma", onClick = { maSheet() }))
            .add(switchRow(this, "Show hidden speakers", "Also list speakers that are disabled or hidden in Music Assistant", AppState.showHiddenSpeakers) { on ->
                AppState.showHiddenSpeakers = on
            }.apply { tag = "row-show-hidden" }))

        screen.label("Microphones")
        val micGroup = ListGroup(this)
        if (mics.isEmpty()) micGroup.add(row("No microphone found", "Plug in the USB measurement mic.", "no-mic", Icon.MIC, LeadState.WARN))
        mics.forEachIndexed { i, m ->
            val stored = calOf(m)   // the file is parsed once per render, for the row's tile and its line
            micGroup.add(row(m.label, micLine(m, stored), "mic-$i", Icon.MIC, if (stored.first != null) LeadState.OK else if (stored.third) LeadState.WARN else LeadState.NEUTRAL) { micSheet(m) })
        }
        micGroup.add(row("Mic check and live meter", "Level, RTA and input details", "row-mic-check") { startActivity(Intent(this, MainActivity::class.java)) })
        screen.add(micGroup)

        screen.label("Test sounds")
        val time = soundsAtMs?.let { FitText.timeShort(it) }
        screen.add(ListGroup(this)
            .add(row("Source", SettingsText.soundsSource(AppState.useHostedFallback, AppState.stimulusBase), "row-sounds-source") { soundsSheet() })
            .add(row("Check test sounds", SettingsText.soundsCheck(if (soundsResult != null) soundsOk else null, time, checking), "row-sounds-check") { checkSounds() }))

        screen.label("New curves start with")
        screen.add(ListGroup(this)
            .add(row("Fit defaults", DefaultsEntry.fitDefaultsLine(this), "row-fit-defaults") { DefaultsEntry.openFitDefaults(this, ui, onSaved = { render() }) })
            .add(row("Distortion limits", DefaultsEntry.distortionLimitsLine(this), "row-distortion-limits") { DefaultsEntry.openDistortionLimits(this, ui, onSaved = { render() }) }))

        screen.label("Help")
        val crashed = AppState.crashes(this).last() != null
        screen.add(ListGroup(this).add(row("Diagnostics", if (crashed) "Crash report, connection log, heap dump" else "Connection log, crash report, heap dump", "row-diagnostics", Icon.BUG,
            if (crashed) LeadState.WARN else LeadState.NEUTRAL) { diagnosticsSheet() }))
    }

    /** "Calibration mic.txt · 10 Hz to 20 kHz · dB SPL calibrated" / "No calibration file". */
    private fun micLine(m: MicEntry, stored: Triple<MicCal?, String?, Boolean>): String {
        val (cal, name, bad) = stored
        val spl = MeterCalActivity.micIdOfKey(cal, m.key)?.let { AppState.splCalibrations.get(it) } != null
        return SettingsText.micValue(cal?.let { CalNames.shown(name, it.headerLines.firstOrNull()) }, cal?.let { Fmt.hzRange(it.minHz, it.maxHz) }, bad, spl)
    }

    /** The stored calibration of [m] (the keys the session and the mic check use), its file name, and whether a stored file could not be read. */
    private fun calOf(m: MicEntry): Triple<MicCal?, String?, Boolean> {
        val t = calPrefs.getString("text.${m.key}", null) ?: return Triple(null, null, false)
        val c = runCatching { MicCal.parse(t) }.getOrNull()
        return Triple(c, calPrefs.getString("name.${m.key}", null), c == null)
    }

    // ------------------------------------------------------------------------------------------------ sheets

    private fun showSheet(sh: BottomSheetView, kind: String): BottomSheetView { lastSheetKind = kind; lastSheet = sh; sh.showIn(screen.root) { render() }; return sh }

    private fun muted(text: CharSequence, size: Float = Tokens.Type.VALUE): TextView = Kit.text(this, text, size, Tokens.of(this).muted)

    internal fun maSheet(): BottomSheetView {
        val sh = BottomSheetView(this, "Music Assistant", maLine())
        val url: EditText = KitField.edit(this, AppState.maUrl, "https://your-music-assistant", tag = "ma-url")
        val token: EditText = KitField.edit(this, "", if (tokenStored()) "Stored (leave empty to keep it)" else "From Music Assistant: Settings, Profile", password = true, tag = "ma-token")
        sh.add(KitField.label(this, "Server address (https only)"))
        sh.add(url)
        sh.add(KitField.label(this, "Admin long-lived token"))
        sh.add(token)
        if (tokenStored()) sh.add(ownWidth(KitButton(this, "Forget token", KitButton.Kind.DESTRUCTIVE, small = true).apply { tag = "forget-token"; setOnClickListener { askForgetToken() } }), 10)
        sh.add(SectionLabel(this, "Connection events"))
        sh.add(muted(SettingsText.events(AppState.connLog.lines, 3), Tokens.Type.VALUE).apply { setTextIsSelectable(true); tag = "ma-events" })
        sh.bar.button("Cancel", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
        sh.bar.primary("Save and connect") {
            val u = url.text.toString().trim()
            if (!u.lowercase().startsWith("https://")) { ui.toast("The address must start with https:// (TLS only)."); return@primary }
            val tk = token.text.toString().trim()
            // a pending heap dump holds the old token and address, which a later save can no longer name: cleaned of them (or deleted) before they change
            HeapEvidence.replaceCredentials(this, u, tk)
            AppState.credentialsVersion++
            sh.dismiss(); connect()
        }.tag = "ma-save"
        return showSheet(sh, "ma")
    }

    /** Checks the stored address and token (the speakers list connects again when it comes back). */
    private fun connect() {
        if (!AppState.secure.hasToken() || AppState.maUrl.isEmpty()) { render(); return }
        connecting = true; connectError = false; render()
        ui.run("Connecting to Music Assistant", { AppState.connect() }, always = { connecting = false }, failed = { connectError = true; render() }, retry = { connect() }) { info ->
            note("Connected to Music Assistant ${info.serverVersion}."); render()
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
        if (preview) fakeMa = Triple(false, null, false)   // a screenshot run has no real token to look at
        lastSheet?.takeIf { it.isShowing && lastSheetKind == "ma" }?.dismiss()
        render()
        note("The token was removed from this phone.")
    }

    /** One microphone: its calibration file and dB SPL calibration (the session's Microphone row reaches the same file). */
    internal fun micSheet(m: MicEntry): BottomSheetView {
        val (cal, name, bad) = calOf(m)
        val spl = MeterCalActivity.micIdOfKey(cal, m.key)?.let { AppState.splCalibrations.get(it) }
        val sh = BottomSheetView(this, m.label, m.device?.let { "Input: ${AudioInputs.label(it)}" })
        val fileValue = when {
            cal != null -> CalNames.shown(name, cal.headerLines.firstOrNull()) + " \u00B7 " + Fmt.hzRange(cal.minHz, cal.maxHz)
            bad -> "Cannot be read"
            else -> "None"
        }
        sh.row(ValueRow(this, "Calibration file", fileValue, Icon.FILE, if (cal != null) LeadState.OK else LeadState.NEUTRAL, Trailing.Chevron, inSheet = true) {
            pickingFor = m; sh.dismiss(); pickCal()
        }.also { it.tag = "mic-load-cal" })
        val splValue = if (spl != null) "Calibrated with a meter, ${FitText.dateTime(spl.atMs)}" else if (cal?.sensFactorDb != null) "Estimate from the calibration file" else "Not available (dBFS only)"
        sh.row(ValueRow(this, "dB SPL calibration", splValue, Icon.BARS, if (spl != null) LeadState.OK else LeadState.NEUTRAL, Trailing.Chevron, inSheet = true) {
            sh.dismiss(); openMeterCal(m)
        }.also { it.tag = "mic-spl-cal" })
        if (cal != null) sh.add(FactGrid(this, listOf("Calibration range" to Fmt.hzRange(cal.minHz, cal.maxHz), "Calibration points" to cal.freqHz.size.toString())).apply { tag = "mic-cal-facts" }, 12)
        sh.add(muted("New sessions with this input use its file. Without one the result is relative to the mic.", Tokens.Type.CAPTION).apply { tag = "mic-note" }, 12)
        sh.bar.button("Close", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
        return showSheet(sh, "mic")
    }

    private fun openMeterCal(m: MicEntry) {
        val p = AppState.lastPlayer ?: run { ui.toast("Open a speaker first: the calibration plays its test noise on the speaker you opened last."); return }
        startActivity(MeterCalActivity.intent(this, p.first, p.second, m.key))
    }

    private fun pickCal() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, REQ_CAL)
    }

    @Deprecated("simple Activity result")
    public override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(req, res, data)
        if (req != REQ_CAL || res != RESULT_OK) return
        val m = pickingFor ?: return
        val uri = data?.data ?: return
        val name = displayNameOf(contentResolver, uri)
        val text = try { contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: throw IllegalStateException("the file could not be opened") }
        catch (e: Exception) { AppState.connLog.error("Reading $name", e); PlainError.say(e).let { ui.showError("Could not read $name", it.plain, details = it.details) }; return }
        val parsed = try { MicCal.parse(text) } catch (e: Exception) {
            AppState.connLog.error("Calibration file $name", e)
            calImportError(name, PlainError.say(e).details); return
        }
        calPrefs.edit().putString("text.${m.key}", text).putString("name.${m.key}", name).apply()
        AppState.connLog.add("calibration file loaded in Settings: $name, ${parsed.freqHz.size} points")
        render(); micSheet(m)
    }

    /** A file that is not a calibration file: plain words on the dialog, the raw reason under Details. */
    private fun calImportError(name: String, details: String?) =
        ui.showError("Not a calibration file", "$name has no readable calibration lines. Expected lines of \"frequency dB\".", details = details)

    /** Screenshot test: the dialog a bad calibration file brings up. */
    internal fun previewCalImportError() = calImportError("mic-calibration.txt", "IllegalArgumentException: calibration needs at least two points")

    internal fun soundsSheet(): BottomSheetView {
        val sh = BottomSheetView(this, "Test sounds", "The phone makes the test sounds itself, and Music Assistant fetches them from this phone over HTTPS, on your private network only.")
        var hosted = AppState.useHostedFallback
        lateinit var phone: OptionCard; lateinit var folder: OptionCard
        phone = OptionCard(this, "Served by this phone over HTTPS", "The server runs only while a measurement needs it.", !hosted) { hosted = false; phone.setPicked(true); folder.setPicked(false) }
        folder = OptionCard(this, "Hosted https folder fallback", "Off by default. A hosted file is used only if it is byte for byte the file this phone made.", hosted) { hosted = true; phone.setPicked(false); folder.setPicked(true) }
        phone.tag = "sounds-phone"; folder.tag = "sounds-hosted"
        sh.add(phone, 4)
        sh.add(folder, 10)
        val base = KitField.edit(this, AppState.stimulusBase, "https://\u2026/room-eq/", tag = "hosted-base")
        sh.add(KitField.label(this, "Hosted folder (https only)"))
        sh.add(base)
        // the check: a tonal button, then the last result as a green line or an amber card
        sh.add(SectionLabel(this, "Check"))
        sh.add(muted("Makes the test sounds on this phone and fetches one over HTTPS. No sound is played."))
        sh.add(ownWidth(KitButton(this, "Check test sounds", KitButton.Kind.TONAL).apply { tag = "sounds-check"; setOnClickListener { sh.dismiss(); checkSounds() } }), 10)
        soundsResult?.let { r ->
            val at = soundsAtMs?.let { FitText.timeShort(it) } ?: ""
            if (soundsOk) sh.add(OkLine(this, "Check passed \u00B7 $at").apply { tag = "sounds-ok" }, 10)
            else {
                // the check's own report names the Java exception: plain words on the card, the report under Details
                val say = SettingsText.soundsFailure(r)
                sh.add(AttentionCard(this, "The test sound check failed", say.plain).apply { tag = "sounds-failed" }, 10)
                say.details?.let { sh.add(ui.detailsExpander(it), 4) }
            }
            if (soundsOk) sh.add(muted(r, Tokens.Type.CAPTION).apply { setTextIsSelectable(true); tag = "sounds-details" }, 4)
        }
        sh.bar.button("Cancel", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
        sh.bar.primary("Save") {
            val b = base.text.toString().trim()
            if ((hosted || b.isNotEmpty()) && !b.lowercase().startsWith("https://")) { ui.toast("The hosted folder must start with https://"); return@primary }
            AppState.stimulusBase = b; AppState.useHostedFallback = hosted
            ui.toast(if (hosted) "Music Assistant will fetch the test sounds from the hosted folder." else "Music Assistant will fetch the test sounds from this phone.")
            sh.dismiss()
        }.tag = "save-fallback"
        return showSheet(sh, "sounds")
    }

    /** Makes the test sounds and fetches one from the phone's own https server; nothing is played. */
    private fun checkSounds() {
        if (ui.busy) { ui.toast("Still working on the previous step."); return }
        checking = true; render()
        ui.run("Making and checking the test sounds", { checkOnPhone() }, always = { checking = false }, failed = { render() }) { r ->
            soundsResult = r.text; soundsOk = r.ok; soundsAtMs = nowMs(); render()
        }
    }

    /** Screenshot test: the test-sound check as done ([ok] false: as failed). */
    internal fun previewSounds(result: String, atMs: Long, ok: Boolean = true) { soundsResult = result; soundsOk = ok; soundsAtMs = atMs; render() }

    /** Screenshot test: the Music Assistant row as it reads with [connected], the server [version] and a stored token or none. */
    internal fun previewMa(connected: Boolean, version: String?, tokenStored: Boolean = true) { fakeMa = Triple(connected, version, tokenStored); render() }

    /** Screenshot test: these inputs (name to key) instead of the phone's. */
    internal fun previewMics(list: List<Pair<String, String>>) { mics = list.map { MicEntry(it.first, it.second, null) }; render() }

    /** The input called [label] in the list (tests open its sheet). */
    internal fun micNamed(label: String): MicEntry = mics.first { it.label == label }

    /** Blocking and never throws: the real https server on the private address, a real TLS handshake from the phone to itself and one Range request, without the foreground service. */
    private fun checkOnPhone(): app.roomeq.android.engine.serve.CheckReport {
        val r = app.roomeq.android.engine.serve.SelfCheck.run(AppState.stimulusHost, AppState.lastStimulusRate)
        AppState.connLog.add("Test sounds check: " + r.text)
        return r
    }

    /** Diagnostics: the server facts, the crash report, the heap dump and the connection log. */
    internal fun diagnosticsSheet(): BottomSheetView {
        lastSheet?.takeIf { it.isShowing && lastSheetKind == "diagnostics" }?.dismiss()
        val sh = BottomSheetView(this, "Diagnostics")
        val info = AppState.connection.serverInfo
        sh.add(FactGrid(this, listOf(
            "Server" to AppState.maUrl.removePrefix("https://").ifEmpty { "Not set" },
            "Music Assistant version" to (if (connected()) version() ?: "-" else "Not connected"),   // the same reading as the Music Assistant row
            "API schema" to (info?.schemaVersion?.toString() ?: "-"),
        )).apply { tag = "diag-facts" }, 4)

        // the last crash: the report's own text (a stack trace) is for the developer, so it is copied with Copy report, not read here
        sh.add(SectionLabel(this, "Crash report"))
        val c = AppState.crashes(this).last()
        if (c == null) sh.add(OkLine(this, "No crash report. The app has not closed unexpectedly since the last report was cleared.").apply { tag = "crash-none" })
        else {
            sh.add(AttentionCard(this, "The app closed unexpectedly last time", "Copy the report and send it so the problem can be fixed.").apply { tag = "crash" })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(KitButton(this, "Copy report", KitButton.Kind.OUTLINE, small = true).apply { tag = "crash-copy"; setOnClickListener { ui.copy("Crash report", c) } })
            row.addView(KitButton(this, "Clear", KitButton.Kind.DESTRUCTIVE, small = true).apply {
                tag = "crash-dismiss"
                setOnClickListener { AppState.crashes(this@SettingsActivity).dismiss(); HeapEvidence.clear(this@SettingsActivity); diagnosticsSheet() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
            sh.add(row, 6)
        }

        // after running out of memory the app wrote a heap dump; it goes to Downloads compressed (often 20-60 MB)
        sh.add(SectionLabel(this, "Heap dump"))
        val dump = HeapEvidence.dumpFile(this)
        if (dump.isFile) {
            sh.add(KitCard(this).lines(null, "A snapshot of the app's memory from the crash",
                "${dump.length() / 1_048_576}\u00A0MB before compression. Save it to Downloads to attach to a bug report. The saved copy has the Music Assistant token and network addresses removed unless you choose to keep them.").apply { tag = "heap-dump" })
            sh.add(ownWidth(KitButton(this, "Save heap dump", KitButton.Kind.TONAL, small = true).apply { tag = "heap-dump-save"; setOnClickListener { askSaveDump() } }), 6)
        } else sh.add(muted("No heap dump. One is written when the app runs out of memory.", Tokens.Type.CAPTION).apply { tag = "heap-none" })

        sh.add(SectionLabel(this, "Connection events"))
        // selectable, so a line can be copied by hand; there is no Copy button (the log names hosts and speakers and is not cleaned)
        eventsView = sh.add(muted(SettingsText.events(AppState.connLog.lines, EVENT_LINES), Tokens.Type.CAPTION).apply {
            typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true); tag = "details-events"
            background = Kit.shape(Tokens.of(this@SettingsActivity).surface2, dpF(12)); setPadding(dp(12), dp(10), dp(12), dp(10))
        })
        sh.bar.button("Close", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
        return showSheet(sh, "diagnostics")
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
        Toast.makeText(this, "Saving the heap dump\u2026", Toast.LENGTH_SHORT).show()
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

    companion object {
        const val REQ_CAL = 12
        /** The connection log lines the Diagnostics sheet shows. */
        const val EVENT_LINES = 40
    }
}
