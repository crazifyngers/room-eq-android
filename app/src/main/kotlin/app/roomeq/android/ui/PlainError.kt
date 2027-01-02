package app.roomeq.android.ui

import app.roomeq.android.HeapEvidence
import app.roomeq.android.core.fit.FitCancelled
import app.roomeq.android.engine.ApplyRefused
import app.roomeq.android.engine.CaptureCutShortException
import app.roomeq.android.engine.CaptureDisturbedException
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.engine.CaptureGapException
import app.roomeq.android.engine.CaptureGapFacts
import app.roomeq.android.engine.CaptureRateTooLowException
import app.roomeq.android.engine.ComparisonInterruptedException
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.HighPassChainNeedsConfirmException
import app.roomeq.android.engine.LevelMatchCancelled
import app.roomeq.android.engine.LevelMatchMicException
import app.roomeq.android.engine.LevelMatchMicLostException
import app.roomeq.android.engine.LevelMatchSetException
import app.roomeq.android.engine.LevelMatchStaleException
import app.roomeq.android.engine.LevelMatchUntrustworthyException
import app.roomeq.android.engine.LevelMatchVolumeMovedException
import app.roomeq.android.engine.MeasurementCancelled
import app.roomeq.android.engine.MeterCalCancelled
import app.roomeq.android.engine.MusicNotPlayingException
import app.roomeq.android.engine.NoMusicException
import app.roomeq.android.engine.serve.NoPrivateAddressException
import app.roomeq.android.engine.MicLostException
import app.roomeq.android.engine.MicReopenException
import app.roomeq.android.engine.NoSignalException
import app.roomeq.android.engine.SessionDspChangedException
import app.roomeq.android.engine.PlaybackNotStartedException
import app.roomeq.android.engine.PreflightBlockedException
import app.roomeq.android.engine.PresetNotConfirmedException
import app.roomeq.android.engine.RefineFlow
import app.roomeq.android.engine.SessionFileException
import app.roomeq.android.engine.SessionHighPassChangedException
import app.roomeq.android.engine.SessionVolumeChangedException
import app.roomeq.android.engine.StreamCheckException
import app.roomeq.android.engine.StreamResampledException
import app.roomeq.android.engine.StreamUnconfirmedException
import app.roomeq.android.engine.VolumeNotAppliedException
import app.roomeq.android.engine.VolumeNotLowerException
import app.roomeq.android.ma.MaAuthException
import app.roomeq.android.ma.MaCommandException
import app.roomeq.android.ma.MaConnectionException
import app.roomeq.android.ma.MaGroupedPlayerException
import app.roomeq.android.ma.MaInsecureUrlException
import app.roomeq.android.ma.MaMissingScopeException
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.UndeclaredThrowableException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import javax.net.ssl.SSLException

/**
 * Raw engine or exception text turned into plain words for the user. [Say.plain] says what happened and what to do, in a sentence or
 * two; [Say.details] is the raw text ("ClassName: message", with the cause chain), shown only under a "Details" expander and kept in
 * the event log. No class names, no card ids, no personal data in the plain text. Pure Kotlin: no Android views, so it is unit-tested
 * on the host.
 */
object PlainError {
    data class Say(val plain: String, val details: String?)

    /**
     * Plain words for a throwable. Known engine exceptions get their own wording (matched on the class, and on the message where a
     * generic IllegalStateException or IOException is reused for different causes); anything else gets a generic sentence and the raw
     * text goes to details. [step] names what was running ("the speaker check"): only the generic sentence uses it.
     */
    fun say(e: Throwable, step: String? = null): Say = Say(plainOf(e, step), rawOf(e))

    /** The raw text of [e]: "ClassName: message", then "Caused by: ..." for up to three causes. */
    fun rawOf(e: Throwable): String {
        val sb = StringBuilder("${EventLog.className(e)}: ${e.message ?: "(no message)"}")
        var c = e.cause
        var n = 0
        while (c != null && c !== e && n < 3) { sb.append("\nCaused by: ${EventLog.className(c)}: ${c.message ?: "(no message)"}"); c = c.cause; n++ }
        return sb.toString()
    }

    /** The sentence for an exception this file does not know. */
    fun generic(step: String? = null): String =
        "Something went wrong and ${step ?: "the step"} could not finish. Try again; if it keeps happening, the event log has the technical text."

    // ---------------------------------------------------------------- throwables

