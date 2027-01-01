package app.roomeq.android.engine

import java.io.Closeable
import app.roomeq.android.core.analysis.ReferencedSweep
import app.roomeq.android.core.analysis.Stimulus
import app.roomeq.android.core.analysis.SweepStimulus
import app.roomeq.android.core.analysis.TimingReference
import app.roomeq.android.core.io.WavFormat
import app.roomeq.android.core.io.WavIo
import java.io.File
import java.security.MessageDigest

/**
 * The test signals. Their parameters are fixed per [VERSION]: the files Music Assistant plays and the copies the
 * app analyses against must come from the same generator run. Changing any parameter means a new VERSION, new file names
 * and new hosted files (MA caches its ffprobe result per URL for 30 days, so the URL also carries the sha256 prefix).
 */
object StimulusSpec {
    /** v2: the sweep files carry REW-style timing references (see [ReferencedSweep]); the pink noise is still v1. */
    const val VERSION = 2
    /**
     * The rate of the files in the optional hosted folder (made by v0.2.x, 48 kHz mono only) and of the v0.2.x asset. Never used to choose
     * the rate of a measurement: that comes from the speaker ([app.roomeq.android.ma.NativeRate]).
     */
    const val HOSTED_RATE = 48_000
    const val SWEEP_SECONDS = 5.0
    /** Pink file length: default 45 s integration + 3 dropped periods (4.1 s) + start latency, with room for up to 60 s. */
    const val PINK_FILE_SECONDS = 70.0
    /** Pink period at 44.1 and 48 kHz (2^16 samples, about 1.4 s); see [pinkPeriodSamples]. */
    const val PINK_PERIOD = Stimulus.PINK_DEFAULT_PERIOD

    /**
     * Samples in one pink-noise period at [rate]: 2^16 at 44.1/48 kHz, doubled per doubling of the rate, so a period
     * stays about 1.4 s (0.7 Hz line spacing) at every rate. The analyser's FFT needs a power of two (Fft.kt).
     */
    fun pinkPeriodSamples(rate: Int): Int {
        val doublings = Math.round(Math.log(rate.toDouble() / HOSTED_RATE) / Math.log(2.0)).toInt()
        return if (doublings >= 0) PINK_PERIOD shl doublings else PINK_PERIOD shr -doublings
    }

    /** The rate in a file name: 48000 -> "48k", 44100 -> "44k1", 88200 -> "88k2", 22050 -> "22k05". */
    fun rateTag(rate: Int): String {
        val f = rate % 1000
        return if (f == 0) "${rate / 1000}k" else "${rate / 1000}k" + f.toString().padStart(3, '0').trimEnd('0')
    }

    /**
     * What the app plays for a sweep: 0.5 s silence, the 5-20 kHz timing reference (0.7 s), 0.5 s, the v1 sweep signal unchanged
     * (0.5 s silence, 5 s sweep, 1 s silence), 0.5 s, the timing reference again, 0.5 s. 9.9 s, 24-bit PCM. The 48 kHz mono name is the
     * v0.3.0 name.
     */
    fun sweepFile(rate: Int, layout: StimulusLayout = StimulusLayout.MONO) = "roomeq-sweep-${rateTag(rate)}-5s-ref-v2${layout.suffix}.wav"
    /** The same file 6 dB quieter (each PCM24 sample x 10^(-6/20), rounded half-even): sweep 1c of the compression check. */
    fun sweepM6File(rate: Int, layout: StimulusLayout = StimulusLayout.MONO) = "roomeq-sweep-${rateTag(rate)}-5s-ref-m6db-v2${layout.suffix}.wav"
    fun pinkFile(rate: Int, layout: StimulusLayout = StimulusLayout.MONO) = "roomeq-pink-${rateTag(rate)}-p${pinkPeriodSamples(rate)}-70s-v1${layout.suffix}.wav"

