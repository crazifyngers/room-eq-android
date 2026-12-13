package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.ma.MaException

/** What [MeasurementEngine.setVolume] did: [requested] was sent, [readBack] is what Music Assistant reports afterwards (null: it reports none). */
class VolumeChange(val requested: Int, val before: Double?, val readBack: Double?) {
    /** True when the speaker now reports exactly what was asked for. */
    val applied: Boolean get() = readBack != null && Math.round(readBack) == requested.toLong()
}

/** "Turn down 6 dB" cannot go lower: the volume Music Assistant reports now is 1 % or less, or not reported. Nothing was written. */
class VolumeNotLowerException(message: String) : MaException(message)

/**
 * The spot that was dropped before "Turn down 6 dB and measure again": its signal level, and the side that fired the compression
 * check (null for a combined spot). Held by the one measurement run the button starts and passed on to its ending, never stored
 * anywhere that outlives it, so a later spot can not be compared with a stale baseline.
 */
class DroppedSpot(val signalDbfs: Double, val side: Side?) {
    /** The level change of the new spot against this one, on the same side: the right side's signal when the dropped spot was the right side. */
    fun changeDb(newLeftDbfs: Double, newRightDbfs: Double?): Double =
        (if (side == Side.R && newRightDbfs != null) newRightDbfs else newLeftDbfs) - signalDbfs
}

/** Music Assistant took the command but the speaker's volume is not what was asked: the message says what it reports now. */
class VolumeNotAppliedException(
    message: String,
    /** What Music Assistant reports now (null: nothing). */
    val reported: Double?,
    /** The speaker's name and the level (0-100) that was asked for: the plain-words error is built from these, not from [message]. */
    val speaker: String? = null,
    val asked: Int? = null,
) : Exception(message)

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

    /** A jump of more than [BIG_JUMP] steps. An unknown current volume counts as a big jump: nothing says the change is small, so it asks. */
    fun isBigJump(current: Double?, target: Int) = current == null || Math.abs(target - Math.round(current)) > BIG_JUMP

    /**
     * The question to ask before writing [target], or null when none is needed. Only a jump of more than [BIG_JUMP] steps asks; a -/+ tap
     * (1 step) never does, also after the test sounds were confirmed. An unknown [current] volume asks too (a typed value is then not known to be small). The rule counts volume steps because Music Assistant's percent has
     * no fixed dB meaning (only its AirPlay players state one, 0.3 dB a step), so a dB limit could not be computed for most speakers.
     * [confirmedAt] (the volume of the confirmed test sounds) only adds the line that every spot of the session is measured at the new volume.
     */
    fun question(speaker: String, current: Double?, target: Int, confirmedAt: Double? = null): Pair<String, String>? {
        if (!isBigJump(current, target)) return null
        val to = DisplayFmt.volume(target.toString())
        val jump = if (current == null) "The volume of $speaker is not known now, so the size of this change is not either."
            else "That is a jump of ${Math.abs(target - Math.round(current))} steps from ${DisplayFmt.volume(Math.round(current).toString())}."
        return "Set $speaker to $to?" to
            jump + (if (confirmedAt != null) " Every spot of this session will be measured at $to." else "")
    }

    /**
     * The volume that is about 6 dB lower than [current], or null when it cannot go lower. ASSUMPTION, not a measurement: the percent is
     * taken as proportional to amplitude, so 6 dB (a factor of 2 in amplitude) is half the percent. Music Assistant forwards the percent to
     * the device (Cast, Sonos, ...) whose own curve it does not know; the level change of the next spot is measured and reported.
     */
    fun sixDbDown(current: Double?): Int? {
        val now = current?.let { Math.round(it).toInt() } ?: return null
        val to = (now / 2.0).let { Math.round(it).toInt() }.coerceAtLeast(1)
        return to.takeIf { it < now }
    }

    /** The event-log line for a finished change (the log stamps its own time). */
    fun logLine(speaker: String, c: VolumeChange, sessionVolumeUpdated: Boolean): String {
        val from = c.before?.let { DisplayFmt.volume(Math.round(it).toString()) } ?: "unknown"
        val to = DisplayFmt.volume(c.readBack?.let { Math.round(it).toString() } ?: "?")
        return "Volume of $speaker set from the app: asked ${DisplayFmt.volume(c.requested.toString())}, was $from, Music Assistant now reports $to" +
            (if (c.applied) "" else " (NOT what was asked)") + (if (sessionVolumeUpdated) "; the session's volume is now $to" else "")
    }
}