    private fun plainOf(e: Throwable, step: String?): String {
        // wrappers that only carry the real failure
        val inner = e.cause
        if ((e is ExecutionException || e is InvocationTargetException || e is UndeclaredThrowableException) && inner != null) return plainOf(inner, step)
        val msg = e.message?.trim().orEmpty()
        return when (e) {
            // ---- stops by the user: not failures
            is FitCancelled -> "The fit was stopped. Your measurement is kept."
            is MeasurementCancelled -> "The measurement was stopped."
            is LevelMatchCancelled -> "The level match was stopped. Nothing was saved."
            is MeterCalCancelled -> "The meter calibration was stopped. Nothing was stored."

            // ---- volume, speaker state
            is VolumeNotAppliedException -> volumeNotApplied(e)
            is PreflightBlockedException -> authored(msg, "The speaker cannot play a test sound right now. Check that it is on, not muted and not at volume 0 in Music Assistant, then check again.")
            is SessionDspChangedException -> authored(msg, "The speaker's EQ or DSP settings changed while the app waited for Ready. Put them back and measure the spot again.")
            is MicLostException -> authored(msg, "The phone is no longer recording from the chosen microphone. Plug it back in, then try again.")
            is MicReopenException -> authored(msg, "The microphone could not be opened again after the wait. Check that it is plugged in, then measure the spot again.")
            is SessionVolumeChangedException -> authored(msg, "The speaker's volume or mute is not what you confirmed for this session. Set it back, or start a new session.")
            is VolumeNotLowerException -> authored(msg, "The speaker could not be turned down 6 dB from where it is now. Nothing was changed and nothing was played. Set the volume in Before you measure, Volume (the Measure tab), and measure again.")
            is SessionHighPassChangedException -> "The speaker's high-pass filter is not the one this session was measured with. Set it back in Music Assistant, or start a new session. Nothing was played."
            is HighPassChainNeedsConfirmException -> "Music Assistant has other filters on this speaker that would be active during the measurement. Confirm them to go on, or stop. Nothing was written yet."
            is MaGroupedPlayerException -> "This speaker is part of a group, and Music Assistant switches a grouped speaker's sound settings off. Ungroup it in Music Assistant, then try again."

            // ---- Music Assistant
            is MaInsecureUrlException -> "The Music Assistant address has to start with wss:// or https://. Fix it on the start screen, then connect again."
            is MaAuthException -> "Music Assistant did not accept the access token. Create a new long-lived token in Music Assistant (Settings, then Profile) and enter it on the start screen."
            is MaMissingScopeException -> "The access token is not allowed to change speaker settings. Create a long-lived token for an admin user in Music Assistant and enter it on the start screen."
            is MaCommandException -> "Music Assistant refused a command. Try again; if it keeps happening, check the speaker in Music Assistant."
            is MaConnectionException -> connection(msg)
            is PlaybackNotStartedException -> "Music Assistant did not play the test sound. Check that the speaker is on and is not playing an announcement, then try again."
            is StreamResampledException -> "Music Assistant played the test sound at a different sample rate than the app made it at. Nothing was measured. Choose the rate Music Assistant uses, then try again."
            is StreamUnconfirmedException -> "Music Assistant did not say how it processed the test sound, so the app cannot tell whether the speaker's EQ was in effect. Nothing was measured. Check the speaker's sound settings in Music Assistant, then try again."
            is StreamCheckException -> "Music Assistant is changing the test sound (for example volume normalization, crossfade or extra filters), so a measurement would show that and not the room. Turn those off for the speaker in Music Assistant, then try again. Nothing was measured."
            is NoPrivateAddressException -> "The phone is not on a home network, so it cannot hand the test sounds to Music Assistant. Connect to your home Wi-Fi, then try again."

            // ---- microphone and capture
            is LevelMatchMicLostException -> authored(msg, "The microphone went away during the level match (unplugged, or the phone moved the recording to another input). Nothing was saved. Plug it in and run the level match again.")
            is LevelMatchMicException -> authored(msg, "The level match cannot use the microphone it was given. Check that it is plugged in and picked, then run the level match again. Nothing was played.")
            is CaptureRateTooLowException -> authored(msg, "The microphone's sample rate is too low for the test sound. Use a microphone that records at the speaker's sample rate or higher, or choose a lower sample rate for the test sounds.")
            is NoSignalException -> authored(msg, "No usable sound came in from the microphone. Check that the speaker is playing, the microphone faces it and the volume is up, then try again.")
            is CaptureGapException -> gapPlain(e.facts) ?: "The recording lost part of the sound. $RETRY_HINT"
            is CaptureCutShortException -> "${msg}. ${CaptureCutShortException.HINT}"
            is CaptureDisturbedException -> "The speaker's volume or mute changed while the phone was recording, so that recording was thrown away. Leave the volume and mute alone while it measures, then try again."

            // ---- level match, comparison, apply
            is LevelMatchVolumeMovedException -> authored(msg, "The speaker's volume was changed or muted during the level match. Nothing was saved. Set the volume back and run the level match again.")
            is LevelMatchSetException -> authored(msg, "Two presets of this set hold the same filters, so they cannot be told apart. Nothing was played or saved.")
            is LevelMatchStaleException -> "The presets changed after they were measured, so the measured gains no longer belong to them. Nothing was saved. Run the level match again."
            is PresetNotConfirmedException -> "Music Assistant did not confirm that the preset is the one in use, so it was not measured. Nothing was saved. Try again."
            is LevelMatchUntrustworthyException -> authored(msg, "The measured levels did not change between the presets, so the measurement is not trustworthy. Nothing was saved. Check that the right microphone is picked and faces the speaker, then run the level match again.")
            is NoMusicException -> authored(msg, "The speaker's queue is empty. Start some music on it in Music Assistant, then come back.")
            is MusicNotPlayingException -> authored(msg, "The music is not playing. Press Play to resume the queue, then switch.")
            is ComparisonInterruptedException -> comparison(e, step)
            is ApplyRefused -> authored(msg, "The fit was not applied, and the speaker was not changed. Check the fit and the speaker's sample rate, then try again.")
            is RefineFlow.ConditionsDifferException -> authored(msg, "The speaker's conditions differ from the ones this session was measured under. Set them back, or start a new session.")

            // ---- files
            is HeapEvidence.CannotCleanDump -> authored(msg, "The saved Music Assistant token could not be read, so the heap dump cannot be cleaned of it. Save the full dump only to debug your own setup, or dismiss the crash report to delete the dump.")
            is SessionFileException -> authored(msg, "This file could not be read as a session. It may be damaged or from another app.")

            // ---- JVM and Android
            is SocketTimeoutException -> "Music Assistant did not answer in time. Check that it is running and that the phone is on the same network, then try again."
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> "The phone could not reach Music Assistant. Check the address and that the phone is on the same network, then try again."
            is SSLException -> "The secure connection could not be set up. Check that the address is right and that the phone trusts the certificate, then try again."
            is FileNotFoundException -> "The phone could not find or open that file. Check that it is still there, then try again."
            is IOException -> io(msg)
            is SecurityException -> "Android did not allow that. Check the app's permissions in the phone's settings, then try again."
            is OutOfMemoryError -> "The phone ran out of memory. Close other apps, then try again."
            is NumberFormatException -> "A number could not be read. Check the value, then try again."
            else -> byMessage(msg) ?: if (isSerialization(e)) "The data could not be read. It may be damaged or from another version of the app." else generic(step)
        }
    }

