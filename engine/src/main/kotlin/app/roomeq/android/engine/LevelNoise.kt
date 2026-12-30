package app.roomeq.android.engine

import app.roomeq.android.core.analysis.Stimulus
import app.roomeq.android.core.io.WavFormat
import app.roomeq.android.core.io.WavIo
import app.roomeq.android.core.loudness.PinkNoise

/**
 * The band-limited pink noise used to match the loudness of the presets of a set. It is made on the phone by
 * [PinkNoise] (nothing is shipped), at the speaker's own rate ([rate]: the rate the sweeps use, [app.roomeq.android.ma.NativeRate] via
 * [StimulusSet.playRate]), between [loHz] (the speaker's high-pass or low-end roll-off) and [hiHz] (the top of the microphone
 * calibration). One period is tiled to a [fileSeconds] long file (24-bit PCM like the other test sounds) with a 50 ms fade at each end.
 *
 * The file is stored and served like the other test sounds: [fileName] names the parameters, the SHA-256 of the bytes goes in the store's
 * manifest and the served URL carries its first 12 hex digits (`?v=`), so Music Assistant never reuses a cached probe of another file.
 */
data class LevelNoiseSpec(
    val rate: Int,
    val loHz: Double,
    val hiHz: Double,
    val seed: Long = SEED,
    val peakDbfs: Double = PEAK_DBFS,
    val fileSeconds: Double = FILE_SECONDS,
) {
    init {
        require(rate in 8_000..768_000) { "sample rate $rate Hz is out of range" }
        require(loHz > 0 && hiHz > loHz) { "The level match band must satisfy 0 < low < high." }
        require(hiHz < rate / 2.0) { "The top of the level match band ($hiHz Hz) must be below half the speaker's sample rate ($rate Hz)." }
        require(fileSeconds in 5.0..120.0) { "file length out of range" }
    }

    /** The stored file's name (parameters, not content: the content hash is in the manifest and the URL). */
    fun fileName(): String = PinkNoise.cacheKey(rate, PERIOD_SECONDS, loHz, hiHz, seed, peakDbfs) + "-${fileSeconds.toInt()}s-${StimulusSpec.rateTag(rate)}.wav"

    /** The played file: one period of band-limited pink noise, tiled to [fileSeconds], as a 24-bit mono WAV. Takes a second or two on a phone. */
    fun generateWav(): ByteArray {
        val period = PinkNoise.generate(rate, PERIOD_SECONDS, loHz, hiHz, seed, peakDbfs)
        val tiled = Stimulus.tilePeriodic(period, rate, fileSeconds)
        return WavIo.encode(tiled, rate, WavFormat.PCM24)
    }

    companion object {
        const val SEED = 20_260_407L
        const val PEAK_DBFS = -12.0
        /** The period is the smallest power of two of samples that holds this many seconds (about 1.4 s at 44.1/48 kHz). */
        const val PERIOD_SECONDS = 1.0
        /** Long enough for the start delay, the settle time and the longest recording of [LevelMatchFlow]. */
        const val FILE_SECONDS = 45.0
        const val DEFAULT_LOW_HZ = 40.0
        const val DEFAULT_HIGH_HZ = 16_000.0

        /**
         * A usable band for a speaker: from [lowEndHz] (its high-pass cutoff or measured low-end roll-off; [DEFAULT_LOW_HZ] when unknown, never
         * below 20 Hz) up to [micTopHz] (the top of the microphone calibration; [DEFAULT_HIGH_HZ] when none), at most 20 kHz and 45 % of [rate].
         * The caller may pass its own lo/hi to [LevelNoiseSpec] instead.
         */
        fun usableBand(rate: Int, lowEndHz: Double?, micTopHz: Double?): Pair<Double, Double> {
            val lo = (lowEndHz ?: DEFAULT_LOW_HZ).coerceAtLeast(20.0)
            val hi = minOf(micTopHz ?: DEFAULT_HIGH_HZ, 20_000.0, rate * 0.45)
            require(hi > lo * 2) { "The band from ${lo.toInt()}\u00A0Hz to ${hi.toInt()}\u00A0Hz is too narrow to match levels." }
            return lo to hi
        }
    }
}

/** Where the level-match noise comes from: the phone's own server ([app.roomeq.android.engine.serve.StimulusHost]); tests give a fixed text. */
fun interface LevelNoiseSource : SoundServing {
    /** Makes (or finds in the cache) the file for [spec], makes sure it is being served, and returns the URL Music Assistant plays. May throw with a message for the user. */
    fun levelNoiseUrl(spec: LevelNoiseSpec): String

    /** Makes the file for [spec] ahead of its first play, so a problem shows before anything changes. Serves nothing. */
    fun prepareLevelNoise(spec: LevelNoiseSpec) {}

    /** The SHA-256 of the file last made for [spec], for the session record; null when the source cannot tell. */
    fun noiseSha256(spec: LevelNoiseSpec): String? = null
}

/**
 * A small key-value store the app backs with SharedPreferences (tests: [InMemoryKeyValue]). Used for the "comparison running" marker and
 * for the stored result of a level match. Values are short text.
 */
interface KeyValuePort {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

class InMemoryKeyValue : KeyValuePort {
    private val m = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = m[key]
    override fun put(key: String, value: String) { m[key] = value }
    override fun remove(key: String) { m.remove(key) }
    val keys: Set<String> get() = m.keys.toSet()
}
