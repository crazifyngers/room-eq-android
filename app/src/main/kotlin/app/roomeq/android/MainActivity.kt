package app.roomeq.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.capture.CalFile
import app.roomeq.android.capture.MicCapture
import app.roomeq.android.capture.Rta
import app.roomeq.android.capture.RtaView
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.MicPermission
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.kit.AppScreen
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.BottomActionBar
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.ChainList
import app.roomeq.android.ui.kit.FactGrid
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.LeadState
import app.roomeq.android.ui.kit.LevelMeter
import app.roomeq.android.ui.kit.ListGroup
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.Snackbar
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow

/**
 * The "mic check" (Settings, Microphones, Mic check and live meter): pick the input, capture, a live level meter and the RTA, load a mic
 * calibration file, copy the input details. Nothing plays sound here. Built from the redesign kit ([AppScreen]); the bottom bar is the
 * filled Start, which reads Stop (an outline: stopping is not a loss) while capturing.
 */
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var am: AudioManager
    private lateinit var ui: Ui
    private lateinit var screen: AppScreen
    private var devices: List<AudioDeviceInfo> = emptyList()
    /** The names of the inputs offered (parallel to [devices]; a screenshot test sets them without devices). */
    private var labels: List<String> = emptyList()
    private var selected: AudioDeviceInfo? = null
    private var selectedIdx = 0
    private lateinit var inputRow: ValueRow
    private lateinit var calRow: ValueRow
    private lateinit var statusHolder: LinearLayout
    private lateinit var meter: LevelMeter
    private lateinit var factsHolder: LinearLayout
    private lateinit var detailsHolder: LinearLayout
    private lateinit var rtaView: RtaView
    private lateinit var startBtn: KitButton
    private var capture: MicCapture? = null
    private var rta: Rta? = null
    private val rtaLock = Any()
    private var rollBuf = FloatArray(0)
    private var rollFill = 0
    private var cal: CalFile? = null
    private var calName: String? = null
    private val prefs by lazy { getSharedPreferences("cal", MODE_PRIVATE) }
    private var statusKey: String? = null
    private var factsKey: List<Pair<String, String>>? = null
    private var detailsKey: List<Pair<String, String>>? = null
    internal val screenView: AppScreen get() = screen

    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 150) }
    }

    private val devCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = reloadDevices()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = reloadDevices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        ui = Ui(this)
        val s = Tokens.of(this)
        screen = AppScreen(this)
        screen.title("Mic check and live meter")
        screen.onBack("Back to Settings") { finish() }

        screen.add(Kit.text(this, "Nothing plays sound here. Plug in the mic, pick it and press Start. The calibration file you load here is used by measurements too.", Tokens.Type.VALUE, s.muted).apply { tag = "mic-intro" }, 4)

        screen.label("Microphone")
        inputRow = ValueRow(this, "Input", "No input found", Icon.MIC, LeadState.NEUTRAL, Trailing.Picker) { inputSheet() }.also { it.tag = "mic-input" }
        calRow = ValueRow(this, "Calibration file", "None for this input", Icon.FILE, LeadState.NEUTRAL, Trailing.Chevron) { pickCal() }.also { it.tag = "mic-cal" }
        screen.add(ListGroup(this).add(inputRow).add(calRow))

        screen.label("Level")
        statusHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        screen.add(statusHolder)
        meter = LevelMeter(this, "Mic level", "room noise", "clip").apply { tag = "level-meter" }
        factsHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val levelCard = KitCard(this)
        levelCard.addView(meter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        screen.add(levelCard, 8)
        screen.add(factsHolder, 8)

        screen.label("Spectrum")
        rtaView = RtaView(this)
        val rtaCard = KitCard(this)
        rtaCard.addView(rtaView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        screen.add(rtaCard)

        screen.label("Input details")
        detailsHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; tag = "input-details" }
        val detailsRow = ValueRow(this, "Input details", "Capture format, routing and effects", Icon.INFO, LeadState.NEUTRAL, Trailing.Picker) {
            detailsHolder.visibility = if (detailsHolder.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }.also { it.tag = "row-input-details" }
        screen.add(ListGroup(this).add(detailsRow))
        screen.add(detailsHolder, 8)
        screen.add(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(KitButton(this@MainActivity, "Copy diagnostics", KitButton.Kind.OUTLINE, small = true).apply { tag = "copy-diagnostics"; setOnClickListener { copyDiagnostics() } })
        }, 8)
        screen.caption("Copies the input details, the phone and the last crash, to share when reporting a problem.", 2, "copy-diagnostics-note")

        startBtn = KitButton(this, "Start", KitButton.Kind.FILLED).apply { tag = "start-stop"; setOnClickListener { toggle() } }
        val bar = BottomActionBar(this)
        bar.add(startBtn, fill = true)
        screen.setBar(bar)
        screen.show()

        showStatus("Not capturing. Press Start.")
        clearMeter()
        setDetails(listOf("Capture" to "Not started"))
        if (!preview) reloadDevices() else showCal()
    }

    private val preview get() = intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)
    override fun onStart() { super.onStart(); if (!preview) { am.registerAudioDeviceCallback(devCb, handler); handler.post(ticker) } }
    override fun onStop() { if (!preview) { handler.removeCallbacks(ticker); am.unregisterAudioDeviceCallback(devCb); stopCapture() }; super.onStop() }
    override fun onDestroy() { ui.shutdown(); super.onDestroy() }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        if (BottomSheetView.handleBack(screen.root)) return
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** A short note at the bottom of the screen, above the Start bar. */
    private fun note(text: String) = Snackbar.show(screen.root, Snackbar(this, text), dp(84))

    // ---------------------------------------------------------------- the input

    private fun reloadDevices() {
        val prevKey = selected?.let { AudioInputs.key(it) }
        devices = AudioInputs.list(am)
        labels = devices.map { AudioInputs.label(it) }
        val idx = devices.indexOfFirst { AudioInputs.key(it) == prevKey }.takeIf { it >= 0 } ?: 0
        selectedIdx = idx
        selected = devices.getOrNull(idx)
        showInput()
        loadCalFor(selected)
        // the inputs changed (a mic plugged in or out): a running capture stops, as it did when the old input list was reloaded
        if (capture?.isRunning == true) stopCapture()
    }

    private fun showInput() { inputRow.setValue(labels.getOrNull(selectedIdx) ?: "No input found") }

    /** The list of inputs: one option card each; picking one closes the sheet. */
    internal fun inputSheet(): BottomSheetView {
        val sh = BottomSheetView(this, "Input", "The microphone to listen with.")
        val cards = ArrayList<OptionCard>()
        if (labels.isEmpty()) sh.add(Kit.text(this, "No input found. Plug in the mic.", Tokens.Type.BODY, screen.s.muted).apply { tag = "no-input" }, 8)
        labels.forEachIndexed { i, name ->
            val c = OptionCard(this, name, null, i == selectedIdx) {
                selectedIdx = i; selected = devices.getOrNull(i); cards.forEachIndexed { k, o -> o.setPicked(k == i) }
                showInput(); loadCalFor(selected)
                if (capture?.isRunning == true) stopCapture()
                sh.dismiss()
            }
            c.tag = "input-$i"
            cards += c
            sh.add(c, 10)
        }
        sh.bar.button("Cancel", KitButton.Kind.TEXT) { sh.dismiss() }.tag = "close"
        sh.showIn(screen.root)
        return sh
    }

    // ---------------------------------------------------------------- capture

    private fun toggle() {
        if (capture?.isRunning == true) { stopCapture(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        startCapture()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCapture() else showPermissionDenied()
    }

    /** The microphone permission was refused: an amber card with the reason and a way to allow it (the phone's app settings) or try again. */
    private fun showPermissionDenied() {
        setStatusView("denied", MicPermission.card(this) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) })
    }

    private fun startCapture() {
        if (statusKey == "denied") statusKey = null
        val c = MicCapture(this) { buf, n -> feedRta(buf, n) }
        capture = c
        val ok = c.start(selected)
        val i = c.info
        if (ok && i != null) {
            synchronized(rtaLock) {
                rta = Rta(i.deliveredRate).also { rtaView.centers = it.centers }
                rollBuf = FloatArray(rta!!.size); rollFill = 0
            }
            setCapturing(true)
        }
        refresh()
    }

    private fun stopCapture() { capture?.stop(); setCapturing(false); refresh() }

    /** Start is the filled bar button; while capturing it reads Stop as an outline (stopping loses nothing, so it is not red and not filled). */
    private fun setCapturing(on: Boolean) {
        startBtn.text = if (on) "Stop" else "Start"
        val kind = if (on) KitButton.Kind.OUTLINE else KitButton.Kind.FILLED
        if (startBtn.kind != kind) startBtn.setTextKind(kind)
    }

    private fun feedRta(buf: FloatArray, n: Int) {
        synchronized(rtaLock) {
            val r = rta ?: return
            var off = 0
            while (off < n) {
                val take = minOf(n - off, rollBuf.size - rollFill)
                System.arraycopy(buf, off, rollBuf, rollFill, take)
                rollFill += take; off += take
                if (rollFill == rollBuf.size) {
                    r.process(rollBuf)
                    // 50% overlap
                    System.arraycopy(rollBuf, rollBuf.size / 2, rollBuf, 0, rollBuf.size / 2)
                    rollFill = rollBuf.size / 2
                }
            }
        }
    }

    private fun refresh() {
        val c = capture
        val i = c?.info
        setCapturing(c?.isRunning == true)   // Start becomes Stop while capturing
        if (c == null || i == null) {
            if (statusKey != "denied") showStatus("Not capturing. Press Start.")   // the refused-permission card stays until the next try
            clearMeter(); setDetails(listOf("Capture" to "Not started")); return
        }
        if (c.error != null) showCaptureError() else showStatus(if (c.isRunning) "Capturing from ${i.routed}." else "Stopped.")
        setDetails(listOf("Source granted" to "${i.requestedSource}", "Format" to "${Fmt.hzU(i.deliveredRate.toDouble())} mono ${i.encoding}", "Routed to" to "${i.routed}", "Effects" to "${i.effects}", "Device format" to "${i.deviceFormat}") +
            listOfNotNull(c.error?.let { "Error details" to it }))
        if (!c.isRunning) return
        val pkDb = if (c.peak > 0) 20 * Math.log10(c.peak) else -200.0
        val rng = c.rmsRangeLast(10)
        synchronized(rtaLock) { showMeter(c.rmsDb, pkDb, c.clips, rng, rta?.levelsDb(cal), rta?.centers) }
    }

    /** The level meter and its facts (also used by the screenshot test with fake levels). */
    internal fun showMeter(rmsDb: Double, peakDb: Double, clips: Long, range: Pair<Double, Double>?, levels: DoubleArray?, centers: DoubleArray?) {
        // the track spans -80 to 0 dBFS; any clipped sample fills it (and turns it red)
        val frac = ((peakDb + 80.0) / 80.0).coerceIn(0.0, 1.0).toFloat()
        meter.set(if (clips > 0) 1f else frac, CLIP_AT, "peak ${Fmt.dbfsU(peakDb)}")
        setFacts(listOf(
            "RMS level" to Fmt.dbfsU(rmsDb),
            "Peak level" to Fmt.dbfsU(peakDb),
            "Clipped samples" to clips.toString(),
            "RMS range, last ${Fmt.withUnit("10", "s")}" to (range?.let { "${Fmt.dbfsU(it.first)} to ${Fmt.dbfsU(it.second)} (spread ${Fmt.dbU(it.second - it.first)})" } ?: "-"),
        ))
        if (centers != null) rtaView.centers = centers
        if (levels != null) rtaView.levels = levels
        rtaView.invalidate()
    }

    private fun clearMeter() { meter.set(0f, CLIP_AT, "not capturing"); setFacts(null) }

    private fun setFacts(facts: List<Pair<String, String>>?) {
        if (facts == factsKey) return
        factsKey = facts
        factsHolder.removeAllViews()
        if (facts != null) factsHolder.addView(FactGrid(this, facts).apply { tag = "level-facts" })
    }

    private fun setDetails(list: List<Pair<String, String>>) {
        if (list == detailsKey) return
        detailsKey = list
        detailsHolder.removeAllViews()
        val cl = ChainList(this)
        list.forEach { (k, v) -> cl.line(k, v) }
        detailsHolder.addView(cl)
    }

    // ---------------------------------------------------------------- the line under "Level"

    /** One muted line saying what the capture is doing; the same text again changes nothing (the ticker asks every 150 ms). */
    private fun showStatus(text: String) {
        setStatusView("t:$text", Kit.text(this, text, Tokens.Type.VALUE, screen.s.muted).apply { tag = "mic-status" })
    }

    /** The capture failed: an amber card in plain words; the raw error is in the input details. */
    private fun showCaptureError() {
        setStatusView("error", AttentionCard(this, "The microphone could not be captured", "Press Start to try again. The raw error is under Input details.").apply { tag = "capture-error" })
    }

    private fun setStatusView(key: String, v: View) {
        if (key == statusKey) return
        statusKey = key
        statusHolder.removeAllViews()
        statusHolder.addView(v)
    }

    // ---- calibration file ----
    private fun pickCal() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        }, 2)
    }

    @Deprecated("simple Activity result")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != 2 || res != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val text = try { contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } } catch (e: Exception) { null }
        val parsed = text?.let { CalFile.parse(it) }
        if (parsed == null) { Toast.makeText(this, "Not a calibration file: it needs lines of \"frequency dB\" numbers.", Toast.LENGTH_LONG).show(); return }
        val name = app.roomeq.android.capture.displayNameOf(contentResolver, uri)
        val dev = selected
        if (dev != null) prefs.edit().putString("text." + AudioInputs.key(dev), text).putString("name." + AudioInputs.key(dev), name).apply()
        cal = parsed; calName = name; showCal()
    }

    private fun loadCalFor(d: AudioDeviceInfo?) {
        val t = d?.let { prefs.getString("text." + AudioInputs.key(it), null) }
        cal = t?.let { CalFile.parse(it) }
        calName = d?.let { prefs.getString("name." + AudioInputs.key(it), null) }
        showCal()
    }

    private fun showCal() {
        val c = cal
        if (c == null) { calRow.setValue("None for this input"); return }
        calRow.setValue(app.roomeq.android.engine.CalNames.shown(calName, c.header) + " \u00B7 " + Fmt.hzRange(c.minHz, c.maxHz) + " \u00B7 ${c.points}\u00A0points, subtracted from the spectrum")
    }

    // ---- screenshot tests ----

    /** Screenshot test: the screen as it is while capturing (button reads Stop, the line names the input). */
    internal fun previewCapturing(routed: String) { setCapturing(true); showStatus("Capturing from $routed.") }

    /** Screenshot test: a calibration file as if loaded. */
    internal fun previewCal(text: String, name: String) {
        cal = CalFile.parse(text); calName = name; showCal()
        labels = listOf("Dayton UMM-6 (USB)"); selectedIdx = 0; showInput()
    }

    /** Screenshot test: the screen after the microphone permission was refused. */
    internal fun previewPermissionDenied() { showPermissionDenied() }

    // ---- diagnostics ----
    private fun diagnostics(): String {
        val sb = StringBuilder()
        sb.append("Room EQ ${BuildConfigCompat.version(this)} diagnostics\n")
        sb.append("Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        sb.append("UNPROCESSED supported: ${am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)}\n")
        sb.append("Native output rate property: ${am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)}\n\n")
        sb.append("Input devices (${devices.size}):\n")
        devices.forEach { sb.append(" - ").append(AudioInputs.describe(it)).append('\n') }
        sb.append("\nSelected: ${selected?.let { AudioInputs.label(it) } ?: "none"}\n")
        val c = capture; val i = c?.info
        if (i == null) sb.append("Capture: not started yet\n") else {
            sb.append("Capture source granted: ${i.requestedSource}\n")
            sb.append("Delivered: ${i.deliveredRate} Hz mono ${i.encoding} (requested ${i.requestedRate} Hz)\n")
            sb.append("Routed device: ${i.routed}\nDevice format: ${i.deviceFormat}\nEffects: ${i.effects}\n")
            sb.append("Attempts:\n${i.attempts}")
            if (c.error != null) sb.append("Error: ${c.error}\n")
            if (c.isRunning) {
                val r = c.rmsRangeLast(10)
                sb.append("Now: RMS %.1f dBFS, peak %.1f, clips %d, RMS 10 s range %s\n".format(
                    c.rmsDb, if (c.peak > 0) 20 * Math.log10(c.peak) else -200.0, c.clips,
                    r?.let { "%.1f..%.1f".format(it.first, it.second) } ?: "-"))
                synchronized(rtaLock) {
                    rta?.let { rr ->
                        val lv = rr.levelsDb(cal)
                        sb.append("RTA (dB, cal ${if (cal != null) "applied" else "off"}): " +
                            rr.centers.indices.joinToString(" ") { "%.0f:%.0f".format(rr.centers[it], lv[it]) } + "\n")
                    }
                }
            }
        }
        sb.append("Last crash: ${AppState.crashes(this).last()?.let { "\n" + it } ?: "none recorded"}\n")
        sb.append("Now: ${app.roomeq.android.engine.HeapReport.heapLine()}\n")
        sb.append("Heap dump from a crash: ${HeapEvidence.dumpFile(this).takeIf { it.isFile }?.let { "${it.length() / 1_048_576}\u00A0MB (Save heap dump in Settings, Diagnostics)" } ?: "none"}\n")
        HeapEvidence.highReport(this)?.let { sb.append("Last time the heap passed 80\u00A0%:\n").append(it).append('\n') }
        sb.append("Calibration: ${cal?.let { "${app.roomeq.android.engine.CalNames.shown(calName, it.header)} - ${it.summary()}" } ?: "none"}\n")
        return sb.toString()
    }

    private fun copyDiagnostics() { ui.copy("Diagnostics", diagnostics()) }

    private companion object {
        /** Where the clip marker sits on the level track: -3 dBFS of the -80 to 0 dBFS scale. */
        const val CLIP_AT = 0.9625f
    }
}

/** Reads versionName from the package manager (no BuildConfig needed). */
object BuildConfigCompat {
    fun version(c: Context): String = try { "v" + c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (e: Exception) { "" }

    /** versionCode (the integer Android compares for updates), or null when the package manager does not answer. */
    @Suppress("DEPRECATION")
    fun versionCode(c: Context): Int? = try {
        val i = c.packageManager.getPackageInfo(c.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) i.longVersionCode.toInt() else i.versionCode
    } catch (e: Exception) { null }
}
