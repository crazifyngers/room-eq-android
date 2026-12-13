package app.roomeq.android.ui

import app.roomeq.android.core.fit.FitCancelled
import app.roomeq.android.engine.ApplyRefused
import app.roomeq.android.engine.CaptureDisturbedException
import app.roomeq.android.engine.CaptureGapException
import app.roomeq.android.engine.CaptureRateTooLowException
import app.roomeq.android.engine.ComparisonInterruptedException
import app.roomeq.android.engine.ConditionCheck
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
import app.roomeq.android.engine.NoSignalException
import app.roomeq.android.engine.PlaybackNotStartedException
import app.roomeq.android.engine.PreflightBlockedException
import app.roomeq.android.engine.PresetNotConfirmedException
import app.roomeq.android.engine.RateCheck
import app.roomeq.android.engine.RefineFlow
import app.roomeq.android.engine.SessionFileException
import app.roomeq.android.engine.SessionHighPassChangedException
import app.roomeq.android.engine.SessionVolumeChangedException
import app.roomeq.android.engine.StreamCheckException
import app.roomeq.android.engine.StreamCheckResult
import app.roomeq.android.engine.StreamResampledException
import app.roomeq.android.engine.StreamUnconfirmedException
import app.roomeq.android.engine.StreamVerdict
import app.roomeq.android.engine.TrustRow
import app.roomeq.android.engine.VolumeNotAppliedException
import app.roomeq.android.ma.MaAuthException
import app.roomeq.android.ma.MaCommandException
import app.roomeq.android.ma.MaConnectionException
import app.roomeq.android.ma.MaGroupedPlayerException
import app.roomeq.android.ma.MaInsecureUrlException
import app.roomeq.android.ma.MaMissingScopeException
import app.roomeq.android.ma.SetupPlan
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import javax.net.ssl.SSLException

class PlainErrorTest {
    private val nb = "\u00A0"

    private class WeirdThing(msg: String) : RuntimeException(msg)

    private fun streamResult(verdict: StreamVerdict) =
        StreamCheckResult("https://phone/x.wav", verdict, listOf("normalization is on"), listOf("Turn normalization off."), emptyList(), emptyList(), emptyList(), JsonObject(emptyMap()), null)

