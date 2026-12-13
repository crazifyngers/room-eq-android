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
import android.view.WindowManager
import android.widget.CheckBox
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
import app.roomeq.android.ui.KvList
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.Tone
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * v0.3.7 optional meter calibration ("Calibrate dB SPL"): the phone plays its band-limited pink noise on the chosen speaker at the volume
 * the user confirmed, records it with the mic, and the user types what an SPL meter read (C- or Z-weighted, slow). The offset (reading minus
 * the dBFS the mic recorded) is stored for that mic and replaces the estimate from the Sens Factor. The noise plays only after the Start
 * button is pressed. Every ending is a dialog that says finished, failed or stopped, with the next step as a button.
 */
class MeterCalActivity : Activity() {
    private lateinit var ui: Ui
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

    // what the screen shows (read from the phone and the speaker when it opens; the screenshot test sets them)
    private var volumeText = "reading\u2026"
    private var volumeValue: Double? = null
    private var micName = "No input found"
    private var micId: String? = null
    private var sens: Double? = null
    private var stored: SplCalibration? = null
    private var confirm: CheckBox? = null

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
        ui.show()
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

    // ---------------------------------------------------------------- the mic

    private fun device(): AudioDeviceInfo? {
        val list = AudioInputs.list(am)
        return inputKey?.let { k -> list.firstOrNull { AudioInputs.key(it) == k } } ?: list.firstOrNull { AudioInputs.isUsb(it) } ?: list.firstOrNull()
    }

    private fun readMic() {
        val d = device()
        micName = d?.let { AudioInputs.label(it) } ?: "No input found"
        val cal = d?.let { dev -> getSharedPreferences("cal", MODE_PRIVATE).getString("text.${AudioInputs.key(dev)}", null) }?.let { runCatching { MicCal.parse(it) }.getOrNull() }
        sens = cal?.sensFactorDb
        micId = micIdOf(cal, d)
        stored = micId?.let { AppState.splCalibrations.get(it) }
    }

    // ---------------------------------------------------------------- the screen

    internal fun render() {
        ui.reset()
        ui.title("Calibrate dB SPL", "Optional. Without it, dB SPL is an estimate from the mic file's Sens Factor. With an SPL meter you can set it against a real reading.")
        ui.section("Current setting")
        val est = SplScale.estimate(sens)
        val cur = stored
        val kv = ui.kv()
        kv.set(listOf(
            "Microphone" to micName,
            "Mic ID" to (micId?.removePrefix("input:") ?: "none"),
            "Sens Factor" to (sens?.let { "${"%.3f".format(java.util.Locale.US, it)}${Fmt.NB}dB" } ?: "none in the file"),
            "dB SPL now" to (if (cur != null) "Calibrated ${SplScale.dateText(cur.atMs)}: dBFS + ${"%.1f".format(java.util.Locale.US, cur.offsetDb)}${Fmt.NB}dB" else if (est != null) "Estimate: dBFS + ${"%.1f".format(java.util.Locale.US, est.offsetDb)}${Fmt.NB}dB" else "Not shown (no Sens Factor)"),
        ))
        if (cur != null) {
            ui.caption("Meter read ${"%.1f".format(java.util.Locale.US, cur.readingDb)}${Fmt.NB}dB when the mic recorded ${"%.1f".format(java.util.Locale.US, cur.measuredDbfs)}${Fmt.NB}dBFS.")
            ui.btn("Clear the calibration") { askClear() }.tag = "clear-spl-cal"
        }
        ui.section("What you need")
        ui.body("An SPL meter (or a phone meter app you trust). Set it to C or Z weighting and Slow.")
        ui.body("Put the meter right next to the mic, at the listening spot, pointing at the speaker.")
        ui.body("The phone plays pink noise from 100\u00A0Hz to 5\u00A0kHz on $speaker for about 15\u00A0seconds, at the volume the speaker has now. It is a steady, loud hiss. It plays only after you press Start.")
        ui.section("Speaker")
        ui.kv().set(listOf("Speaker" to speaker, "Volume now" to volumeText))
        val box = ui.check("The speaker is at the volume I want to calibrate at, and I am ready for the noise.", false)
        confirm = box
        val start = ui.btn("Start", primary = true) { start() }
        start.tag = "start-spl-cal"
        fun sync() { start.isEnabled = box.isChecked && !running && (preview || (volumeValue != null && micId != null)) }
        box.setOnCheckedChangeListener { _, _ -> sync() }
        sync()
        if (!preview && micId == null) ui.status("No microphone input was found. Plug in the mic.", Tone.WARN)
    }

