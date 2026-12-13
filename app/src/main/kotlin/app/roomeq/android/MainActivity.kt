package app.roomeq.android

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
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
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.capture.CalFile
import app.roomeq.android.capture.MicCapture
import app.roomeq.android.capture.Rta
import app.roomeq.android.capture.RtaView
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.KvList
import app.roomeq.android.ui.Tone
import app.roomeq.android.ui.Ui

/** v0.1.0 "mic check": pick input, capture, live meter + RTA, load mic cal file, copy diagnostics. */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var am: AudioManager
    private var devices: List<AudioDeviceInfo> = emptyList()
    private var selected: AudioDeviceInfo? = null
    private lateinit var spinner: Spinner
    private lateinit var screen: Ui
    private lateinit var captureKv: KvList
    private lateinit var meter: KvList
    private lateinit var calKv: KvList
    private lateinit var rtaView: RtaView
    private lateinit var startBtn: Button
    private var capture: MicCapture? = null
    private var rta: Rta? = null
    private val rtaLock = Any()
    private var rollBuf = FloatArray(0)
    private var rollFill = 0
    private var cal: CalFile? = null
    private var calName: String? = null
    private val prefs by lazy { getSharedPreferences("cal", MODE_PRIVATE) }

    private val ticker = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 150) }
    }

    private val devCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = reloadDevices()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = reloadDevices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        screen = Ui(this)
        screen.title("Mic check", "Nothing plays sound here. Plug in the mic, pick it and press Start. The calibration file you load here is used by measurements too.")
        screen.section("Microphone")
        spinner = screen.spinner("Input", emptyList())
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                selected = devices.getOrNull(pos); loadCalFor(selected)
                if (capture?.isRunning == true) stopCapture()
            }
            override fun onNothingSelected(p: AdapterView<*>?) { selected = null }
        }
        startBtn = screen.btn("Start", primary = true) { toggle() }
        screen.section("Level")
        meter = screen.kv()
        rtaView = screen.add(RtaView(this))
        screen.section("Calibration")
        calKv = screen.kv()
        screen.btn("Load calibration file") { pickCal() }
        screen.collapsible("Details", "Capture format and a button to copy diagnostics")
        captureKv = screen.kv()
        screen.btn("Copy diagnostics (to share when reporting a problem)") { copyDiagnostics() }
        screen.show()
        if (!intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)) reloadDevices() else showCal()
    }

    private val preview get() = intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)
    override fun onStart() { super.onStart(); if (!preview) { am.registerAudioDeviceCallback(devCb, ui); ui.post(ticker) } }
    override fun onStop() { if (!preview) { ui.removeCallbacks(ticker); am.unregisterAudioDeviceCallback(devCb); stopCapture() }; super.onStop() }

    private fun reloadDevices() {
        val prevKey = selected?.let { AudioInputs.key(it) }
        devices = AudioInputs.list(am)
        with(screen) { spinner.setItems(devices.map { AudioInputs.label(it) }) }
        val idx = devices.indexOfFirst { AudioInputs.key(it) == prevKey }.takeIf { it >= 0 } ?: 0
        if (devices.isNotEmpty()) spinner.setSelection(idx)
        selected = devices.getOrNull(idx)
        loadCalFor(selected)
    }

    private fun toggle() {
        if (capture?.isRunning == true) { stopCapture(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        startCapture()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCapture()
        else Toast.makeText(this, "The microphone permission is needed to measure. Allow it in the phone's app settings.", Toast.LENGTH_LONG).show()
    }

    private fun startCapture() {
        val c = MicCapture(this) { buf, n -> feedRta(buf, n) }
        capture = c
        val ok = c.start(selected)
        val i = c.info
        if (ok && i != null) {
            synchronized(rtaLock) {
                rta = Rta(i.deliveredRate).also { rtaView.centers = it.centers }
                rollBuf = FloatArray(rta!!.size); rollFill = 0
            }
            startBtn.text = "Stop"
        }
        refresh()
    }

    private fun stopCapture() { capture?.stop(); startBtn.text = "Start"; refresh() }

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
        startBtn.text = if (c?.isRunning == true) "Stop" else "Start"   // Start becomes Stop while capturing
        if (c == null || i == null) { screen.status("Not capturing. Press Start."); meter.set(emptyList()); captureKv.set(listOf("Capture" to "Not started")); return }
        if (c.error != null) screen.status("The microphone could not be captured. Press Start to try again; the raw error is in the Capture list below.", Tone.ERROR) else screen.status(if (c.isRunning) "Capturing from ${i.routed}." else "Stopped.")
        captureKv.set(listOf("Source granted" to "${i.requestedSource}", "Format" to "${Fmt.hzU(i.deliveredRate.toDouble())} mono ${i.encoding}", "Routed to" to "${i.routed}", "Effects" to "${i.effects}", "Device format" to "${i.deviceFormat}") + listOfNotNull(c.error?.let { "Error details" to it }))
        if (!c.isRunning) return
        val pkDb = if (c.peak > 0) 20 * Math.log10(c.peak) else -200.0
        val rng = c.rmsRangeLast(10)
        synchronized(rtaLock) { showMeter(c.rmsDb, pkDb, c.clips, rng, rta?.levelsDb(cal), rta?.centers) }
    }

    /** The level card (also used by the screenshot test with fake levels). */
    internal fun showMeter(rmsDb: Double, peakDb: Double, clips: Long, range: Pair<Double, Double>?, levels: DoubleArray?, centers: DoubleArray?) {
        meter.set(listOf(
            "RMS level" to Fmt.dbfsU(rmsDb),
            "Peak level" to Fmt.dbfsU(peakDb),
            "Clipped samples" to clips.toString(),
            "RMS range, last ${Fmt.withUnit("10", "s")}" to (range?.let { "${Fmt.dbfsU(it.first)} to ${Fmt.dbfsU(it.second)} (spread ${Fmt.dbU(it.second - it.first)})" } ?: "-"),
        ))
        if (centers != null) rtaView.centers = centers
        if (levels != null) rtaView.levels = levels
        rtaView.invalidate()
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
        calKv.set(cal?.let { listOf("File" to app.roomeq.android.engine.CalNames.shown(calName, it.header), "Calibration points" to it.points.toString(), "Calibration range" to Fmt.hzRange(it.minHz, it.maxHz), "Use" to "Subtracted from the spectrum") }
            ?: listOf("File" to "None for this input"))
    }

    /** Screenshot test: the screen as it is while capturing (button reads Stop, banner names the input). */
    internal fun previewCapturing(routed: String) { startBtn.text = "Stop"; screen.status("Capturing from $routed.") }

    /** Screenshot test: a calibration file as if loaded. */
    internal fun previewCal(text: String, name: String) {
        cal = CalFile.parse(text); calName = name; showCal()
        spinner.onItemSelectedListener = null
        with(screen) { spinner.setItems(listOf("Dayton UMM-6 (USB)")) }
    }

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
        sb.append("Heap dump from a crash: ${HeapEvidence.dumpFile(this).takeIf { it.isFile }?.let { "${it.length() / 1_048_576}\u00A0MB (Save heap dump on the start screen)" } ?: "none"}\n")
        HeapEvidence.highReport(this)?.let { sb.append("Last time the heap passed 80\u00A0%:\n").append(it).append('\n') }
        sb.append("Calibration: ${cal?.let { "${app.roomeq.android.engine.CalNames.shown(calName, it.header)} - ${it.summary()}" } ?: "none"}\n")
        return sb.toString()
    }

    private fun copyDiagnostics() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Room EQ diagnostics", diagnostics()))
        Toast.makeText(this, "Diagnostics copied.", Toast.LENGTH_LONG).show()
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