    /** The hosted (v0.2.x, 48 kHz mono) names. */
    val SWEEP_FILE = sweepFile(HOSTED_RATE)
    val SWEEP_M6_FILE = sweepM6File(HOSTED_RATE)
    val PINK_FILE = pinkFile(HOSTED_RATE)
    const val SWEEP_M6_GAIN_DB = -6.0
    /** sha256 of [SWEEP_M6_FILE] (1,425,644 bytes), as hosted. */
    const val SWEEP_M6_SHA256 = "3a9e84e0be8bf65af0071ca622b93f38b200a97886b6d53c3a2bb088ae706f94"
    /** v1 sweep files (no timing reference): still generated and hosted, because sessions measured before v0.2.7 name them. */
    const val SWEEP_V1_FILE = "roomeq-sweep-48k-5s-v1.wav"
    const val SWEEP_M6_V1_FILE = "roomeq-sweep-48k-5s-m6db-v1.wav"
    /** sha256 of [SWEEP_M6_V1_FILE] (936,044 bytes), as hosted since v0.2.5. */
    const val SWEEP_M6_V1_SHA256 = "4baff1cf8ce75dfaa82d876803f1a0b6f3dbd29cdf48aecf9f7945801a8bedaf"
    /** Asset shipped in the APK up to v0.2.x: exactly one period of the hosted pink noise (FLOAT32). */
    const val PINK_PERIOD_ASSET = "roomeq-pink-period-v1.wav"
    /**
     * sha256 of the v2 files the hosted folder holds (48 kHz mono, made by this generator on a server; the test compares them
     * sample for sample). The optional hosted fallback is only allowed when the phone made the same files.
     */
    val HOSTED_SHA256 = mapOf(
        SWEEP_FILE to "dea0cd3d105d5495ba8414c059244fd5530c1efe32defb49e6e363dc3d35be62",
        SWEEP_M6_FILE to SWEEP_M6_SHA256,
        PINK_FILE to "f6b6c587f6a4366d3ed2532efe3ea762e715e04898ec47ce7c61d6f09af1934f",
    )

    /** The played sweep at [rate]: deterministic closed form (at 48 kHz exactly the v0.3.0 call). */
    fun sweep(rate: Int): SweepStimulus = Stimulus.logSweep(sampleRate = rate, durationSec = SWEEP_SECONDS)

    /** The played sweep file: [sweep] between two timing references. */
    fun referenced(rate: Int): ReferencedSweep = TimingReference.layout(sweep(rate))

    /** Slow (~2 s on a server at 48 kHz): seeded clip-and-restore synthesis of one period at [rate]. */
    fun pinkPeriod(rate: Int): DoubleArray = Stimulus.periodicPink(sampleRate = rate, period = pinkPeriodSamples(rate))

    /**
     * The sweep as the analysis needs it when the mic records at [captureRate] and the speaker plays the file made at [playRate]:
     * the same continuous signal (same start and end frequency, duration, fades and silences, all set in seconds) sampled at the capture
     * rate. Every length in the layout is a whole number of samples at 44.1, 48, 88.2, 96, 176.4 and 192 kHz, so both layouts line up in
     * time (the 5 ms chirp fades round to the nearest sample). Equal rates give exactly [sweep] (playRate).
     * @throws CaptureRateTooLowException when the mic cannot record the sweep's top frequency.
     */
    fun analysisSweep(playRate: Int, captureRate: Int): SweepStimulus {
        if (playRate == captureRate) return sweep(playRate)
        val top = sweep(playRate).fEndHz
        if (top > captureRate / 2.0) throw CaptureRateTooLowException(playRate, captureRate, top)
        return Stimulus.logSweep(sampleRate = captureRate, durationSec = SWEEP_SECONDS, fEndHz = top)
    }
}

/** The mic's rate cannot hold the test sound's top frequency (for example a 44.1 kHz mic and a 48 kHz sweep up to 24 kHz). */
class CaptureRateTooLowException(val playRate: Int, val captureRate: Int, val topHz: Double) : IllegalStateException(
    "The microphone records at ${app.roomeq.android.ma.NativeRate.khz(captureRate)}, which cannot hold the top of the test sound " +
        "(${app.roomeq.android.core.DisplayFmt.hz(topHz)}, made at ${app.roomeq.android.ma.NativeRate.khz(playRate)} for the speaker). " +
        "Use a microphone that records at ${app.roomeq.android.ma.NativeRate.khz(playRate)} or more, or choose a lower sample rate for the test sounds.",
)