    private fun isSerialization(e: Throwable): Boolean {
        var c: Class<*>? = e.javaClass
        while (c != null) { if (c.simpleName.endsWith("SerializationException") || c.simpleName == "JsonDecodingException") return true; c = c.superclass }
        return false
    }

    /** The message of an engine exception that was written for the user (a sentence of plain words), else [fallback]. */
    private fun authored(msg: String, fallback: String): String {
        if (msg.isEmpty() || msg.contains("Exception") || msg.contains("Error:") || msg.contains("\n\tat ")) return fallback
        return if (msg.last() in ".!?") msg else "$msg."
    }

    /** Built from the exception's own fields (speaker, asked level, reported level), so rewording the engine message cannot change it. */
    private fun volumeNotApplied(e: VolumeNotAppliedException): String {
        val name = e.speaker; val asked = e.asked
        if (name == null || asked == null) return "The speaker did not take the volume that was asked for. Set it in Music Assistant, then try again."
        val want = DisplayFmt.volume(asked.toString())
        val now = e.reported
        return if (now == null) "$name did not change to $want, and Music Assistant does not report its volume. Set the volume in Music Assistant, then try again."
        else "$name did not change to $want. Music Assistant still reports ${DisplayFmt.volume(Math.round(now).toString())}. Set the volume in Music Assistant, then try again."
    }

    private fun connection(msg: String): String = when {
        msg.contains("timed out", true) -> "Music Assistant did not answer in time. Check that it is running and that the phone is on the same network, then try again."
        msg.contains("No server info", true) -> "The phone could not reach Music Assistant at that address. Check the address and that Music Assistant is running, then try again."
        else -> "The phone lost its connection to Music Assistant. Check that it is running and that the phone is on the same network, then try again."
    }

    private val MIC_OPEN = Regex("""(?i)could not open the mic|microphone could not be opened|microphone is not open|mic is not open|no capture configuration worked|not open \(no sample rate\)""")
    private val MIC_READ = Regex("""(?i)^read error -?\d+|^capture thread:""")
    private val TWICE = Regex("""^Sweep \S+ could not be analyzed, twice""")
    private val NO_TOKEN = Regex("""(?i)no music assistant token""")
    private val TOKEN_UNREADABLE = Regex("""(?i)token could not be decrypted""")
    private val NOT_CONNECTED = Regex("""(?i)^not connected$|^this client already authenticated|^already connected$""")
    private val GONE_SESSION = Regex("""(?i)no longer on the phone""")
    private val STORE_FAILED = Regex("""(?i)^could not store |^could not write """)
    private val NET_IO = Regex("""(?i)reader stopped|^not connected|^no address for|^canceled$|socket""")

