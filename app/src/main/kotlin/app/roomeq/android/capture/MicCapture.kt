package app.roomeq.android.capture

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import kotlin.math.abs

/** What the capture actually got. */
class CaptureInfo(
    val requestedSource: String,
    val requestedRate: Int,
    val encoding: String,
    val deliveredRate: Int,
    val routed: String,
    val deviceFormat: String,
    val effects: String,
    val attempts: String,
)

/**
 * Mono AudioRecord on a chosen input. Tries sources UNPROCESSED -> VOICE_PERFORMANCE ->
 * VOICE_RECOGNITION -> MIC, float then 16-bit, 48 kHz first. Disables AGC/NS/AEC if attached.
 * Blocks go to [sink] on the capture thread.
 */
class MicCapture(private val ctx: Context, private val sink: (FloatArray, Int) -> Unit) {
    var info: CaptureInfo? = null; private set
    private var record: AudioRecord? = null
    private val effects = ArrayList<AudioEffect>()
    @Volatile private var running = false
    private var thread: Thread? = null

    @Volatile var clips = 0L; private set
    @Volatile var peak = 0.0; private set
    @Volatile var rmsDb = -200.0; private set
    @Volatile var error: String? = null; private set
    /** v0.3.1: monotonic time (ns) right after the read that produced the block being handed to [sink] (the capture-gap check). */
    @Volatile var lastReadNanos = 0L; private set
    /** v0.3.1: reads that returned an error code since [start] (each one may have lost samples). */
    @Volatile var readErrors = 0; private set
    /** v0.3.1: the capture thread's scheduling: "audio priority, nice -19 (was 0)". */
    @Volatile var threadText: String? = null; private set
    private val peakLock = Any()
    /** Block RMS history (dBFS), ~one entry per block. */
    private val history = ArrayDeque<Pair<Long, Double>>()

    fun rmsRangeLast(seconds: Int): Pair<Double, Double>? = synchronized(peakLock) {
        val now = System.nanoTime()
        while (history.isNotEmpty() && now - history.first().first > seconds * 1_000_000_000L) history.removeFirst()
        if (history.isEmpty()) null else Pair(history.minOf { it.second }, history.maxOf { it.second })
    }

    private fun sources(): List<Pair<Int, String>> {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val list = ArrayList<Pair<Int, String>>()
        if (am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true")
            list.add(MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED")
        list.add(MediaRecorder.AudioSource.VOICE_PERFORMANCE to "VOICE_PERFORMANCE")
        list.add(MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION")
        list.add(MediaRecorder.AudioSource.MIC to "MIC")
        return list
    }

    @SuppressLint("MissingPermission")
    fun start(device: AudioDeviceInfo?): Boolean {
        stop()
        error = null; clips = 0; peak = 0.0; rmsDb = -200.0; readErrors = 0
        synchronized(peakLock) { history.clear() }
        val log = StringBuilder()
        val rates = LinkedHashSet<Int>().apply {
            // the system's native output rate first (the rate the test sounds most likely play at), then what the device reports
            add(android.media.AudioTrack.getNativeOutputSampleRate(android.media.AudioManager.STREAM_MUSIC))
            device?.sampleRates?.sortedDescending()?.forEach { add(it) }
        }
        val encs = listOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)
        for ((src, srcName) in sources()) for (rate in rates) for (enc in encs) {
            val tag = "$srcName/$rate/${AudioInputs.encodingName(enc)}"
            try {
                val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, enc)
                if (minBuf <= 0) { log.append("$tag: unsupported (minBuf $minBuf)\n"); continue }
                val bytes = maxOf(minBuf * 4, 16384 * 4)
                val r = AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(
                        AudioFormat.Builder().setEncoding(enc).setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
                    )
                    .setBufferSizeInBytes(bytes)
                    .build()
                if (r.state != AudioRecord.STATE_INITIALIZED) { log.append("$tag: not initialized\n"); r.release(); continue }
                requestedDevice = device; preferredAccepted = device != null && r.setPreferredDevice(device)
                if (device != null && !preferredAccepted) log.append("$tag: setPreferredDevice refused\n")
                r.startRecording()
                if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    log.append("$tag: did not start\n"); r.release(); continue
                }
                log.append("$tag: OK\n")
                record = r
                finishSetup(r, srcName, rate, enc, log.toString())
                return true
            } catch (e: Exception) {
                log.append("$tag: ${e.javaClass.simpleName} ${e.message}\n")
            }
        }
        error = "No capture configuration worked:\n$log"
        info = CaptureInfo("none", 0, "none", 0, "none", "n/a", "n/a", log.toString())
        return false
    }