/** Which channels a test sound plays on. Stereo files carry the signal on one side and exact digital silence on the other. */
enum class StimulusLayout(val suffix: String, val channels: Int) {
    MONO("", 1), LEFT("-L", 2), RIGHT("-R", 2);
}

/** The three URLs Music Assistant is given for one measurement window. */
class StimulusUrls(
    private val sweepUrl: String, private val sweepM6Url: String, private val pinkUrl: String,
    /** role ([SWEEP], [SWEEP_M6], [PINK]) -> why it must not be used (reading its URL then throws this message). */
    private val refused: Map<String, String> = emptyMap(),
) {
    val sweep: String get() = refused[SWEEP]?.let { throw IllegalStateException(it) } ?: sweepUrl
    val sweepM6: String get() = refused[SWEEP_M6]?.let { throw IllegalStateException(it) } ?: sweepM6Url
    val pink: String get() = refused[PINK]?.let { throw IllegalStateException(it) } ?: pinkUrl

    companion object { const val SWEEP = "sweep"; const val SWEEP_M6 = "sweep_m6"; const val PINK = "pink" }
}

/**
 * What a measurement tells whoever serves its test sounds, so that the phone's own server listens only while they play. A source
 * that serves nothing itself (the hosted folder, tests) keeps the defaults.
 */
interface SoundServing {
    /**
     * Call right before a test sound's URL is taken; close the result after the speaker was stopped and cleared (also when the play
     * failed or was cancelled). The server does not close while one is open.
     */
    fun beginSound(): Closeable = Closeable {}
    /** For one whole measurement: keeps the app able to serve with the screen locked. The listening socket still opens only for sounds. */
    fun beginMeasurement(): Closeable = Closeable {}
    /**
     * Runs [wait], a wait for the user of unknown length inside a measurement with no sound playing: nothing is held for serving
     * meanwhile (server closed, foreground service let go). The service is back when [wait] returns; the server opens at the next URL.
     */
    fun <T> idle(reason: String, wait: () -> T): T = wait()
    /** A measurement was cancelled or failed: close the server at once (unless another sound is playing). */
    fun abandon(reason: String) {}
    /** The base URL of the app's own running server, the only plain-http address a test sound may have; null when none runs. */
    fun ownBaseUrl(): String? = null
}

/** Runs one whole measurement: see [SoundServing.beginMeasurement]; a cancel or an error closes the server at once. */
fun <T> SoundServing.measuring(block: () -> T): T = beginMeasurement().use { _ ->
    try { block() } catch (e: Throwable) {
        val stopped = e is MeasurementCancelled || e is LevelMatchCancelled || e is MeterCalCancelled
        abandon(if (stopped) "the measurement was stopped" else "the measurement ended with an error: ${e.javaClass.simpleName}")
        throw e
    }
}

/**
 * Where the test-sound URLs come from. The phone's own server (new port and random path every time it opens) or, as an optional
 * fallback, the hosted folder. [urls] may make the files, open the server, and throw with a message for the user (no private
 * address); take a URL right before each play, inside [beginSound], because it changes when the server was closed in between.
 */
interface UrlSource : SoundServing {
    fun urls(rate: Int, layout: StimulusLayout = StimulusLayout.MONO): StimulusUrls
    /** Make the files ready now (called while checking the speaker), so a problem shows before any sound. Opens no server. */
    fun prepare(rate: Int) { urls(rate) }
    /** [prepare] with the files of [layout] as well. */
    fun prepare(rate: Int, layout: StimulusLayout) { urls(rate, layout) }
    /** name -> sha256 of the files that are played; empty until they are made. Never makes anything or starts anything (safe on the UI thread). */
    fun hashes(): Map<String, String> = emptyMap()
    /** The URLs given out last (null before the first), without starting anything. For the export and error texts. */
    fun lastUrls(): StimulusUrls? = null
    /** How every test sound was delivered so far, oldest first (empty when the source cannot tell). */
    fun servedStats(): List<ServeStat> = emptyList()
    /** Deliveries recorded so far, counting also those no longer kept in [servedStats] (it keeps the last 200). */
    fun servedCount(): Int = servedStats().size
}