    private fun askClear() {
        // clearing throws a stored calibration away: red, not filled, next to a quiet Keep it (no button is the filled default)
        dialog = ui.roleDialog("Clear the calibration?", listOf(ui.dialogText("dB SPL goes back to the estimate from the Sens Factor (or is hidden if the file has none). Sessions already saved keep the numbers they were made with.")),
            listOf(DialogButton("Keep it", DialogRole.CANCEL), DialogButton("Clear", DialogRole.DESTRUCTIVE) {
                micId?.let { AppState.splCalibrations.clear(it) }; stored = null; log.add("Meter calibration cleared for $micId"); render(); ui.status("The calibration was cleared.", Tone.OK)
            }))
    }

    // ---------------------------------------------------------------- the run

    private fun start() {
        if (running) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            ui.status("Allow the microphone, then press Start again.", Tone.WARN); return
        }
        val vol = volumeValue ?: run { ui.status("Music Assistant did not report the speaker's volume, so it cannot be confirmed.", Tone.WARN); return }
        running = true
        runningDialog = ui.runningDialog("Calibrating", "Playing the noise on $speaker and listening for about 15 seconds. Keep the room quiet and the mic and meter still.") { flow?.cancel() }
        exec.execute {
            try {
                val dev = device()
                if (!input.isOpen && !input.open(dev)) throw IllegalStateException(input.error ?: "The microphone could not be opened.")
                val f = MeterCalFlow(input, MaStimulusPlayer(AppState.connection, playerId), AppState.stimulusHost, SystemClock, VolumeReader.of(AppState.connection, playerId), progress = { log.add(it) })
                flow = f
                val m = f.run(MeterCalRequest(playerId, speaker, vol, AppState.lastStimulusRate))
                ui.main.post { ended(); askReading(m) }
            } catch (e: MeterCalCancelled) {
                ui.main.post { ended(); showStopped() }
            } catch (e: Throwable) {
                log.error("Meter calibration", e)
                val say = PlainError.say(e)
                ui.main.post { ended(); showFailed(say.plain, say.details) }
            }
        }
    }

    private fun ended() { running = false; runningDialog?.dismiss(); runningDialog = null; input.close(); render() }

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
        ), listOf(DialogButton("Calibrate again", DialogRole.ALTERNATIVE) { ui.status("Press Start to calibrate again.") }, DialogButton("Done", DialogRole.EXPECTED)))
    }

    private fun showStopped() {
        dialog = ui.roleDialog("Calibration stopped", listOf(ui.dialogText("You stopped it before it finished. Nothing was stored and the speaker is silent.")), listOf(
            DialogButton("Try again", DialogRole.ALTERNATIVE) { confirm?.isChecked = false; ui.status("Tick the box and press Start to try again.") },
            DialogButton("Close", DialogRole.EXPECTED)))
    }

    /** [why] is plain words; [details] (the raw exception text, optional) sits under "Details". */
    private fun showFailed(why: String, details: String? = null) {
        dialog = ui.roleDialog("Calibration failed", listOf(ui.dialogText(why + "\n\nNothing was stored and the speaker is silent.")), listOf(
            DialogButton("Try again", DialogRole.ALTERNATIVE) { ui.status("Tick the box and press Start to try again.") },
            DialogButton("Close", DialogRole.EXPECTED)), details = details)
    }

    private fun showDiscarded() {
        dialog = ui.roleDialog("Nothing stored", listOf(ui.dialogText("You discarded the reading. dB SPL stays as it was.")), listOf(DialogButton("Done", DialogRole.EXPECTED)))
    }

    // ---------------------------------------------------------------- screenshot tests

    internal fun previewState(mic: String, id: String?, sensFactor: Double?, calibration: SplCalibration?, volume: String) {
        micName = mic; micId = id; sens = sensFactor; stored = calibration; volumeText = volume; render()
    }

    companion object {
        const val EXTRA_PLAYER = "player_id"; const val EXTRA_NAME = "name"; const val EXTRA_INPUT_KEY = "input_key"

        fun intent(ctx: Context, playerId: String, speaker: String, inputKey: String?): Intent =
            Intent(ctx, MeterCalActivity::class.java).putExtra(EXTRA_PLAYER, playerId).putExtra(EXTRA_NAME, speaker).also { i -> inputKey?.let { i.putExtra(EXTRA_INPUT_KEY, it) } }

        /** The id a calibration and the gain history are kept under: the calibration file's serial number, else the input's own key. Null: no input. */
        fun micIdOf(cal: MicCal?, d: AudioDeviceInfo?): String? = cal?.serial ?: d?.let { "input:" + AudioInputs.key(it) }
    }
}