    private fun finishSetup(r: AudioRecord, srcName: String, rate: Int, enc: Int, attempts: String) {
        val sb = StringBuilder()
        val sess = r.audioSessionId
        fun check(name: String, avail: Boolean, create: () -> AudioEffect?) {
            if (!avail) { sb.append("$name: not available on this phone; "); return }
            val e = create()
            if (e == null) { sb.append("$name: could not query; "); return }
            val was = e.enabled
            if (was) e.enabled = false
            effects.add(e)
            sb.append("$name: ${if (was) "WAS ON, now disabled" else "off"}; ")
        }
        check("AGC", AutomaticGainControl.isAvailable()) { AutomaticGainControl.create(sess) }
        check("NS", NoiseSuppressor.isAvailable()) { NoiseSuppressor.create(sess) }
        check("AEC", AcousticEchoCanceler.isAvailable()) { AcousticEchoCanceler.create(sess) }

        var devFmt = "n/a (needs Android 10+)"
        if (Build.VERSION.SDK_INT >= 29) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cfg = am.activeRecordingConfigurations.firstOrNull { it.clientAudioSessionId == sess }
            if (cfg != null) {
                val f = cfg.format; val d = cfg.clientFormat
                devFmt = "device side ${f.sampleRate} Hz ${f.channelCount}ch ${AudioInputs.encodingName(f.encoding)}; " +
                    "client side ${d.sampleRate} Hz; source reported ${cfg.clientAudioSource}"
            } else devFmt = "recording configuration not found"
        }
        val routed = r.routedDevice?.let { AudioInputs.label(it) } ?: "unknown"
        val f = r.format
        info = CaptureInfo(
            srcName, rate, AudioInputs.encodingName(f.encoding), f.sampleRate, routed, devFmt, sb.toString(), attempts,
        )
        running = true
        thread = Thread({ loop(r, enc) }, "mic-capture").also { it.start() }
    }

    /**
     * v0.3.1: the capture thread runs at audio priority (THREAD_PRIORITY_URGENT_AUDIO, -19; THREAD_PRIORITY_AUDIO, -16, if that is
     * refused), always above the sweep analysis (normal priority, nice 0) and the fit. Before 0.3.1 it was a plain Thread with no priority
     * set: it inherited the Java priority of the thread that opened the mic (normal), so the kernel saw nice 0, the same as the UI.
     */
    private fun raisePriority() {
        val tid = android.os.Process.myTid()
        val before = try { android.os.Process.getThreadPriority(tid) } catch (_: Exception) { null }
        var got = "audio priority"
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
        catch (_: Exception) {
            got = "audio priority (urgent refused)"
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) } catch (_: Exception) { got = "normal priority (audio refused)" }
        }
        val after = try { android.os.Process.getThreadPriority(tid) } catch (_: Exception) { null }
        threadText = "${Thread.currentThread().name}: $got, nice ${after ?: "?"} (was ${before ?: "?"})"
    }

    private fun loop(r: AudioRecord, enc: Int) {
        raisePriority()
        val n = 4096
        val f = FloatArray(n)
        val s = ShortArray(n)
        try {
            while (running) {
                val got: Int
                if (enc == AudioFormat.ENCODING_PCM_FLOAT) {
                    got = r.read(f, 0, n, AudioRecord.READ_BLOCKING)
                } else {
                    got = r.read(s, 0, n)
                    for (i in 0 until maxOf(got, 0)) f[i] = s[i] / 32768f
                }
                lastReadNanos = System.nanoTime()
                if (got < 0) {
                    // v0.3.1: count every read error (the engine redoes a sweep that had one); a dead recorder ends the loop as before
                    readErrors++
                    error = "read error $got"
                    if (got == AudioRecord.ERROR_DEAD_OBJECT) break
                    Thread.sleep(5)
                    continue
                }
                if (got == 0) continue
                var pk = 0f; var c = 0
                for (i in 0 until got) { val a = abs(f[i]); if (a > pk) pk = a; if (a >= 0.999f) c++ }
                val rmsD = Levels.toDb(Levels.rms(f, got))
                synchronized(peakLock) {
                    history.addLast(System.nanoTime() to rmsD)
                    if (history.size > 2000) history.removeFirst()
                }
                rmsDb = rmsD
                peak = pk.toDouble()
                clips += c
                sink(f, got)
            }
        } catch (e: Exception) { error = "capture thread: ${e.message}" }
    }

    fun stop() {
        running = false
        thread?.join(500); thread = null
        effects.forEach { try { it.release() } catch (_: Exception) {} }
        effects.clear()
        record?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        record = null
    }

    val isRunning get() = running

    /** The input the system routes this recording from right now (null: not recording, or the phone does not say). */
    val routedDevice: AudioDeviceInfo? get() = record?.routedDevice

    /** The input that was asked for, and whether the system accepted it as the preferred one. */
    @Volatile var requestedDevice: AudioDeviceInfo? = null; private set
    @Volatile var preferredAccepted: Boolean = false; private set
}