/** The sweep and its timing layout as the analysis uses them for one capture rate. */
class AnalysisStimulus(val playRate: Int, val captureRate: Int, val sweep: SweepStimulus) {
    val referenced: ReferencedSweep by lazy { TimingReference.layout(sweep) }
}

/**
 * Stimuli as the app uses them: signals for analysis plus the URLs Music Assistant fetches. The test sounds are made at
 * [playRate], the speaker's own rate (set with [useRate] before the first sound of a session); the analysis builds its sweep at the
 * mic's rate from the same generator ([analysis]).
 */
class StimulusSet(
    initialRate: Int,
    private val pinkPeriodFor: (Int) -> DoubleArray,
    private val source: UrlSource,
) : SoundServing by source {
    @Volatile var playRate: Int = initialRate
        private set
    private val sweeps = java.util.concurrent.ConcurrentHashMap<Int, SweepStimulus>()
    private val analyses = java.util.concurrent.ConcurrentHashMap<Long, AnalysisStimulus>()
    private val pinks = java.util.concurrent.ConcurrentHashMap<Int, DoubleArray>()

    /** Changes the rate the test sounds are made at (the engine allows it only before the first capture of a session). */
    fun useRate(rate: Int) { require(rate in 8_000..768_000) { "sample rate $rate Hz is out of range" }; playRate = rate }

    /** The played sweep at [playRate]. */
    val sweep: SweepStimulus get() = sweeps.computeIfAbsent(playRate) { StimulusSpec.sweep(it) }
    /** The played sweep file at [playRate] (timing references around [sweep]). */
    val referenced: ReferencedSweep get() = analysis(playRate).referenced
    /** The sweep and layout for a capture at [captureRate] (equal rates: the played ones). */
    fun analysis(captureRate: Int): AnalysisStimulus {
        val p = playRate
        return analyses.computeIfAbsent(p.toLong() * 1_000_000L + captureRate) {
            AnalysisStimulus(p, captureRate, if (p == captureRate) sweep else StimulusSpec.analysisSweep(p, captureRate))
        }
    }
    /** One period of the pink noise at [playRate] exactly as played (read out of the played file; made on first use, which can take a few seconds). */
    val pinkPeriod: DoubleArray get() = pinks.computeIfAbsent(playRate) { pinkPeriodFor(it) }
    fun urls(layout: StimulusLayout = StimulusLayout.MONO): StimulusUrls = source.urls(playRate, layout)
    val sweepUrl: String get() = urls().sweep
    val pinkUrl: String get() = urls().pink
    /** The -6 dB sweep for the compression check. */
    val sweepM6Url: String get() = urls().sweepM6
    fun prepare() = source.prepare(playRate)
    fun prepare(layout: StimulusLayout) = source.prepare(playRate, layout)
    /** How many test-sound deliveries the source has recorded, and the ones after the first [n]. */
    fun servedCount(): Int = source.servedCount()
    fun servedSince(n: Int): List<ServeStat> {
        val all = source.servedStats()
        val new = (source.servedCount() - n).coerceIn(0, all.size)
        return all.takeLast(new)
    }
    fun hashes(): Map<String, String> = source.hashes()
    /** The signals held for the analysis, for the heap report (sweep signals and the pink periods; counts, not exact bytes). */
    fun memoryText(): String {
        val sweepDoubles = sweeps.values.sumOf { it.signal.size.toLong() } + analyses.values.sumOf { if (it.playRate != it.captureRate) it.sweep.signal.size.toLong() else 0L }
        val pinkDoubles = pinks.values.sumOf { it.size.toLong() }
        return "${sweeps.size} played sweeps, ${analyses.size} analysis layouts, ${pinks.size} pink periods: about ${(sweepDoubles + pinkDoubles) * 8 / 1_048_576}\u00A0MB of signal (inverse filters not counted)"
    }
    /** The links given out last, without starting the server; null when none yet. A link that must not be used reads as null. */
    fun lastSweepUrl(): String? = source.lastUrls()?.let { runCatching { it.sweep }.getOrNull() }
    fun lastSweepM6Url(): String? = source.lastUrls()?.let { runCatching { it.sweepM6 }.getOrNull() }
    fun lastPinkUrl(): String? = source.lastUrls()?.let { runCatching { it.pink }.getOrNull() }
    val sampleRate: Int get() = playRate
    val pinkFileSeconds: Double get() = StimulusSpec.PINK_FILE_SECONDS

    companion object {
        /**
         * Hosted folder [baseUrl] (must be https; 48 kHz mono files of v0.2.x). [sweepSha]/[pinkSha] are the hex sha256 of the hosted
         * files; their first 12 characters go into the query string so MA never reuses a cached probe of an older file at the same path.
         */
        fun of(baseUrl: String, pinkPeriod: DoubleArray, sweepSha: String, pinkSha: String, sweepM6Sha: String = StimulusSpec.SWEEP_M6_SHA256): StimulusSet {
            require(pinkPeriod.size == StimulusSpec.pinkPeriodSamples(StimulusSpec.HOSTED_RATE)) { "pink period has ${pinkPeriod.size} samples, expected ${StimulusSpec.PINK_PERIOD}" }
            return StimulusSet(StimulusSpec.HOSTED_RATE, { pinkPeriod }, hosted(baseUrl, sweepSha, pinkSha, sweepM6Sha))
        }

        fun hosted(baseUrl: String, sweepSha: String, pinkSha: String, sweepM6Sha: String): UrlSource {
            val b = baseUrl.trim().let { if (it.endsWith("/")) it else "$it/" }
            require(b.startsWith("https://")) { "Stimulus base URL must start with https:// (TLS rule)" }
            val u = StimulusUrls(
                b + StimulusSpec.SWEEP_FILE + "?v=" + sweepSha.take(12),
                b + StimulusSpec.SWEEP_M6_FILE + "?v=" + sweepM6Sha.take(12),
                b + StimulusSpec.PINK_FILE + "?v=" + pinkSha.take(12),
            )
            return object : UrlSource {
                private var last: StimulusUrls? = null
                override fun urls(rate: Int, layout: StimulusLayout): StimulusUrls {
                    val why = hostedRefusal(rate, layout)
                    return (if (why == null) u else StimulusUrls("", "", "", listOf(StimulusUrls.SWEEP, StimulusUrls.SWEEP_M6, StimulusUrls.PINK).associateWith { why })).also { last = it }
                }
                override fun lastUrls() = last
            }
        }

        /** Why the hosted folder cannot serve [rate]/[layout] (it holds 48 kHz mono files only); null when it can. */
        fun hostedRefusal(rate: Int, layout: StimulusLayout): String? = when {
            rate != StimulusSpec.HOSTED_RATE -> "The hosted folder only has ${app.roomeq.android.ma.NativeRate.khz(StimulusSpec.HOSTED_RATE)} test sounds and this speaker " +
                "needs ${app.roomeq.android.ma.NativeRate.khz(rate)}. Turn the hosted fallback off in Advanced so the phone makes and serves them."
            layout != StimulusLayout.MONO -> "The hosted folder has no left/right test sounds. Turn the hosted fallback off in Advanced so the phone makes and serves them."
            else -> null
        }
    }
}