    /** Every exception class the catalogue lists, with a message of the shape the engine really builds. */
    private fun catalogue(): List<Throwable> = listOf(
        VolumeNotAppliedException("Living Room did not take 30${nb}%: Music Assistant now reports 25${nb}%. Check it in Music Assistant.", 25.0),
        PreflightBlockedException("Living Room is muted in Music Assistant. Unmute it, then check again."),
        SessionVolumeChangedException("The volume changed from 30${nb}% to 25${nb}% since you confirmed it. Set it back to 30${nb}% and try again, or start a new session."),
        SessionHighPassChangedException("The speaker's high-pass is now 80 Hz 12 dB/octave, not 60 Hz 24 dB/octave."),
        HighPassChainNeedsConfirmException(SetupPlan(true, true, listOf("a (this app)", "b"), listOf("b")), "Living Room"),
        MaGroupedPlayerException("abc123", "Player 'Living Room' is grouped (synced_to=x, members=[a, b]); Music Assistant forces DSP off for grouped players."),
        MaInsecureUrlException("Music Assistant URL must start with wss:// or https://"),
        MaAuthException("Music Assistant rejected the token (code 21). Create a new long-lived token.", 21),
        MaMissingScopeException("Music Assistant says the token's user lacks config.players.write.", 22),
        MaCommandException("players/cmd/volume_set", 999, "player not found"),
        MaConnectionException("'players/get' timed out after 15000 ms", null),
        MaConnectionException("socket failure: Software caused connection abort", null),
        PlaybackNotStartedException("Music Assistant accepted play_media but the queue is idle"),
        StreamCheckException("Music Assistant is changing the test sound on Living Room: normalization is on.", streamResult(StreamVerdict.STOP)),
        StreamUnconfirmedException("Music Assistant didn't report how it processed the test sound.", streamResult(StreamVerdict.UNVERIFIED)),
        StreamResampledException("the test sound was made at 48 kHz; Music Assistant processed it at 44.1 kHz", streamResult(StreamVerdict.UNVERIFIED), RateCheck(48000, 44100, 44100, 44100, false, null)),
        NoPrivateAddressException("no private address"),
        LevelMatchMicLostException("The microphone went away."),
        LevelMatchMicException("No microphone was picked for the level match. Pick one, then run the level match again. Nothing was played."),
        CaptureRateTooLowException(48000, 44100, 24000.0),
        NoSignalException("The microphone stopped delivering audio."),
        CaptureGapException("1 capture gap: about 1824 samples lost at 3.2${nb}s (402176 samples got, 404000 expected)"),
        CaptureDisturbedException("the volume of Living Room changed from 30${nb}% to 25${nb}% (during the sweep)"),
        LevelMatchVolumeMovedException("Living Room was muted during the level match."),
        LevelMatchSetException("Two presets hold the same chain. Nothing was played or saved."),
        LevelMatchStaleException("The presets changed since the measurement"),
        PresetNotConfirmedException("preset B is not the live chain"),
        LevelMatchUntrustworthyException("Uncorrected", listOf(TrustRow("Curve A", 3.0, 0.1))),
        NoMusicException("Start some music on Living Room in Music Assistant, then come back"),
        MusicNotPlayingException("The music is not playing. Press Play to resume the queue, then switch."),
        ComparisonInterruptedException("The comparison stopped: boom. The speaker's DSP is back as it was.", true, MaConnectionException("socket closed: eof", null)),
        ApplyRefused("The EQ has a band above half the speaker's rate."),
        RefineFlow.ConditionsDifferException(ConditionCheck(emptyList(), listOf("The speaker's volume could not be read."))),
        SessionFileException("This is not a session file (not valid JSON)."),
        SessionFileException("The session file is damaged or incomplete: IllegalStateException: boom"),
        FitCancelled(),
        MeasurementCancelled(),
        LevelMatchCancelled(),
        MeterCalCancelled(),
        SocketTimeoutException("Read timed out"),
        UnknownHostException("ma.local"),
        ConnectException("Connection refused"),
        SSLException("Unable to find valid certification path"),
        FileNotFoundException("/data/x.json (No such file or directory)"),
        IOException("could not open the new file in Downloads"),
        IOException("reader stopped: java.net.SocketException: closed"),
        IOException("disk full"),
        SecurityException("Permission Denial: RECORD_AUDIO"),
        NumberFormatException("For input string: \"abc\""),
        IllegalStateException("could not open the mic"),
        IllegalStateException("No capture configuration worked:\nVOICE_RECOGNITION 48000: failed"),
        IllegalStateException("No Music Assistant token stored yet."),
        IllegalStateException("not connected"),
        IllegalStateException("this session is no longer on the phone"),
        IllegalStateException("Could not store the pending-save record on the phone; nothing was written to the speaker."),
        OutOfMemoryError("Failed to allocate 8388608 bytes"),
    )

    @Test fun `every catalogued exception gets plain words without its class name or raw text, and its raw text in the details`() {
        for (e in catalogue()) {
            val s = PlainError.say(e)
            val cls = EventLog.className(e)
            val raw = "$cls: ${e.message}"
            assertTrue(s.plain.isNotBlank(), cls)
            assertFalse(s.plain.contains(cls), "$cls: class name in the plain text: ${s.plain}")
            assertFalse(s.plain.contains("Exception"), "$cls: 'Exception' in the plain text: ${s.plain}")
            assertFalse(s.plain.contains(raw), "$cls: colon-prefixed raw text in the plain text: ${s.plain}")
            assertFalse(Regex("""\b[A-Za-z]+(Exception|Error):""").containsMatchIn(s.plain), "$cls: a class-prefixed message in the plain text: ${s.plain}")
            assertNotNull(s.details, cls)
            assertTrue(s.details!!.startsWith(raw), "$cls: details start with the raw text: ${s.details}")
            assertTrue(s.details!!.contains(e.message!!), "$cls: details hold the raw message")
        }
    }

