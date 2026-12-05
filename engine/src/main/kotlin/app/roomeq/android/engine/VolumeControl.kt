package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt

/** What [MeasurementEngine.setVolume] did: [requested] was sent, [readBack] is what Music Assistant reports afterwards (null: it reports none). */
class VolumeChange(val requested: Int, val before: Double?, val readBack: Double?) {
    /** True when the speaker now reports exactly what was asked for. */
    val applied: Boolean get() = readBack != null && Math.round(readBack) == requested.toLong()
}

/** Music Assistant took the command but the speaker's volume is not what was asked: the message says what it reports now. */
class VolumeNotAppliedException(message: String, /** What Music Assistant reports now (null: nothing). */ val reported: Double?) : Exception(message)

/**
 * The rules of the volume control on the session screen (v0.2.8), kept free of Android so they are tested directly.
 *
 * Only before the first spot is kept: spots measured at another volume do not combine in one fit (levels, noise floor and distortion
 * all move with the volume), so the session has one volume for all its spots. A spot being measured never allows a change either
 * (the engine would refuse the next capture with [SessionVolumeChangedException]).
 */
object VolumeRules {
    /** A single -/+ tap moves the volume by this much. */
    const val STEP = 1
    /** A slider or typed jump larger than this asks first. */
    const val BIG_JUMP = 10

    /** Why the control is locked now, or null when it can be used. */
    fun fixedNote(spotsKept: Int, busy: Boolean): String? = when {
        busy -> "Cannot change while a spot is being measured."
        spotsKept > 0 -> "Fixed: the $spotsKept ${if (spotsKept == 1) "spot" else "spots"} measured so far were all taken at the session's volume, and spots at different volumes do not combine. To measure at another volume, remove the spots or start a new session."
        else -> null
    }

    fun clamp(level: Int) = level.coerceIn(0, 100)

    /** The volume one -/+ tap goes to (never outside 0-100); null when the current volume is not known. */
    fun stepped(current: Double?, direction: Int): Int? = current?.let { clamp(Math.round(it).toInt() + STEP * direction.coerceIn(-1, 1)) }

    /** A typed value as a volume 0-100, or null when it is not a whole number in that range. */
    fun parse(text: String): Int? = text.trim().removeSuffix("%").trim().toIntOrNull()?.takeIf { it in 0..100 }

    fun isBigJump(current: Double?, target: Int) = current != null && Math.abs(target - Math.round(current)) > BIG_JUMP

    /**
     * The question to ask before writing [target], or null when no question is needed: a session whose test sounds were already confirmed
     * ([confirmedAt] is that volume) always asks, and a jump of more than [BIG_JUMP] asks. A tap on -/+ with nothing confirmed does not ask.
     */
    fun question(speaker: String, current: Double?, target: Int, confirmedAt: Double?): Pair<String, String>? {
        val to = DisplayFmt.volume(target.toString())
        if (confirmedAt != null) return "Change volume for this session?" to
            "You confirmed the test sounds at ${DisplayFmt.volume(Math.round(confirmedAt).toString())}. Set $speaker to $to? Every spot of this session will be measured at $to; no spot has been kept yet. The change is written to the event log."
        if (isBigJump(current, target)) return "Set $speaker to $to?" to
            "That is a jump of ${Math.abs(target - Math.round(current!!))} from ${DisplayFmt.volume(Math.round(current).toString())}. Nothing plays when the volume changes."
        return null
    }

    /** The event-log line for a finished change (the log stamps its own time). */
    fun logLine(speaker: String, c: VolumeChange, sessionVolumeUpdated: Boolean): String {
        val from = c.before?.let { DisplayFmt.volume(Math.round(it).toString()) } ?: "unknown"
        val to = DisplayFmt.volume(c.readBack?.let { Math.round(it).toString() } ?: "?")
        return "Volume of $speaker set from the app: asked ${DisplayFmt.volume(c.requested.toString())}, was $from, Music Assistant now reports $to" +
            (if (c.applied) "" else " (NOT what was asked)") + (if (sessionVolumeUpdated) "; the session's volume is now $to" else "")
    }
}