/** Generated files and their sha256, written by [main] and copied into the app's assets. */
object StimulusFiles {
    class Generated(val name: String, val bytes: ByteArray) {
        val sha256: String get() = sha256(bytes)
    }

    /** The hosted (v0.2.x) file set at [StimulusSpec.HOSTED_RATE], as written by [main] for the hosted folder. */
    fun generate(): List<Generated> {
        val rate = StimulusSpec.HOSTED_RATE
        val sweep = StimulusSpec.sweep(rate)
        val period = StimulusSpec.pinkPeriod(rate)
        val tiled = Stimulus.tilePeriodic(period, rate, StimulusSpec.PINK_FILE_SECONDS)
        val m6 = Math.pow(10.0, StimulusSpec.SWEEP_M6_GAIN_DB / 20.0)
        val v1 = WavIo.encode(sweep.signal, rate, WavFormat.PCM24)
        val v2 = WavIo.encode(TimingReference.layout(sweep).signal, rate, WavFormat.PCM24)
        return listOf(
            Generated(StimulusSpec.SWEEP_V1_FILE, v1),
            Generated(StimulusSpec.PINK_FILE, WavIo.encode(tiled, rate, WavFormat.PCM24)),
            Generated(StimulusSpec.PINK_PERIOD_ASSET, WavIo.encode(period, rate, WavFormat.FLOAT32)),
            Generated(StimulusSpec.SWEEP_M6_V1_FILE, scalePcm24(v1, m6)),
            Generated(StimulusSpec.SWEEP_FILE, v2),
            Generated(StimulusSpec.SWEEP_M6_FILE, scalePcm24(v2, m6)),
        )
    }

