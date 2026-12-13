package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.ma.MaException
import app.roomeq.android.ma.MaPlayer

/** The speaker cannot play a test sound right now (offline, muted, volume 0). The message says what to change. */
class PreflightBlockedException(message: String) : MaException(message)

/**
 * What [MeasurementEngine.preflight] read from Music Assistant right before the "play test sounds" confirmation.
 * [volumeText] is the value MA reports ("50", or "?" when it reports none); the screens show it as "50 %" ([DisplayFmt.volume]).
 */
class PreflightResult(
    val player: MaPlayer,
    val volumeText: String,
    /** Things the user should know before confirming; none of them blocks. */
    val notes: List<String>,
) {
    val summary: String
        get() = buildString {
            append(player.name).append(": ")
            append(if (player.available) "available" else "NOT available")
            append(", ").append(when (player.powered) { true -> "powered on"; false -> "powered OFF"; null -> "no power control" })
            append(", ").append(player.playbackState ?: "state unknown")
            append(", volume ").append(DisplayFmt.volume(volumeText))
            if (player.volumeMuted == true) append(" (muted)")
        }
}

/** Text of the dialog the user confirms before any sound plays. */
object PlayConfirm {
    fun title(speaker: String) = "Play test sounds on $speaker?"

    fun message(speaker: String, pf: PreflightResult, what: String, rawKind: Boolean): String = buildString {
        append("This will play test sounds on $speaker at its current volume (${DisplayFmt.volume(pf.volumeText)}): $what. ")
        append("It replaces whatever is queued on $speaker and clears the queue afterwards. ")
        append("This volume is the one for the whole session: if it changes, the measurement stops and asks you to set it back.")
        if (rawKind) append("\n\nThis app's fit on $speaker (if present) is switched off first. Other EQ is switched off too unless you chose Keep in Setup; the next dialog lists the exact chain.")
        pf.notes.forEach { append("\n\n").append(it) }
        append("\n\nStart only when the room is ready.")
    }
}