    @Test fun `the plain text never shows a card id or a stack trace`() {
        for (e in catalogue()) {
            val p = PlainError.say(e).plain
            assertFalse(Regex("""\bt_[0-9a-f]{6,}\b""").containsMatchIn(p), p)
            assertFalse(p.contains("\tat "), p)
            assertFalse(p.contains("java.") || p.contains("kotlin.") || p.contains("app.roomeq"), p)
        }
    }

    @Test fun `VolumeNotAppliedException reads as words and keeps the engine text in the details`() {
        val e = VolumeNotAppliedException("Living Room did not take 30${nb}%: Music Assistant now reports 25${nb}%. Check it in Music Assistant.", 25.0)
        val s = PlainError.say(e)
        assertEquals("Living Room did not change to 30${nb}%. Music Assistant still reports 25${nb}%. Set the volume in Music Assistant, then try again.", s.plain)
        assertEquals("VolumeNotAppliedException: Living Room did not take 30${nb}%: Music Assistant now reports 25${nb}%. Check it in Music Assistant.", s.details)
    }

    @Test fun `IllegalStateException could not open the mic reads as words`() {
        val s = PlainError.say(IllegalStateException("could not open the mic"))
        assertEquals("The phone could not open the microphone. Check that no other app is using it and that the mic is plugged in, then try again.", s.plain)
        assertEquals("IllegalStateException: could not open the mic", s.details)
        // the same sentence when the capture layer gives its own text
        assertEquals(s.plain, PlainError.say(IllegalStateException("The microphone could not be opened.")).plain)
    }

    @Test fun `the dropped-samples text reads as words with the share of the recording, raw text under details`() {
        val raw = "Discarding this capture: 1 capture gap: about 1824 samples lost at 3.2${nb}s (402176 samples got, 404000 expected)"
        val s = PlainError.sayText(raw)
        assertEquals(
            "That recording was thrown away and measured again. The phone dropped about 1824 samples of the recording (about 0.45${nb}% of it), around 3.2${nb}s in. " +
                "Keep this app on screen while it measures and close other apps, then try again.",
            s.plain,
        )
        assertEquals(raw, s.details)
        assertFalse(s.plain.contains("402176"))
        assertFalse(s.plain.contains("expected"))
    }

    @Test fun `the dropped-samples text without the totals leaves the percent out, and several gaps are summed`() {
        val one = PlainError.sayText("1 capture gap: about 4096 samples lost at 3.2${nb}s")
        assertTrue(one.plain.startsWith("The phone dropped about 4096 samples of the recording, around 3.2${nb}s in."), one.plain)
        assertFalse(one.plain.contains("%"))
        val two = PlainError.sayText("2 capture gaps: about 1000 samples lost at 1.0${nb}s; about 500 samples lost at 4.0${nb}s (98500 samples got, 100000 expected)")
        assertTrue(two.plain.startsWith("The phone dropped about 1500 samples of the recording (about 1.5${nb}% of it), in 2 places."), two.plain)
        val re = PlainError.sayText("1 read error from the microphone (read error -3) (1000 samples got, 1000 expected)")
        assertTrue(re.plain.startsWith("The microphone failed to hand over data once"), re.plain)
    }

    @Test fun `a CaptureGapException carries the same plain words`() {
        val e = CaptureGapException("1 capture gap: about 1824 samples lost at 3.2${nb}s (402176 samples got, 404000 expected). The microphone lost samples on two tries in a row: keep the app on screen while it measures, close other apps, and try again.")
        val s = PlainError.say(e)
        assertTrue(s.plain.startsWith("The phone dropped about 1824 samples of the recording (about 0.45${nb}% of it)"), s.plain)
        assertTrue(s.details!!.contains("402176 samples got, 404000 expected"))
        val ppm = PlainError.say(CaptureGapException("the timing references measured a clock offset of +900${nb}ppm, more than 500${nb}ppm: samples were probably lost"))
        assertTrue(ppm.plain.startsWith("The timing of the recording drifted"), ppm.plain)
    }