    /**
     * A 2-channel copy of a 44-byte-header mono PCM24 WAV with the signal on [layout]'s side and exact digital silence (zero
     * bytes) on the other. The signal side's bytes are the mono file's bytes, so its samples are bit-identical.
     */
    fun stereo(mono: ByteArray, layout: StimulusLayout): ByteArray {
        require(layout != StimulusLayout.MONO) { "stereo() makes a left or right file" }
        val bb = java.nio.ByteBuffer.wrap(mono).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        require(mono.size >= 44 && String(mono, 0, 4) == "RIFF" && String(mono, 36, 4) == "data" && bb.getShort(22).toInt() == 1 && bb.getShort(34).toInt() == 24) {
            "stereo() needs a 44-byte-header mono 24-bit file"
        }
        val rate = bb.getInt(24)
        val frames = bb.getInt(40) / 3
        val dataLen = frames * 6
        val out = java.nio.ByteBuffer.allocate(44 + dataLen + (dataLen and 1)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()); out.putInt(36 + dataLen + (dataLen and 1)); out.put("WAVE".toByteArray())
        out.put("fmt ".toByteArray()); out.putInt(16); out.putShort(1); out.putShort(2); out.putInt(rate)
        out.putInt(rate * 6); out.putShort(6); out.putShort(24)
        out.put("data".toByteArray()); out.putInt(dataLen)
        val a = out.array()
        val sig = if (layout == StimulusLayout.LEFT) 0 else 3
        for (i in 0 until frames) System.arraycopy(mono, 44 + 3 * i, a, 44 + 6 * i + sig, 3)
        return a
    }

    /**
     * A copy of a 44-byte-header mono PCM24 WAV with every sample multiplied by [gain] and rounded half-even (Python's round(), which
     * made the hosted file: by the stimulus generator). Header unchanged.
     */
    fun scalePcm24(wav: ByteArray, gain: Double): ByteArray {
        val out = wav.copyOf()
        var i = 44
        while (i + 2 < out.size) {
            val v = (wav[i].toInt() and 0xff) or ((wav[i + 1].toInt() and 0xff) shl 8) or (wav[i + 2].toInt() shl 16)
            val o = Math.rint(v * gain).toInt()
            out[i] = o.toByte(); out[i + 1] = (o shr 8).toByte(); out[i + 2] = (o shr 16).toByte()
            i += 3
        }
        return out
    }

    fun manifest(files: List<Generated>, rate: Int? = null): String = buildString {
        append("# Room EQ stimuli v").append(StimulusSpec.VERSION)
        if (rate != null) append(", ").append(rate).append(" Hz")
        append(" (sha256  bytes  name)\n")
        for (f in files) append(f.sha256).append("  ").append(f.bytes.size).append("  ").append(f.name).append('\n')
    }

    /** Parse a manifest written by [manifest]: name -> sha256. */
    fun parseManifest(text: String): Map<String, String> = text.lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .associate { l -> val t = l.trim().split(Regex("\\s+")); t[2] to t[0] }

    fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}

/** Write the stimulus files and `manifest.txt` into args[0] (default `stimuli/`). */
fun main(args: Array<String>) {
    val dir = File(args.firstOrNull() ?: "stimuli").apply { mkdirs() }
    val files = StimulusFiles.generate()
    for (f in files) File(dir, f.name).writeBytes(f.bytes)
    File(dir, "manifest.txt").writeText(StimulusFiles.manifest(files))
    print(StimulusFiles.manifest(files))
}
