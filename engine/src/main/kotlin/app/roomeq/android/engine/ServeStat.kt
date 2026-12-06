package app.roomeq.android.engine

/**
 * One test sound as the phone's server delivered it: how long the speaker's request took to answer. Times are in milliseconds from
 * the moment the request had been read. A sweep is delivered on time when it is sent faster than it plays.
 */
data class ServeStat(
    val name: String,
    val bytes: Long,
    /** Request read -> first response byte written. */
    val firstByteMs: Long,
    /** Request read -> last byte handed to the network. */
    val totalMs: Long,
    /** Playing time of the bytes sent (from the WAV header), or null when it is not a WAV. */
    val audioSec: Double?,
    /** The serving thread's scheduling, e.g. "roomeq-serve (java priority 10, nice -16)". */
    val thread: String,
    /** Whether a heavy thread (the analysis) was running at normal priority or not while this was served. */
    val sweepActive: Boolean,
) {
    /** Playing time divided by sending time; above 1 is faster than real time. Null without an audio length. */
    val speedFactor: Double? get() = audioSec?.let { it / (maxOf(totalMs, 1) / 1000.0) }

    /** Sent slower than it plays (a speaker that streams it live gets chunks late). */
    val slowerThanRealTime: Boolean get() = audioSec != null && totalMs / 1000.0 > audioSec

    fun text(): String {
        val kb = "${bytes / 1000} kB"
        val speed = speedFactor?.let { ", ${"%.1f".format(java.util.Locale.US, it)}\u00A0\u00D7 real time" } ?: ""
        return "perf: served $name $kb, first byte after $firstByteMs\u00A0ms, sent in $totalMs\u00A0ms$speed, on $thread"
    }

    fun warning(): String =
        "test sound $name was sent slower than it plays (${"%.1f".format(java.util.Locale.US, totalMs / 1000.0)}\u00A0s for ${"%.1f".format(java.util.Locale.US, audioSec ?: 0.0)}\u00A0s of sound): " +
            "the speaker can get its audio late and the sweep can stutter"

    companion object {
        /** Playing time of a PCM WAV from its 44-byte-or-longer header, or null. */
        fun wavSeconds(bytes: ByteArray, sent: Long): Double? {
            if (bytes.size < 44 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
            val byteRate = (bytes[28].toLong() and 255) or ((bytes[29].toLong() and 255) shl 8) or ((bytes[30].toLong() and 255) shl 16) or ((bytes[31].toLong() and 255) shl 24)
            if (byteRate <= 0) return null
            return sent.toDouble() / byteRate
        }
    }
}
