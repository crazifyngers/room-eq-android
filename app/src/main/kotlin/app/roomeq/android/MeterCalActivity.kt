package app.roomeq.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.capture.SessionAudioInput
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.analysis.SplCalibration
import app.roomeq.android.core.analysis.SplScale
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.MaStimulusPlayer
import app.roomeq.android.engine.MeterCalCancelled
import app.roomeq.android.engine.MeterCalFlow
import app.roomeq.android.engine.MeterCalMeasurement
import app.roomeq.android.engine.MeterCalRequest
import app.roomeq.android.engine.SystemClock
import app.roomeq.android.engine.VolumeReader
import app.roomeq.android.ui.DialogButton
import app.roomeq.android.ui.DialogRole
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.MicPermission
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.kit.AppScreen
import app.roomeq.android.ui.kit.ownWidth
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.BottomActionBar
import app.roomeq.android.ui.kit.FactGrid
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.ListGroup
import app.roomeq.android.ui.kit.Snackbar
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.switchRow
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Optional meter calibration ("Calibrate dB SPL"): the phone plays its band-limited pink noise on the chosen speaker at the volume
 * the user confirmed, records it with the mic, and the user types what an SPL meter read (C- or Z-weighted, slow). The offset (reading minus
 * the dBFS the mic recorded) is stored for that mic and replaces the estimate from the Sens Factor. The noise plays only after the Start
 * button is pressed. Every ending is a dialog that says finished, failed or stopped, with the next step as a button.
 * Built from the redesign kit ([AppScreen]): the facts, what you need, the confirm switch, and a bottom bar with the filled Start.
 */
class MeterCalActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var screen: AppScreen
    private lateinit var am: AudioManager
    private lateinit var input: SessionAudioInput
    private var playerId = ""
    private var speaker = ""
    private var inputKey: String? = null
    private val log: EventLog get() = AppState.sessionLog ?: AppState.connLog
    internal var exec: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "metercal-worker").apply { isDaemon = true } }
    private var flow: MeterCalFlow? = null
    @Volatile private var running = false
    private var runningDialog: AlertDialog? = null
    internal var dialog: AlertDialog? = null; private set
    private val preview get() = intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)
    internal val screenView: AppScreen get() = screen

    // what the screen shows (read from the phone and the speaker when it opens; the screenshot test sets them)
    private var volumeText = "reading\u2026"
    private var volumeValue: Double? = null
    private var micName = "No input found"
    private var micId: String? = null
    private var sens: Double? = null
    private var stored: SplCalibration? = null
    /** The "I am ready for the noise" switch. Cleared when a run ends, so the next one is confirmed again. */
    private var confirmed = false
    /** The microphone permission was refused: the screen says so, with a way to allow it. */
    private var micDenied = false
    private var startButton: KitButton? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)   // the mic stops when the screen sleeps
        playerId = intent.getStringExtra(EXTRA_PLAYER) ?: ""
        speaker = intent.getStringExtra(EXTRA_NAME) ?: "Speaker 1"
        inputKey = intent.getStringExtra(EXTRA_INPUT_KEY)
        am = getSystemService(AUDIO_SERVICE) as AudioManager
        input = SessionAudioInput(this)
        ui = Ui(this, AppState.connLog)
        screen = AppScreen(this)
        screen.title("Calibrate dB SPL", speaker)
        screen.onBack("Back") { finish() }
        screen.show()
        if (preview) { render(); return }
        readMic()
        render()
        exec.execute {
            val v = runCatching { AppState.connection.player(playerId).volumeLevel }.getOrNull()
            ui.main.post { volumeValue = v; volumeText = v?.let { DisplayFmt.volume(Math.round(it).toString()) } ?: "not reported by Music Assistant"; render() }
        }
    }

    override fun onDestroy() { flow?.cancel(); runningDialog?.dismiss(); input.close(); ui.shutdown(); super.onDestroy() }
    override fun onStop() { if (running) flow?.cancel(); super.onStop() }

    /** A short note at the bottom of the screen, above the Start bar. */
    private fun note(text: String) = Snackbar.show(screen.root, Snackbar(this, text), dp(84))

    // ---------------------------------------------------------------- the mic

    private fun device(): AudioDeviceInfo? {
        val list = AudioInputs.list(am)
        return inputKey?.let { k -> list.firstOrNull { AudioInputs.key(it) == k } } ?: list.firstOrNull { AudioInputs.isUsb(it) } ?: list.firstOrNull()
    }

    private fun readMic() {
        val d = device()
        micName = d?.let { app.roomeq.android.ui.SettingsText.micName(it) } ?: "No input found"
        val cal = d?.let { dev -> getSharedPreferences("cal", MODE_PRIVATE).getString("text.${AudioInputs.key(dev)}", null) }?.let { runCatching { MicCal.parse(it) }.getOrNull() }
        sens = cal?.sensFactorDb
        micId = micIdOf(cal, d)
        stored = micId?.let { AppState.splCalibrations.get(it) }
    }

    // ---------------------------------------------------------------- the screen

    private fun nb(v: Double) = "%.1f".format(java.util.Locale.US, v)

    private fun para(text: String, top: Int = 0) = Kit.text(this, text, Tokens.Type.BODY, screen.s.ink)
        .also { it.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) } }

    internal fun render() {
        screen.clear()
        val s = screen.s
        // what it does, in one short paragraph (dB SPL is an estimate; this is the optional way to set it against a real reading)
        screen.add(Kit.text(this, "Optional. dB SPL is an estimate from the mic file's Sens Factor. With an SPL meter you can set it against a real reading.", Tokens.Type.VALUE, s.muted).apply { tag = "spl-intro" }, 4)
        if (micDenied) screen.add(MicPermission.card(this) { micDenied = false; render(); requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) }, 12)
        else if (!preview && micId == null) screen.add(AttentionCard(this, "No microphone found", "No microphone input was found. Plug in the mic.").apply { tag = "no-mic" }, 12)

        screen.label("Current setting")
        val est = SplScale.estimate(sens)
        val cur = stored
        screen.add(FactGrid(this, listOf(
            "Microphone" to micName,
            "Mic ID" to (micId?.removePrefix("input:") ?: "none"),
            "Sens Factor" to (sens?.let { "${"%.3f".format(java.util.Locale.US, it)}${Fmt.NB}dB" } ?: "none in the file"),
            "dB SPL now" to (if (cur != null) "Calibrated ${SplScale.dateText(cur.atMs)}: dBFS + ${nb(cur.offsetDb)}${Fmt.NB}dB" else if (est != null) "Estimate: dBFS + ${nb(est.offsetDb)}${Fmt.NB}dB" else "Not shown (no Sens Factor)"),
        )).apply { tag = "spl-facts" })
        if (cur != null) {
            screen.caption("Meter read ${nb(cur.readingDb)}${Fmt.NB}dB when the mic recorded ${nb(cur.measuredDbfs)}${Fmt.NB}dBFS.", 10, "spl-stored")
            val clear = KitButton(this, "Clear the calibration", KitButton.Kind.DESTRUCTIVE, small = true).apply { tag = "clear-spl-cal"; setOnClickListener { askClear() } }
            screen.add(ownWidth(clear), 4)
        }

        screen.label("What you need")
        val need = KitCard(this).apply { tag = "spl-need" }
        need.addView(para("An SPL meter (or a phone meter app you trust). Set it to C or Z weighting and Slow."))
        need.addView(para("Put the meter right next to the mic, at the main spot, pointing at the speaker.", 8))
        need.addView(para("The phone plays pink noise from 100\u00A0Hz to 5\u00A0kHz on $speaker for about 15\u00A0seconds, at the volume the speaker has now. It is a steady, loud hiss. It plays only after you press Start.", 8))
        screen.add(need)

        screen.label("Speaker")
        screen.add(FactGrid(this, listOf("Speaker" to speaker, "Volume now" to volumeText)).apply { tag = "spl-speaker" })
        screen.add(ListGroup(this).add(switchRow(this, "The speaker is at the volume I want to calibrate at, and I am ready for the noise.", checked = confirmed) { on -> confirmed = on; syncStart() }
            .also { it.tag = "confirm-spl-cal" }), 14)

        val bar = BottomActionBar(this)
        startButton = bar.primary("Start") { start() }.also { it.tag = "start-spl-cal" }
        screen.setBar(bar)
        syncStart()
    }

    /** Start is on only when the box is ticked, nothing is running and the speaker's volume and the mic are known. */
    private fun syncStart() { startButton?.isEnabled = confirmed && !running && (preview || (volumeValue != null && micId != null)) }

    private fun askClear() {
        // clearing throws a stored calibration away: red, not filled, next to a quiet Keep it (no button is the filled default)
        dialog = ui.roleDialog("Clear the calibration?", listOf(ui.dialogText("dB SPL goes back to the estimate from the Sens Factor (or is hidden if the file has none). Sessions already saved keep the numbers they were made with.")),
            listOf(DialogButton("Keep it", DialogRole.CANCEL), DialogButton("Clear", DialogRole.DESTRUCTIVE) {
                micId?.let { AppState.splCalibrations.clear(it) }; stored = null; log.add("Meter calibration cleared for $micId"); render(); note("The calibration was cleared.")
            }))
    }

    // ---------------------------------------------------------------- the run

    private fun start() {
        if (running) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            note("Allow the microphone, then press Start again."); return
        }
        val vol = volumeValue ?: run { note("Music Assistant did not report the speaker's volume, so it cannot be confirmed."); return }
        running = true
        syncStart()
        runningDialog = ui.runningDialog("Calibrating", "Playing the noise on $speaker and listening for about 15 seconds. Keep the room quiet and the mic and meter still.") { flow?.cancel() }
        exec.execute {
            try {
                val dev = device()
                if (!input.isOpen && !input.open(dev)) throw IllegalStateException(input.error ?: "The microphone could not be opened.")
                val f = MeterCalFlow(input, MaStimulusPlayer(AppState.connection, playerId, AppState.stimulusHost::ownBaseUrl), AppState.stimulusHost, SystemClock, VolumeReader.of(AppState.connection, playerId), progress = { log.add(it) })
                flow = f
                val m = f.run(MeterCalRequest(playerId, speaker, vol, AppState.lastStimulusRate))
                ui.main.post { ended(); askReading(m) }
            } catch (e: MeterCalCancelled) {
                ui.main.post { ended(); showStopped() }
            } catch (e: Exception) {
                log.error("Meter calibration", e)
                val say = PlainError.say(e)
                ui.main.post { ended(); showFailed(say.plain, say.details) }
            }
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        micDenied = res.firstOrNull() != PackageManager.PERMISSION_GRANTED
        render()
        if (!micDenied) note("The microphone is allowed. Press Start when you are ready.")
    }

    private fun ended() { running = false; confirmed = false; runningDialog?.dismiss(); runningDialog = null; input.close(); render() }

    /** The noise has stopped: ask for the number on the meter. Save is the filled button; Discard stores nothing. */
    internal fun askReading(m: MeterCalMeasurement, error: String? = null) {
        val field = EditText(this).apply {
            hint = "Meter reading (dB)"; inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            textSize = 18f; setTextColor(ui.pal.text); setHintTextColor(ui.pal.text2); minHeight = dp(48); isSingleLine = true; tag = "meter-reading"
        }
        val parts = listOf(
            ui.dialogText("The noise has stopped. The mic recorded ${Fmt.dbfsU(m.dbfs)} (steady within ${Fmt.dbU(m.spreadDb)})."),
            ui.dialogText("Type the number the meter showed while it played (C- or Z-weighted, Slow). If it moved, use the middle of its range.", ui.pal.text2, top = 8),
            field.also { (it.layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(8) },
        ) + listOfNotNull(error?.let { ui.dialogText(it, ui.pal.errFg, top = 8) })
        dialog = ui.roleDialog("Meter reading", parts, listOf(
            DialogButton("Discard", DialogRole.CANCEL) { showDiscarded() },
            DialogButton("Save", DialogRole.EXPECTED) {
                val v = field.text.toString().trim().toDoubleOrNull()
                if (v == null) askReading(m, "That is not a number.") else save(m, v)
            }))
    }

    private fun save(m: MeterCalMeasurement, reading: Double) {
        val id = micId ?: run { showFailed("No microphone id: nothing was stored."); return }
        val c = try { SplCalibration.of(id, reading, m.dbfs, System.currentTimeMillis()) } catch (e: IllegalArgumentException) { askReading(m, e.message); return }
        AppState.splCalibrations.put(c); stored = c
        log.add("Meter calibration stored for $id: meter ${"%.1f".format(java.util.Locale.US, reading)} dB, mic ${"%.1f".format(java.util.Locale.US, m.dbfs)} dBFS, offset ${"%.1f".format(java.util.Locale.US, c.offsetDb)} dB")
        render()
        dialog = ui.roleDialog("Calibration finished", listOf(
            ui.dialogText("dB SPL is now calibrated: the mic level plus ${"%.1f".format(java.util.Locale.US, c.offsetDb)}\u00A0dB (meter ${"%.1f".format(java.util.Locale.US, reading)}\u00A0dB, mic ${"%.1f".format(java.util.Locale.US, m.dbfs)}\u00A0dBFS)."),
            ui.dialogText("New sessions show \"dB SPL (calibrated ${SplScale.dateText(c.atMs)})\". It holds while the mic gain stays as it is.", ui.pal.text2, top = 8),
        ), listOf(DialogButton("Calibrate again", DialogRole.ALTERNATIVE) { note("Tick the box and press Start to calibrate again.") }, DialogButton("Done", DialogRole.EXPECTED)))
    }

    private fun showStopped() {
        dialog = ui.roleDialog("Calibration stopped", listOf(ui.dialogText("You stopped it before it finished. Nothing was stored and the speaker is silent.")), listOf(
            DialogButton("Try again", DialogRole.ALTERNATIVE) { confirmed = false; render(); note("Tick the box and press Start to try again.") },
            DialogButton("Close", DialogRole.EXPECTED)))
    }

    /** [why] is plain words; [details] (the raw exception text, optional) sits under "Details". */
    private fun showFailed(why: String, details: String? = null) {
        dialog = ui.roleDialog("Calibration failed", listOf(ui.dialogText(why + "\n\nNothing was stored and the speaker is silent.")), listOf(
            DialogButton("Try again", DialogRole.ALTERNATIVE) { note("Tick the box and press Start to try again.") },
            DialogButton("Close", DialogRole.EXPECTED)), details = details)
    }

    private fun showDiscarded() {
        dialog = ui.roleDialog("Nothing stored", listOf(ui.dialogText("You discarded the reading. dB SPL stays as it was.")), listOf(DialogButton("Done", DialogRole.EXPECTED)))
    }

    // ---------------------------------------------------------------- screenshot tests

    internal fun previewState(mic: String, id: String?, sensFactor: Double?, calibration: SplCalibration?, volume: String) {
        micName = mic; micId = id; sens = sensFactor; stored = calibration; volumeText = volume; render()
    }

    /** Screenshot test: the "I am ready for the noise" switch on or off. */
    internal fun previewConfirm(on: Boolean) { confirmed = on; render() }

    /** Screenshot test: the screen as it is after the microphone permission was refused. */
    internal fun previewPermissionDenied() { micDenied = true; render() }

    companion object {
        const val EXTRA_PLAYER = "player_id"; const val EXTRA_NAME = "name"; const val EXTRA_INPUT_KEY = "input_key"

        fun intent(ctx: Context, playerId: String, speaker: String, inputKey: String?): Intent =
            Intent(ctx, MeterCalActivity::class.java).putExtra(EXTRA_PLAYER, playerId).putExtra(EXTRA_NAME, speaker).also { i -> inputKey?.let { i.putExtra(EXTRA_INPUT_KEY, it) } }

        /** The id a calibration and the gain history are kept under: the calibration file's serial number, else the input's own key. Null: no input. */
        fun micIdOf(cal: MicCal?, d: AudioDeviceInfo?): String? = micIdOfKey(cal, d?.let { AudioInputs.key(it) })

        /** [micIdOf] for an input known only by its key (Settings lists the inputs by key). */
        fun micIdOfKey(cal: MicCal?, key: String?): String? = cal?.serial ?: key?.let { "input:$it" }
    }
}
