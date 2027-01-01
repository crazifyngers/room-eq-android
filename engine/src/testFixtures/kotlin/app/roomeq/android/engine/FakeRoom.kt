package app.roomeq.android.engine

import app.roomeq.android.core.analysis.RateConverter
import app.roomeq.android.core.analysis.Resample
import app.roomeq.android.core.analysis.Stimulus
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.core.fit.Biquad
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.ma.FakeMaServer
import kotlin.math.pow
import java.util.Random

/**
 * Simulated room + phone mic on a virtual clock. When the engine "plays" a URL, the room renders that stimulus through
 * (a) the player's CURRENT DSP chain as stored in the fake MA server (so raw/refine/apply are exercised for real),
 * (b) a speaker/room response made of biquads, (c) a level, after a latency, plus white noise. [sleep] advances time and
 * delivers the captured samples to the engine's sink, so a 10 s sweep run takes milliseconds.
 */
class FakeRoom(
    private val fake: FakeMaServer,
    private val playerId: String,
    private val stimuli: StimulusSet,
    val gainDb: Double = -25.0,
    val latencySec: Double = 0.35,
    val noiseRmsDbfs: Double = -72.0,
    seed: Long = 1,
    /** The mic's clock against the speaker's (ppm; positive = the mic records more samples for the same sound). */
    var clockPpm: Double = 0.0,
    /** Each play starts up to this much later than [latencySec] (uniform, sub-sample). */
    var latencyJitterSec: Double = 0.0,
    /** The mic's rate; the speaker plays the file at [StimulusSet.playRate], which may differ. */
    captureRate: Int = 48_000,
) : AudioInput, Clock {
    override val sampleRate = captureRate
    private var now = 0L
    private var sink: ((FloatArray, Int) -> Unit)? = null
    private val rnd = Random(seed)
    private var playing: DoubleArray? = null
    private var pos = 0L
    var plays = 0; private set
    val dspAtPlay = mutableListOf<String>()
    val urls = mutableListOf<String>()
    /** A speaker that compresses: at full level (not the -6 dB file) its bass is this much lower (a low shelf at 100 Hz). */
    var compressDb = 0.0
    /** False = the timing references are not heard (a speaker without highs, or a file without them). */
    var refsAudible = true
    /** When set, a 0.12 s burst of noise [transientAboveNoiseDb] over the room noise starts this long after the play command (before the sound). */
    var transientAtSec: Double? = null
    var transientAboveNoiseDb = 12.0
    /** The latency of each play, in samples (sub-sample), for checks. */
    val latencies = mutableListOf<Double>()

    /**
     * A capture fault on play number [onPlay] (1 = the first play), [atSec] after the play command: [dropSamples] samples recorded
     * but never delivered (an overrun), or the blocks of [holdMs] held back and then delivered all at once (late, nothing lost), or
     * [readErrors] read errors reported by the "microphone".
     */
    class Fault(val onPlay: Int, val atSec: Double, val dropSamples: Int = 0, val holdMs: Long = 0, val readErrors: Int = 0, val echoSamples: Int = 0) { var done = false }
    // [Fault.echoSamples] > 0 (on play [Fault.onPlay], atSec ignored): the first timing reference reaches the mic mostly as a
    // reflection that arrives that many samples after a weak direct sound, the second one as a direct sound (nothing is lost)
    val faults = mutableListOf<Fault>()

    /**
     * What the speaker does to play number [onPlay] (0 = every play), [atSec] after the play command and for [forSec]:
     * [Act.PAUSE] goes silent and then plays on from where it was, [Act.QUIET] turns itself down [db] while the file runs on,
     * [Act.SAY] changes nothing in the sound. [report] is the player state Music Assistant shows from [atSec] on (until a finite
     * pause ends).
     */
    enum class Act { PAUSE, QUIET, SAY }
    class Behaviour(val onPlay: Int, val act: Act, val atSec: Double, val forSec: Double = 1e6, val db: Double = 0.0, val report: String? = null)
    val behaviours = mutableListOf<Behaviour>()
    private var reporting: Behaviour? = null

    private fun report(state: String) {
        val p = fake.players[playerId] ?: return
        fake.players[playerId] = kotlinx.serialization.json.JsonObject(p + ("playback_state" to kotlinx.serialization.json.JsonPrimitive(state)))
    }
    private var errorCount = 0
    override val readErrors: Int get() = errorCount
    private val held = ArrayList<FloatArray>()
    private var holdUntil = -1L
    override fun blockTimeNanos(): Long = now * 1_000_000L

    /**
     * Stereo: the side a URL plays ("L" for a -L file, "R" for -R, null for mono). [sideRoom] gives that side its own room (null: [roomBands]),
     * [sideGainDb] its own level; the speaker's chain is applied per side (bands on ALL and on that side's channel, see [chainBands]).
     */
    var sideRoom: ((String) -> List<Band>?)? = null
    var sideGainDb: (String) -> Double = { 0.0 }
    fun sideOf(url: String): String? = when { url.contains("-L.wav") -> "L"; url.contains("-R.wav") -> "R"; else -> null }

    /** Every enabled band of the enabled parametric_eq filters that acts on [side] ("L"/"R"; null = mono: every band). */
    fun chainBands(cfg: kotlinx.serialization.json.JsonObject, side: String?): List<Band> {
        if (side == null) return enabledChainBands(cfg)
        if ((cfg["enabled"] as? kotlinx.serialization.json.JsonPrimitive)?.content != "true") return emptyList()
        return (cfg["filters"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            .filter { (it["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "parametric_eq" && (it["enabled"] as? kotlinx.serialization.json.JsonPrimitive)?.content != "false" }
            .flatMap { f -> AppEq.fromFilter(f)?.let { e -> if (e.stereo) (if (side == "L") e.bands else e.right!!) else e.bands } ?: emptyList() }
            .filter { it.enabled }
    }

    /** Room/speaker response; [position] shifts the modes a little per measuring position. */
    var position = 0
    fun roomBands(): List<Band> {
        val d = position * 0.7
        return listOf(
            Band(BandType.HIGH_PASS, 35.0, 0.0, 0.7071),
            Band(BandType.PEAK, 48.0 + d, 9.0 - d * 0.5, 4.0),
            Band(BandType.PEAK, 115.0 - d, 6.0, 3.0),
            Band(BandType.PEAK, 230.0, -5.0, 2.0),
            Band(BandType.PEAK, 2000.0, -3.0, 1.0),
            Band(BandType.HIGH_SHELF, 8000.0, 2.0, 0.7071),
            Band(BandType.LOW_PASS, 19000.0, 0.0, 0.7071),
        )
    }

    /** What the room + current chain should read (dB) at [f], for checks. */
    fun expectedDb(f: DoubleArray): DoubleArray {
        val chain = enabledChainBands(fake.dsp[playerId]!!)
        val a = EqCurve.sumDb(roomBands() + chain, f, 48_000.0)
        return DoubleArray(f.size) { a[it] + gainDb }
    }

    fun onPlay(url: String) {
        plays++
        val cfg = fake.dsp[playerId]!!
        dspAtPlay += cfg.toString()
        urls += url
        val m6 = url.contains("-m6db-")
        val playRate = stimuli.playRate
        val played = stimuli.referenced.signal.let { sig ->
            if (refsAudible) sig else sig.copyOf().also { a ->
                val l = stimuli.referenced
                for (i in 0 until l.sweepSignalStart) a[i] = 0.0
                for (i in l.ref2Start until a.size) a[i] = 0.0
            }
        }
        val side = sideOf(url)
        val room = side?.let { sideRoom?.invoke(it) } ?: roomBands()
        val chain = chainBands(cfg, side)
        val src0 = when {
            m6 -> played.map { it * 10.0.pow(StimulusSpec.SWEEP_M6_GAIN_DB / 20) }.toDoubleArray()
            url.contains("roomeq-sweep-") -> played
            url.contains("roomeq-pink-") -> Stimulus.tilePeriodic(stimuli.pinkPeriod, playRate, StimulusSpec.PINK_FILE_SECONDS)
            else -> error("unknown stimulus $url")
        }
        val src = if (side == null) src0 else { val sg = 10.0.pow(sideGainDb(side) / 20); DoubleArray(src0.size) { src0[it] * sg } }
        var x = src.copyOf()
        val g = 10.0.pow(gainDb / 20)
        val latF = (latencySec + latencyJitterSec * rnd.nextDouble()) * sampleRate
        latencies += latF
        val lat = latF.toInt()
        // the mic's clock and the sub-sample part of the latency: the sound as the mic samples it
        val r = 1 + clockPpm * 1e-6
        val frac = latF - lat
        if (playRate == sampleRate) {
            for (b in chain + room) x = filter(x, b)
            if (compressDb != 0.0 && !m6) x = filter(x, Band(BandType.LOW_SHELF, 100.0, compressDb, 0.7071))
            if (clockPpm != 0.0 || frac != 0.0) x = Resample.segment(x, -frac / r, 1 / r, (x.size * r).toInt())
        } else {
            // The speaker's DSP runs at the file's rate; the speaker turns it into sound and the mic samples that at its own rate
            // (and clock); the room acts on the sound, so it is applied at the mic's rate
            for (b in chain) x = filter(x, b, playRate)
            val conv = RateConverter(playRate, sampleRate)
            x = conv.segment(x, -frac / r * conv.step, (x.size / conv.step * r).toInt(), stretch = 1 / r)
            for (b in room) x = filter(x, b)
            if (compressDb != 0.0 && !m6) x = filter(x, Band(BandType.LOW_SHELF, 100.0, compressDb, 0.7071))
        }
        playing = DoubleArray(lat + x.size) { if (it < lat) 0.0 else x[it - lat] * g }
        // A room noise (not the test sound) before the sound starts
        transientAtSec?.let { at ->
            val from = (at * sampleRate).toInt(); val a = 10.0.pow((noiseRmsDbfs + transientAboveNoiseDb) / 20)
            for (i in from until minOf(from + (0.12 * sampleRate).toInt(), lat)) playing!![i] += rnd.nextGaussian() * a
        }
        faults.firstOrNull { it.onPlay == plays && it.echoSamples > 0 }?.let { f ->
            val l = stimuli.referenced; val p = playing!!
            val from = lat + l.ref1Start; val to = from + l.reference.size
            val orig = p.copyOfRange(from, to)
            for (i in orig.indices) { p[from + i] = 0.35 * orig[i] }
            for (i in orig.indices) if (from + i + f.echoSamples < p.size) p[from + i + f.echoSamples] += orig[i]
        }
        val does = behaviours.filter { it.onPlay == 0 || it.onPlay == plays }
        for (b in does) {
            val p = playing!!
            val at = minOf(p.size, (b.atSec * sampleRate).toInt())
            when (b.act) {
                Act.QUIET -> { val k = 10.0.pow(-b.db / 20); for (i in at until minOf(p.size.toLong(), at + (b.forSec * sampleRate).toLong()).toInt()) p[i] *= k }
                Act.PAUSE -> playing = if (b.forSec >= 1e6) p.copyOf(at) else {
                    val gap = (b.forSec * sampleRate).toInt()
                    DoubleArray(p.size + gap) { if (it < at) p[it] else if (it < at + gap) 0.0 else p[it - gap] }
                }
                Act.SAY -> {}
            }
        }
        reporting = does.firstOrNull { it.report != null }
        pos = 0
    }

    fun onStop() { playing = null; reporting = null }

    private fun filter(x: DoubleArray, b: Band, rate: Int = sampleRate): DoubleArray {
        val c = Biquad.coefficients(b, rate.toDouble())
        val b0 = c.b0 / c.a0; val b1 = c.b1 / c.a0; val b2 = c.b2 / c.a0; val a1 = c.a1 / c.a0; val a2 = c.a2 / c.a0
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        return DoubleArray(x.size) { i ->
            val y = b0 * x[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x[i]; y2 = y1; y1 = y; y
        }
    }

    /** The virtual time each recording started at. */
    val starts = mutableListOf<Long>()
    override fun start(sink: (FloatArray, Int) -> Unit) { this.sink = sink; starts += now }
    override fun stop() { sink = null }
    /** The wait before a repeat at the end of a spot closes the mic and opens it again. */
    var releases = 0; private set
    var reopens = 0; private set
    var reopenFails: Exception? = null
    override fun release() { releases++ }
    override fun reopen() { reopenFails?.let { throw it }; reopens++ }
    override fun nowMs() = now

    override fun sleep(ms: Long) {
        val n = (ms * sampleRate / 1000).toInt()
        val noise = 10.0.pow(noiseRmsDbfs / 20)
        val buf = FloatArray(n)
        val p = playing
        val startPos = pos
        for (i in 0 until n) {
            var v = rnd.nextGaussian() * noise
            if (p != null && pos < p.size) v += p[pos.toInt()]
            pos++
            buf[i] = v.toFloat()
        }
        now += ms
        reporting?.let { b ->
            val from = (b.atSec * sampleRate).toLong(); val until = from + (b.forSec * sampleRate).toLong()
            if (playing != null && pos >= from) report(if (pos < until) b.report!! else "playing")
        }
        // Capture faults (see [Fault])
        var out = buf
        if (p != null) for (f in faults) if (!f.done && f.onPlay == plays && pos >= (f.atSec * sampleRate).toLong() && startPos < pos) {
            f.done = true
            errorCount += f.readErrors
            if (f.dropSamples > 0) {
                // drop from this block on, across as many blocks as it takes
                var left = f.dropSamples
                val keep = maxOf(0, n - left); left -= n - keep
                out = buf.copyOfRange(n - keep, n)
                if (left > 0) pendingDrop += left
            }
            if (f.holdMs > 0) holdUntil = now + f.holdMs
        }
        if (pendingDrop > 0 && out === buf) {
            val d = minOf(pendingDrop, n); pendingDrop -= d; out = buf.copyOfRange(d, n)
        }
        if (holdUntil >= 0) {
            held += out
            if (now < holdUntil) return
            holdUntil = -1
            for (b in held) sink?.invoke(b, b.size)
            held.clear()
            return
        }
        if (out.isNotEmpty()) sink?.invoke(out, out.size)
    }
    private var pendingDrop = 0
}

/** Real MA client playback (the fake server records the command) plus the simulated room. */
class RoomPlayer(private val real: StimulusPlayer, private val room: FakeRoom) : StimulusPlayer {
    override fun play(url: String) { real.play(url); room.onPlay(url) }
    override fun stopAndClear() { room.onStop(); real.stopAndClear() }
}