    @Test fun `a clean capture check and an already plain note come through`() {
        assertEquals("The phone recorded every sample of the sound.", PlainError.sayText("no samples lost (480000 got, 480000 expected)").plain)
        val note = "Music Assistant dropped the connection once during \"Reading Living Room\". The app reconnected and the step finished."
        val s = PlainError.sayText(note)
        assertEquals(note, s.plain)
        assertNull(s.details)
    }

    @Test fun `raw text that starts with a class name gets the generic sentence and keeps the raw text`() {
        val s = PlainError.sayText("IllegalStateException: could not open the mic")
        assertEquals(PlainError.generic(), s.plain)
        assertEquals("IllegalStateException: could not open the mic", s.details)
    }

    @Test fun `an unknown exception gets the generic sentence, no class name, raw text in the details`() {
        val e = WeirdThing("table 7 overflowed at row 12")
        val s = PlainError.say(e)
        assertEquals("Something went wrong and the step could not finish. Try again; if it keeps happening, the event log has the technical text.", s.plain)
        assertFalse(s.plain.contains("WeirdThing"))
        assertFalse(s.plain.contains("table 7"))
        assertEquals("WeirdThing: table 7 overflowed at row 12", s.details)
        // a generic IllegalStateException with an unknown message is unknown too
        val ise = PlainError.say(IllegalStateException("played sweep has 4 samples, the analysis expects 5"))
        assertEquals(s.plain, ise.plain)
        // and a step name is used when the caller has one
        assertTrue(PlainError.say(e, "reading the speaker").plain.startsWith("Something went wrong and reading the speaker could not finish."))
    }

    @Test fun `an exception without a message still has details`() {
        val s = PlainError.say(WeirdThing(""))
        assertEquals("WeirdThing: ", s.details)
        val n = PlainError.say(IllegalStateException())
        assertEquals("IllegalStateException: (no message)", n.details)
        assertEquals(PlainError.generic(), n.plain)
    }

    @Test fun `the cause chain is in the details, and a wrapper shows the wrapped failure`() {
        val inner = SocketTimeoutException("Read timed out")
        val s = PlainError.say(ExecutionException(inner))
        assertEquals(PlainError.say(inner).plain, s.plain)
        assertTrue(s.details!!.startsWith("ExecutionException: "), s.details)
        assertTrue(s.details!!.contains("Caused by: SocketTimeoutException: Read timed out"), s.details)
    }

    @Test fun `a comparison that stopped says what happened and whether the speaker is back`() {
        val e = ComparisonInterruptedException("The comparison stopped: socket closed: eof.", true, MaConnectionException("socket closed: eof", null))
        val s = PlainError.say(e)
        assertTrue(s.plain.startsWith("The comparison stopped because a step failed. The speaker is back as it was."), s.plain)
        assertTrue(s.plain.contains("lost its connection to Music Assistant"), s.plain)
        assertTrue(s.details!!.contains("Caused by: MaConnectionException: socket closed: eof"), s.details)
    }

    @Test fun `a message the engine wrote for the user is kept, without its class name`() {
        val s = PlainError.say(PreflightBlockedException("Living Room is muted in Music Assistant. Unmute it, then check again."))
        assertEquals("Living Room is muted in Music Assistant. Unmute it, then check again.", s.plain)
        assertEquals("PreflightBlockedException: Living Room is muted in Music Assistant. Unmute it, then check again.", s.details)
        // a message that carries raw text is replaced by the fixed sentence
        val bad = PlainError.say(SessionFileException("The session file is damaged or incomplete: IllegalStateException: boom"))
        assertEquals("This file could not be read as a session. It may be damaged or from another app.", bad.plain)
    }

    @Test fun `stops by the user read as a stop, not as a failure`() {
        assertEquals("The fit was canceled. Your measurement is kept.", PlainError.say(FitCancelled()).plain)
        assertEquals("The measurement was stopped.", PlainError.say(MeasurementCancelled()).plain)
    }
}