    /** Messages that generic IllegalStateException / IllegalArgumentException / IOException are reused for, matched on the text. */
    private fun byMessage(msg: String): String? = when {
        MIC_OPEN.containsMatchIn(msg) -> "The phone could not open the microphone. Check that no other app is using it and that the mic is plugged in, then try again."
        MIC_READ.containsMatchIn(msg) -> "The microphone stopped delivering sound while it was recording. Check that it is still plugged in, then try again."
        TOKEN_UNREADABLE.containsMatchIn(msg) -> "The saved Music Assistant token can no longer be read (the phone's secure storage changed). Enter the token again on the start screen."
        NO_TOKEN.containsMatchIn(msg) -> "No Music Assistant token is saved on this phone. Enter one on the start screen, then connect again."
        NOT_CONNECTED.containsMatchIn(msg) -> "The app is not connected to Music Assistant. Connect first, then try again."
        GONE_SESSION.containsMatchIn(msg) -> "That session is no longer saved on this phone."
        TWICE.containsMatchIn(msg) -> "A sweep could not be used, even after it was recorded again. Measure the spot again; if it keeps happening, the event log has the technical text."
        STORE_FAILED.containsMatchIn(msg) -> "The phone could not save what it needs to keep. Nothing was written to the speaker. Free some storage on the phone, then try again."
        else -> null
    }

    private fun io(msg: String): String = when {
        msg.contains("Downloads", true) || msg.contains("file you picked", true) || msg.contains("new file", true) -> "The phone could not save the file there. Pick another place or free some storage, then try again."
        NET_IO.containsMatchIn(msg) -> "The phone lost its connection to Music Assistant. Check that it is running and that the phone is on the same network, then try again."
        else -> byMessage(msg) ?: "The phone could not finish reading or writing data. Check the connection and the phone's free storage, then try again."
    }

    private fun comparison(e: ComparisonInterruptedException, step: String?): String {
        val back = if (e.restored) "The speaker is back as it was." else "The speaker could not be put back; check it in Music Assistant."
        val why = e.cause?.let { plainOf(it, step) }
        return "The comparison stopped because a step failed. $back" + (why?.let { " What happened: $it" } ?: "")
    }

    // ---------------------------------------------------------------- raw text

    private val RAW_CLASS = Regex("""^[A-Za-z0-9_.]*(?:Exception|Error): """)
    private const val RETRY_HINT = "Keep this app on screen while it measures and close other apps, then try again."

    /**
     * Plain words for a message string that is not a throwable (a saved-preset error, a connection-drop note). Text that is already
     * plain comes back unchanged with no details; a string that starts with a raw "ClassName: " gets the generic sentence and the raw
     * text as [Say.details]. Capture-gap numbers are not parsed from text: [CaptureGapException] carries them.
     */
    fun sayText(raw: String): Say {
        val t = raw.trim()
        if (RAW_CLASS.containsMatchIn(t)) return Say(generic(), raw)
        return Say(raw, null)
    }

    /** The plain sentence for a failed capture check, from its numbers; null when the exception carries none. */
    private fun gapPlain(f: CaptureGapFacts?): String? {
        f ?: return null
        if (f.gapCount == 0 && f.readErrors == 0) {
            return if (f.clockOffsetOnly) "The timing of the recording drifted from the timing of the test sound, so a few samples were probably lost or added along the way. $RETRY_HINT" else null
        }
        val lost = f.lostSamples
        val got = f.samplesGot; val expected = f.samplesExpected
        val pct: Double? = when {
            expected == null || expected <= 0L -> null
            got != null && got < expected -> (expected - got) * 100.0 / expected
            lost > 0 -> lost * 100.0 / expected
            else -> null
        }
        val times = if (f.readErrors == 1) "once" else "${f.readErrors} times"
        val sb = StringBuilder()
        if (lost > 0) {
            sb.append("The phone dropped about ${plural(lost, "sample")} of the recording")
            if (pct != null) sb.append(" (about ${Fmt.pctU(pct)} of it)")
            val at = f.firstGapAtSec?.takeIf { f.gapCount == 1 }
            if (at != null) sb.append(", around ${Fmt.withUnit(String.format(java.util.Locale.US, "%.1f", at), "s")} in")
            else if (f.gapCount > 1) sb.append(", in ${f.gapCount} places")
            sb.append(".")
            if (f.readErrors > 0) sb.append(" The microphone also failed to hand over data $times.")
        } else {
            sb.append("The microphone failed to hand over data $times while recording, so part of the sound may be missing.")
        }
        sb.append(" $RETRY_HINT")
        return sb.toString()
    }

    private fun plural(n: Long, one: String): String = "$n ${if (n == 1L) one else one + "s"}"
}
