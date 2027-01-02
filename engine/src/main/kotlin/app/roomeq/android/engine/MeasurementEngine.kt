package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.CompressionCheck
import app.roomeq.android.core.analysis.UsableRange
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.core.analysis.Fft
import app.roomeq.android.core.analysis.Deconvolve
import app.roomeq.android.core.analysis.ReferenceHit
import app.roomeq.android.core.analysis.ReferencedSweep
import app.roomeq.android.core.analysis.TimingReference
import app.roomeq.android.core.analysis.Distortion
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.analysis.VariableSmoothing
import app.roomeq.android.core.analysis.MovingMicAccumulator
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEq
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ma.SwitchedOffFilter
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.JsonCanon
import app.roomeq.android.ma.MaClient
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.MaConnectionException
import app.roomeq.android.ma.MaException
import app.roomeq.android.ma.MaPlayer
import app.roomeq.android.ma.NativeRate
import app.roomeq.android.ma.PlayerRates
import app.roomeq.android.ma.RatePick
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.log10

class NoSignalException(msg: String) : Exception(msg)
class MeasurementCancelled : Exception("measurement stopped")

/**
 * Music Assistant accepted play_media but the test sound is not what plays: its queue did not take the command (for example while
 * an announcement plays, when Music Assistant ignores queue commands), or a file it could not fetch.
 */
class PlaybackNotStartedException(message: String) : MaException(message)

/** The speaker's volume or mute changed under a capture: that capture is thrown away and done again, once. */
class CaptureDisturbedException(message: String) : Exception(message)

/**
 * The speaker stopped before the test sound had ended: Music Assistant reported it paused, idle or stopped too early, the closing
 * timing reference never came although the opening one did, or the pink noise went quiet. That capture is thrown away and done
 * again ([MeasurementEngine.MAX_CUT_SHORT_REPEATS] times at most); then the measurement ends and the spot is not kept.
 */
class CaptureCutShortException(message: String = SWEEP) : Exception(message) {
    companion object {
        const val SWEEP = "The speaker stopped before the sweep ended"
        const val NOISE = "The speaker stopped before the test sound ended"
        /** One general hint for every speaker, shown with the stop and with a much quieter spot. */
        const val HINT = "If this speaker has a voice assistant, it may be reacting to the test sound. Mute its microphone while you measure."
    }
}

/**
 * A capture lost samples or got them late enough to lose them (the capture check, [CaptureHealth]: read errors, a step in the
 * blocks' arrival times), or its timing references measured a clock offset far from the rest of the session (samples dropped or
 * repeated between them). That sweep is measured again ("redo sweep"); the reason is logged and exported with the sweep.
 */
class CaptureGapException(message: String, /** The numbers behind [message] (null: none known); the plain-words error is built from these. */ val facts: CaptureGapFacts? = null) : Exception(message) {
    /**
     * The reason in plain words, for the progress lines the screen shows (status banner, step sheet). [message] carries the sample counts
     * and stays in the event log (the "Capture check:" line) and in the exported redo reason, never on the screen.
     */
    val plainReason: String get() = if (facts?.clockOffsetOnly == true) "the recording's timing did not match the test sound's" else "the microphone lost some samples"

    companion object {
        /**
         * The error that ends a measurement after the redo of a capture lost samples too: [again]'s message with the advice, and
         * [again]'s numbers, so PlainError can still say how much was lost (without them it falls back to the generic sentence).
         */
        fun twiceInARow(again: CaptureGapException) = CaptureGapException(
            "${again.message}. The microphone lost samples on two tries in a row: keep the app on screen while it measures, close other apps, and try again.",
            again.facts,
        )
    }
}

/**
 * What a failed capture check found, as numbers: [lostSamples] over [gapCount] gaps seen in the blocks' arrival times (the first one at
 * [firstGapAtSec] when there is exactly one), [readErrors] failed reads, and the samples got and expected. [clockOffsetOnly]: only the timing
 * references' clock offset was off, the capture check itself saw no gap.
 */
class CaptureGapFacts(
    val lostSamples: Long,
    val gapCount: Int,
    val firstGapAtSec: Double?,
    val readErrors: Int,
    val samplesGot: Long?,
    val samplesExpected: Long?,
    val clockOffsetOnly: Boolean = false,
) {
    companion object { val CLOCK_OFFSET = CaptureGapFacts(0, 0, null, 0, null, null, clockOffsetOnly = true) }
}

/** The speaker's high-pass is not the one this session was measured with (changed, switched off or removed in Music Assistant): nothing is played; set it back or start a new session. */
class SessionHighPassChangedException(message: String) : MaException(message)

/**
 * Switching the high-pass on needs DSP on, and DSP is off for this speaker with filters in its chain that are not this app's:
 * they would run during the measurement. Nothing was written. [plan] holds the exact chain that would run; the user confirms it
 * ([MeasurementEngine.prepare] with `chainConfirmed = true`) or stops.
 */
class HighPassChainNeedsConfirmException(val plan: app.roomeq.android.ma.SetupPlan, val speaker: String) : MaException(
    OtherEqRules.confirmLines(plan, speaker).joinToString(" ") + " Nothing was written yet; confirm it or stop.",
)

/** The volume or mute is not what the user confirmed for this session: nothing is played, nothing is redone; the user sets it back or starts a new session. */
class SessionVolumeChangedException(message: String) : MaException(message)

/** The speaker's DSP config is not what the spot's sweeps were played with: a repeat after a wait would not match them. */
class SessionDspChangedException(message: String) : MaException(message)

/** The microphone could not be opened again the way it was after a wait ([AudioInput.reopen]). */
class MicReopenException(message: String) : IllegalStateException(message)

/** The phone stopped recording from the chosen microphone: the capture is thrown away and nothing repeats it by itself. */
class MicLostException(message: String) : IllegalStateException(message)

/**
 * The speaker as it was before a capture, and what changed under it. Fed from reads before, during and after the capture and from
 * player_updated events; [disturbance] holds the first thing that changed, null while nothing did. A volume or mute that the speaker
 * did not report before the capture is no reference to compare against and never counts as a change.
 */
private class CaptureGuard(val before: MaPlayer, val dspConfig: JsonObject, val beforeItemId: String?) {
    @Volatile var disturbance: String? = null

    fun mark(reason: String) { if (disturbance == null) disturbance = reason }

    fun observe(p: MaPlayer, phase: String) {
        if (before.volumeLevel != null && p.volumeLevel != before.volumeLevel) mark("the volume of ${p.name} changed from ${DisplayFmt.volume(before.volumeText)} to ${DisplayFmt.volume(p.volumeText)} ($phase)")
        if (before.volumeMuted != null && p.volumeMuted != before.volumeMuted) mark("${p.name} was ${if (p.volumeMuted == true) "muted" else "unmuted"} ($phase)")
    }

    /** `player_updated` event data: only the fields the event carries are compared. */
    fun observeEvent(d: JsonObject) {
        (d["volume_level"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull?.let { v ->
            if (before.volumeLevel != null && v != before.volumeLevel) mark("the volume of ${before.name} changed from ${DisplayFmt.volume(before.volumeText)} to ${DisplayFmt.volume(Math.round(v).toString())} (reported by Music Assistant)")
        }
        (d["volume_muted"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull?.let { m ->
            if (before.volumeMuted != null && m != before.volumeMuted) mark("${before.name} was ${if (m) "muted" else "unmuted"} (reported by Music Assistant)")
        }
    }
}

/** What [MeasurementEngine.prepare] did to the speaker, so the session can put it back. */
class PrepareResult(
    val kind: MeasureKind,
    /** True when the RAW set-up write changed anything: this app's filter or other EQ switched off, or a high-pass added. */
    val disabledOurs: Boolean,
    /** True when REFINE prep had to switch our filter back on. */
    val reenabledOurs: Boolean,
    /** Live DSP config after preparation (the chain the measurement runs through). */
    val dspDuring: JsonObject,
    val stoppedPlayback: Boolean,
)

/**
 * Runs measurements through the real playback path: Music Assistant plays the hosted stimulus on the player (with the
 * player's own DSP chain), the phone records, and core analyses. Blocking: call from a worker thread. Every playback is
 * stopped and its queue cleared in a finally block, also on error or cancel.
 *
 * Nothing here decides to play sound on its own: the UI calls [measureSpot]/[measureMovingMic] only after the user
 * confirmed "this will play test sounds on <speaker> at its current volume" (that dialog is filled from [preflight]).
 *
 * The engine never holds a socket: every Music Assistant call goes through [conn], which hands out the live client or opens
 * a new one. If the connection breaks during a capture ([MaConnectionException]) that capture is aborted, the connection
 * re-opened, the queue stopped and cleared, and the capture done once more; a second failure stops with the error.
 * Every step reports to [progress] (the app stamps each line with the time and keeps it in the session export).
 */
class MeasurementEngine(
    private val conn: MaConnection,
    private val dsp: DspService,
    private val editor: DspEditor,
    private val input: AudioInput,
    val stimuli: StimulusSet,
    private val clock: Clock = SystemClock,
    private val playerFor: (String) -> StimulusPlayer = { MaStimulusPlayer(conn, it, stimuli::ownBaseUrl) },
    progress: (String) -> Unit = {},
) {
    private val progressSink = progress
    private val progressLock = Any()
    /** Every step reports here; the analysis worker reports too, so the calls are serialised. */
    private fun progress(msg: String) = synchronized(progressLock) { progressSink(msg) }

    /** One fixed client, no reconnect (tests and simple callers). */
    constructor(
        client: MaClient,
        dsp: DspService,
        editor: DspEditor,
        input: AudioInput,
        stimuli: StimulusSet,
        clock: Clock = SystemClock,
        playerFor: ((String) -> StimulusPlayer)? = null,
        progress: (String) -> Unit = {},
    ) : this(
        MaConnection.fixed(client), dsp, editor, input, stimuli, clock,
        playerFor ?: { MaStimulusPlayer(client, it, stimuli::ownBaseUrl) }, progress,
    )

    /**
     * Stop is per operation: each operation (preflight, prepare, level check) starts a new [CancelToken] and its code, and the analysis jobs it
     * submits, check that one. A Stop for an operation still winding down is not cleared by the next operation starting, and the next one
     * does not inherit it.
     */
    class CancelToken { @Volatile var cancelled = false }
    @Volatile private var current = CancelToken()
    private val opToken = ThreadLocal<CancelToken>()
    private fun token(): CancelToken = opToken.get() ?: current
    private fun beginOp() { val t = CancelToken(); current = t; opToken.set(t) }

    /** What Music Assistant reported about the stream of the first test sound of this session (null until checked). Goes into the export. */
    @Volatile var streamCheck: StreamCheckResult? = null
        private set
    /** True once a check found MA not altering the test sound; until then every capture checks again (after a stop the user fixes MA and retries). */
    @Volatile private var streamChecked = false
    /** Digest of the DSP config the last passed stream check ran under: a different config (Apply, undo, a preset) is checked again. */
    @Volatile private var checkedDspKey: String? = null
    /** Consecutive checks that could not see audio_processing: after two the wait for it is skipped (one plain read instead). */
    @Volatile private var unverifiedStreak = 0
    /** Set once the user chose "Measure anyway" (see [checkStream]): what was not confirmed. In the export and on the result screen. */
    @Volatile var measureAnyway: String? = null
        private set
    @Volatile private var playerName: String? = null
    /** RAW or REFINE, as set by [prepare]: what this app's EQ must be doing during a capture. Null before the first prepare. */
    @Volatile private var sessionKind: MeasureKind? = null
    /** The high-pass this session is measured with (set by [prepare]; null = none). Every capture checks it is still what the speaker has. */
    @Volatile var sessionHighPass: HighPass? = null
        private set
    /** What this session did with the speaker's other EQ, and the chain that runs during its sweeps (set by [prepare]; null before the first). */
    @Volatile var sessionOtherEq: OtherEqState? = null
        private set

    /**
     * The sample rate of the output stream Music Assistant reported at the stream check (until one was read: the rate the test
     * sounds are made at). The high-pass model uses it.
     */
    val streamRateHz: Double
        get() = ((streamCheck?.fields?.get("output_format") as? JsonObject)?.get("sample_rate") as? JsonPrimitive)?.doubleOrNull?.takeIf { it in 8_000.0..768_000.0 }
            ?: stimuli.playRate.toDouble()

    /**
     * What Music Assistant reports about the speaker's sample rates and the rate the test sounds are made at (set by [preflight]
     * through [readPlaybackRate]; null before). When [RatePick.needsConfirm] the UI shows [RatePick.reason] and the candidates and calls
     * [choosePlaybackRate] with the user's answer before the first sound.
     */
    @Volatile var ratePick: RatePick? = null
        private set
    /** True once the first capture of the session started: every spot of a session is measured at one rate. */
    @Volatile var rateLocked = false
        private set
    /** The rate the microphone delivers (0 while it is not open). */
    val captureRate: Int get() = input.sampleRate
    /**
     * Set once the user chose to measure on although Music Assistant resampled the test sound ([StreamResampledException]): what
     * it did, for the export and the result screen. Null while that did not happen.
     */
    @Volatile var resampleAccepted: String? = null
        private set

    /** The rates this session is measured with, for the session file and the export (null before [readPlaybackRate] or a choice). */
    fun sessionRate(): SessionRate? {
        val p = ratePick ?: return null
        val rc = streamCheck?.rate
        return SessionRate(
            p.rate, captureRate,
            when { p.userConfirmed -> SessionRate.CONFIRMED; p.needsConfirm -> SessionRate.DEFAULT; else -> SessionRate.MUSIC_ASSISTANT },
            p.reason, p.reported.describe(), p.maOutputRate, rc?.output, rc?.resampled, resampleAccepted,
        )
    }

    /**
     * Reads the speaker's rates from Music Assistant (`config/players/get`, see [PlayerRates.fromConfig]), picks the test-sound rate
     * by [NativeRate.pick] and makes the test sounds at it from now on. After the first capture the session's rate stays (a different
     * report is logged as a warning). A user's earlier choice for the same report is kept. A failed read counts as "not reported".
     */
    fun readPlaybackRate(playerId: String): RatePick {
        val cfg = try { conn.playerConfig(playerId) } catch (e: MaException) {
            progress("Could not read the speaker's settings from Music Assistant (${e.javaClass.simpleName}: ${e.message}); its sample rates count as not reported")
            null
        }
        val reported = PlayerRates.fromConfig(cfg)
        progress("Music Assistant reports: ${reported.describe()}")
        // The speaker's channel setting comes in the same read (Setup's Speaker / Sweeps rows, see [channelPlan])
        outputChannels = app.roomeq.android.ma.PlayerChannels.fromConfig(cfg)
        progress("Music Assistant output channels: ${outputChannels ?: "not reported (Music Assistant's default is stereo)"}")
        val prev = ratePick
        val capture = captureRate.takeIf { it > 0 } ?: stimuli.playRate
        var pick = NativeRate.pick(reported, capture)
        if (prev != null && prev.userConfirmed && prev.reported.describe() == reported.describe()) pick = prev
        if (rateLocked && pick.rate != stimuli.playRate) {
            progress("Music Assistant now points to ${NativeRate.khz(pick.rate)} for this speaker, but this session is measured at ${NativeRate.khz(stimuli.playRate)}; it stays at that rate. Start a new session to measure at ${NativeRate.khz(pick.rate)}.")
            pick = RatePick(stimuli.playRate, false, "this session's rate (measured at it from the first spot)", NativeRate.outputRate(stimuli.playRate, reported), pick.candidates,
                pick.warnings + "Music Assistant now points to ${NativeRate.khz(pick.rate)} for this speaker; this session stays at ${NativeRate.khz(stimuli.playRate)}.", reported, prev?.userConfirmed ?: false)
        }
        ratePick = pick
        if (!rateLocked) stimuli.useRate(pick.rate)
        progress("Test sounds at ${NativeRate.khz(pick.rate)}: ${pick.reason}${if (pick.needsConfirm) " (please confirm)" else ""}")
        pick.warnings.forEach { progress("Sample rate: $it") }
        if (capture != pick.rate) progress("The microphone records at ${NativeRate.khz(capture)}: the analysis builds its sweep at that rate from the same generator")
        return pick
    }

    /** Music Assistant's output_channels for the player, read with the rates ([readPlaybackRate]); null before that or when not reported. */
    @Volatile var outputChannels: String? = null
        private set

    /**
     * Setup's channel rows from [outputChannels], the stored per-player answer ([layouts]) and the session's Sweeps choice [chosen].
     * Reads nothing from the speaker (call [readPlaybackRate] first).
     */
    fun channelPlan(playerId: String, layouts: SpeakerLayoutStore, chosen: ChannelMode? = null): ChannelPlan =
        ChannelPlan.of(outputChannels, layouts.get(playerId), chosen)

    /** One Individual spot: the left block then the right block, mic held still between them; see [measureSpot]. */
    class SidePair(val left: PositionResult, val right: PositionResult)

    /**
     * Individual sessions: one spot = [measureSpot] on the left side, then on the right side (the other side silent: the -L / -R test
     * sounds), each with its own sweeps, outlier rule, capture checks and redo. [compressionCheckSides] are the sides whose compression check
     * runs in this spot (the first spot: both, left then right, mic untouched). [beforeSide] is called before each block (e.g. "Right side next").
     */
    fun measureSpotSides(
        playerId: String, name: String, isMlp: Boolean, n: Int, cal: MicCal?, nudgePauseMs: Long,
        compressionCheckSides: Set<Side> = emptySet(), fitRangeHz: Pair<Double, Double> = 20.0 to 20_000.0, pipeline: Boolean = true,
        beforeSide: (Side) -> Unit = {},
    ): SidePair = stimuli.measuring {   // one measurement: the service stays between the two sides
        val out = HashMap<Side, PositionResult>()
        for (side in Side.entries) {
            beforeSide(side)
            progress("$name: ${side.word.lowercase()} side${if (side == Side.L) " first, then the right" else ""} (the other side is silent)")
            out[side] = measureSpot(playerId, name, isMlp, n, cal, nudgePauseMs, compressionCheck = side in compressionCheckSides, fitRangeHz = fitRangeHz, pipeline = pipeline, side = side)
        }
        SidePair(out[Side.L]!!, out[Side.R]!!)
    }

    /**
     * The user's answer to the rate question (or their choice of another rate). Allowed until the first capture of the session.
     * @throws IllegalStateException after the first capture.
     */
    fun choosePlaybackRate(rate: Int): RatePick {
        check(!rateLocked) { "This session is already measured at ${NativeRate.khz(stimuli.playRate)}; start a new session to use another rate." }
        val p = ratePick
        val r = p?.confirmed(rate) ?: RatePick(rate, false, "chosen by you (${NativeRate.khz(rate)})", null, emptyList(), emptyList(), PlayerRates(null, app.roomeq.android.ma.RatesSource.NOT_REPORTED), true)
        ratePick = r
        stimuli.useRate(rate)
        progress("Test sounds at ${NativeRate.khz(rate)}: ${r.reason}")
        return r
    }

    fun cancel() { current.cancelled = true }
    private fun checkCancel() { if (token().cancelled) throw MeasurementCancelled() }

    // ---------------------------------------------------------------- the wait before a repeat at the end of a spot

    private val readyGate = AtomicReference<CountDownLatch?>(null)

    /** Test hook: called on the measuring thread once a wait has begun; a test taps [ready] from here. */
    @Volatile internal var onWaitingForReady: () -> Unit = {}

    /** True while a repeat at the end of a spot waits for [ready] (the tests read it; the screen goes by the progress messages). */
    internal val waitingForReady: Boolean get() = readyGate.get() != null

    /** The user's tap: starts the repeat that waits. False, and nothing happens, when none waits (a second tap, a late one). */
    fun ready(): Boolean {
        val tap = readyGate.getAndSet(null) ?: return false
        tap.countDown()
        return true
    }

    /**
     * A sweep that is repeated after all the others: the user may have left the spot, so it waits, with no time limit, for [ready].
     * Meanwhile nothing is held: the test-sound server is closed and the foreground service let go ([SoundServing.idle]) and the
     * microphone is closed ([AudioInput.release]). The mic is open again when this returns; the server opens itself for the repeat.
     * Returns how long the tap took (ms).
     */
    private fun awaitReady(name: String, sweep: String): Long {
        val tap = CountDownLatch(1)
        val t0 = System.nanoTime()
        var tapped = false
        checkMic()   // lost while the sweeps were analyzed: no tap is asked for
        try {
            input.release()
            stimuli.idle("waiting for Ready") {
                readyGate.set(tap)   // before the line below: the screen offers Ready from it on
                progress("$name: waiting for Ready before sweep $sweep is measured again")
                onWaitingForReady()
                while (!tap.await(100, TimeUnit.MILLISECONDS)) checkCancel()
                checkCancel()
            }
            tapped = true
        } finally {
            readyGate.set(null)
            // stopped: the mic goes back to how it was, for the next spot. Best effort, the stop is what is reported
            if (!tapped) runCatching { input.reopen() }.onFailure { micWasLost = true; progress("$name: the microphone was not opened again: ${it.message}") }
        }
        try { input.reopen() } catch (e: MicReopenException) {
            micWasLost = true
            input.chosen?.takeIf { !input.chosenConnected }?.let { micLost(it, "not there after the wait") }
            throw e
        }
        return (System.nanoTime() - t0) / 1_000_000
    }

    /** What the DSP config of the last capture read as (preset id aside). */
    @Volatile private var captureDspKey: String? = null

    private fun dspKey(config: JsonObject) = JsonCanon.digest(config, setOf("preset_id"))

    // ---------------------------------------------------------------- the microphone the sweeps are recorded from

    /** True while a capture runs under [micWatched]: its waits then look at the microphone ([lookAtMic]). */
    private var watchingMic = false
    private var micLookedAt = 0L
    /** The chosen mic's key, once the phone has named it as the input it records from. */
    private var namedMic: String? = null
    private var unnamedMicLogged = false
    @Volatile private var micWasLost = false

    /**
     * Throws [MicLostException] unless the recording still comes from the chosen microphone. A phone that has never named its input
     * is believed as long as the mic is listed (one log line); one that named it and then names none has lost it.
     */
    private fun checkMic() {
        val want = input.chosen ?: return
        val from = input.routed
        if (from != null) {
            if (from.key != want.key) micLost(want, "the phone records from ${from.text}")
            if (from.id == want.id && !input.chosenConnected) micLost(want, "it is not listed any more")
            namedMic = want.key
            return
        }
        if (namedMic == want.key) micLost(want, "the phone no longer says which input it records from")
        if (!input.chosenConnected) micLost(want, "it is not listed any more")
        if (!unnamedMicLogged) {
            unnamedMicLogged = true
            progress("Capture check: the phone does not say which input it records from; measuring goes on without that check")
        }
    }

    private fun micLost(want: InputDeviceId, why: String): Nothing {
        micWasLost = true
        progress("Capture check: ${want.text} is no longer being recorded from ($why); nothing from this measurement is kept")
        val back = if (want.usb || want.type.startsWith("WIRED")) "Plug it back in" else "Disconnect any other microphone"
        throw MicLostException("The phone is no longer recording from the chosen microphone, ${want.shortName}. $back, then press Retry. Nothing from this measurement was kept.")
    }

    /**
     * Runs one capture that records from the chosen mic or is thrown away: checked before it, a few times a second during it and (by
     * the capture itself) at its end. A capture that fails with the mic gone is reported as that, so no redo rule repeats it.
     */
    private fun <T> micWatched(capture: () -> T): T {
        checkMic()
        watchingMic = true
        micLookedAt = clock.nowMs()
        try {
            return capture()
        } catch (e: MeasurementCancelled) {
            throw e
        } catch (e: MicLostException) {
            throw e
        } catch (e: Exception) {
            checkMic()
            throw e
        } finally {
            watchingMic = false
        }
    }

    /** Called from every wait of a capture; listing the phone's inputs costs more than a sample count, a few times a second is enough. */
    private fun lookAtMic() {
        if (!watchingMic) return
        val t = clock.nowMs()
        if (t - micLookedAt >= MIC_LOOK_MS) { micLookedAt = t; checkMic() }
    }

    /** The user starts a measurement again after [MicLostException]: the chosen mic is opened anew when the phone lists it. */
    fun recoverMic() {
        if (micWasLost && input.recover()) { micWasLost = false; namedMic = null }
    }

    // ---------------------------------------------------------------- preflight (before the confirmation dialog)

    /**
     * Right before "play test sounds": makes sure the connection is live (reconnects when it is not), re-reads the player and
     * checks that it can play: available, not grouped or synced, not muted, volume above 0. Powered off or already playing
     * are reported as notes. Plays nothing and writes nothing.
     * @throws PreflightBlockedException (or MaGroupedPlayerException) when a test sound could not be heard.
     */
    fun preflight(playerId: String): PreflightResult {
        beginOp()   // a Stop pressed during an earlier measurement must not abort the next one
        progress("Checking the connection to Music Assistant")
        conn.connected()
        progress("Reading the speaker")
        val p = conn.player(playerId)
        playerName = p.name
        progress(PreflightResult(p, p.volumeText, emptyList()).summary)
        requirePlayable(p)
        requireSessionVolume(p)
        // Repeat one/all loops the sound effect: nothing in Music Assistant exempts it (server queue_loader.py:509-535). Not changed here.
        progress("Reading the queue of ${p.name}")
        requireRepeatOff(p.name, conn.queue(playerId))
        // The test sounds are made at the speaker's own rate, as Music Assistant reports it
        progress("Reading the speaker's sample rates")
        readPlaybackRate(playerId)
        // The phone makes the test sounds (first use per app version and rate) and serves them; a problem (no private network) shows here, before any sound
        progress("Getting the test sounds ready")
        stimuli.prepare()
        val notes = ArrayList<String>()
        if (p.powered == false) notes += "Music Assistant reports ${p.name} as powered off. The test sound is not audible unless it switches on by itself."
        if (p.playbackState == "playing" || p.playbackState == "paused") notes += "${p.name} is ${p.playbackState} right now; playback is stopped and its queue replaced when measuring starts."
        if (p.volumeLevel == null) notes += "Music Assistant did not report a volume for ${p.name}: check it on the speaker before you start."
        return PreflightResult(p, p.volumeText, notes)
    }

    /** Repeat one/all loops the sound effect: nothing in Music Assistant exempts it (server queue_loader.py:509-535). Never changed by this app. */
    private fun requireRepeatOff(speaker: String, queue: JsonObject?) {
        val repeat = (queue?.get("repeat_mode") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
        if (repeat != null && repeat != "off") throw PreflightBlockedException(
            if (repeat == "one" || repeat == "all") "Repeat is on for $speaker in Music Assistant: turn it off and try again"
            else "Repeat is set to '$repeat' for $speaker in Music Assistant, not off: turn it off and try again",
        )
    }

    /**
     * The speaker must be able to play the test sound: available, not grouped, not muted, volume above 0. Used by the preflight and
     * again right before every capture. There is no announcement check: Music Assistant 2.10.14 keeps its "announcement in progress"
     * flag in the server-only `player.extra_data`, which is not on the API (server models/player.py:1458-1466; the API's `extra_data`
     * is an alias of `extra_attributes`). What guards against an announcement is that the queue must take the play command
     * ([awaitPlaying]) and that volume and mute must not change.
     */
    private fun requirePlayable(p: MaPlayer) {
        if (!p.available) throw PreflightBlockedException(
            "${p.name} is not available in Music Assistant (offline?). Switch it on or fix its network connection, then check again.",
        )
        p.requireUngrouped()
        if (p.volumeMuted == true) throw PreflightBlockedException("${p.name} is muted in Music Assistant. Unmute it, then check again.")
        if (p.volumeLevel == 0.0) throw PreflightBlockedException(
            "${p.name}'s volume is 0\u00A0% in Music Assistant. Set the volume you want to measure at (the same for the whole session), then check again.",
        )
    }

    /**
     * The volume the user confirmed when they pressed "Play test sounds" for the first time in this session. Every later preflight
     * and the before-read of every capture compare the speaker with it: positions measured at another volume do not combine, so a
     * change is never redone silently; the message tells the user to set it back or to start a new session. The mute is compared
     * too, by [requirePlayable]: what the user confirmed is never a muted speaker, so a muted one is always a change. Nothing to
     * compare with until [confirmSession] ran, and a volume the speaker did not report then (or does not report now) is no reference.
     */
    @Volatile private var sessionVolume: Double? = null

    /** Called when the user confirms the test sounds (with the [PreflightResult] the confirmation dialog showed): fixes the session's volume. */
    fun confirmSession(pf: PreflightResult) {
        sessionVolume = pf.player.volumeLevel
        progress("Volume for this session: ${DisplayFmt.volume(pf.volumeText)}")
    }

    /** The volume the test sounds were confirmed at, or null while they are not confirmed (the volume control asks differently then). */
    val confirmedVolume: Double? get() = sessionVolume

    /**
     * Sets the speaker's volume (the user's own action from the volume control, never done by the engine by itself). One write,
     * never retried; then Music Assistant is read back until it reports the asked level (up to [waitMs]: a device answers late). If the
     * test sounds were already confirmed, the session's volume becomes what the speaker reports (so the next preflight compares with it),
     * also when that is not what was asked. Plays nothing. The caller must not call it while a capture runs.
     * @throws VolumeNotAppliedException when the speaker does not report the asked level afterwards.
     */
    fun setVolume(playerId: String, level: Int, waitMs: Long = 2_500, pollMs: Long = 250): VolumeChange {
        require(level in 0..100) { "volume must be 0-100" }
        return writeVolume(readForVolumeWrite(playerId), level, waitMs, pollMs)
    }

    /**
     * "Turn down 6 dB" (the compression dialog): about 6 dB below the volume Music Assistant reports NOW, read in this same call, never
     * the one an earlier screen showed. So it can only lower the volume: when the speaker was turned down meanwhile, the result is
     * lower than that, and when it cannot go lower (1 % or less, or not reported) nothing is written ([VolumeNotLowerException]).
     * Also refused when the result would not be below the volume the session was confirmed at (someone raised the speaker meanwhile):
     * the button never leaves the speaker louder than the user agreed to, because the next capture plays with no further ask.
     * The percent-as-amplitude assumption is [VolumeRules.sixDbDown]'s.
     */
    fun turnDownSixDb(playerId: String, waitMs: Long = 2_500, pollMs: Long = 250): VolumeChange {
        val before = readForVolumeWrite(playerId)
        val to = VolumeRules.sixDbDown(before.volumeLevel)
            ?: throw VolumeNotLowerException("${before.name} is at ${DisplayFmt.volume(before.volumeText)} in Music Assistant: it cannot be turned down any further. Nothing was changed and nothing was played.")
        sessionVolume?.let {
            if (to >= it) throw VolumeNotLowerException(
                "${before.name} is at ${DisplayFmt.volume(before.volumeText)} in Music Assistant, so 6\u00A0dB lower would still be above the ${DisplayFmt.volume(Math.round(it).toString())} you confirmed for this session. Nothing was changed and nothing was played. Set it back in Music Assistant, or start a new session.",
            )
        }
        return writeVolume(before, to, waitMs, pollMs)
    }

    private fun readForVolumeWrite(playerId: String): MaPlayer {
        val before = conn.player(playerId)
        playerName = before.name
        before.requireUngrouped()   // MA sends a grouped player's volume command to the whole group
        if (!before.available) throw PreflightBlockedException("${before.name} is not available in Music Assistant: its volume cannot be set.")
        return before
    }

    private fun writeVolume(before: MaPlayer, level: Int, waitMs: Long, pollMs: Long): VolumeChange {
        val playerId = before.playerId
        progress("Setting the volume of ${before.name} to ${DisplayFmt.volume(level.toString())} (was ${DisplayFmt.volume(before.volumeText)})")
        conn.setVolume(playerId, level)
        var now = conn.player(playerId)
        val deadline = System.nanoTime() + waitMs * 1_000_000
        while (now.volumeLevel?.let { Math.round(it) } != level.toLong() && System.nanoTime() < deadline) {
            Thread.sleep(pollMs); now = conn.player(playerId)
        }
        val change = VolumeChange(level, before.volumeLevel, now.volumeLevel)
        val fixed = sessionVolume != null
        if (fixed) sessionVolume = now.volumeLevel ?: sessionVolume
        progress(VolumeRules.logLine(before.name, change, fixed))
        if (!change.applied) throw VolumeNotAppliedException(
            "${before.name} did not take ${DisplayFmt.volume(level.toString())}: Music Assistant now reports ${DisplayFmt.volume(now.volumeText)}. Check it in Music Assistant.", now.volumeLevel, before.name, level,
        )
        return change
    }

    /** Every spot of a session is measured with the same high-pass: it must still be in the speaker's chain, on, with the same values. */
    private fun requireSessionHighPass(name: String, playerId: String, config: JsonObject) {
        val want = sessionHighPass ?: return
        val have = editor.ourHighPass(playerId, config)
        val on = editor.ourHighPassEnabled(playerId, config) == true && (config["enabled"] as? JsonPrimitive)?.booleanOrNull == true
        if (have != want || !on) throw SessionHighPassChangedException(
            "The high-pass on $name is not the one this session is measured with (${want.text()}): " +
                (if (have == null) "it is gone from the chain" else if (have != want) "it is now ${have.text()}" else "it is switched off") +
                ". Every spot must be measured with the same high-pass. Put it back in Music Assistant, or start a new session.",
        )
    }

    private fun requireSessionVolume(p: MaPlayer) {
        val v = sessionVolume ?: return
        val now = p.volumeLevel ?: return
        if (now != v) {
            val was = DisplayFmt.volume(Math.round(v).toString())
            throw SessionVolumeChangedException("The volume changed from $was to ${DisplayFmt.volume(p.volumeText)} since you confirmed it. Set it back to $was and try again, or start a new session.")
        }
    }

    // ---------------------------------------------------------------- preparation

    /**
     * Stop playback, then: RAW -> switch ONLY our parametric_eq filter off (rest of the chain kept); REFINE -> make sure our
     * filter is present and on. Waits [settleMs] afterwards (a DSP save restarts playback on a playing player).
     * If a step after "switch ours off" fails, the switch-off is undone before the error is thrown (so a failed start never
     * leaves this app's EQ off without the session knowing).
     */
    fun prepare(
        playerId: String, kind: MeasureKind, settleMs: Long = 2_000, highPass: HighPass? = null, chainConfirmed: Boolean = false,
        otherEq: OtherEqMode = OtherEqMode.OFF, adoptHighPass: Boolean = false, recordedOtherEq: OtherEqState? = null,
    ): PrepareResult {
        beginOp()
        sessionKind = kind
        sessionHighPass = null
        progress("Reading the speaker")
        val p = conn.player(playerId)
        playerName = p.name
        p.requireUngrouped()
        progress("${p.name}: ${p.playbackState ?: "state unknown"}, volume ${DisplayFmt.volume(p.volumeText)}")
        val wasPlaying = p.playbackState == "playing"
        if (wasPlaying) { progress("Stopping playback on ${p.name}"); conn.stop(playerId) }
        var disabled = false; var reenabled = false
        var switchedOff: List<SwitchedOffFilter> = emptyList()
        try {
            when (kind) {
                MeasureKind.RAW -> {
                    progress("Reading the DSP config of ${p.name}")
                    val plan = requireChainConfirmed(playerId, p.name, highPass, switchOursOff = true, chainConfirmed, otherEq, adoptHighPass, recordedOtherEq)
                    val snapBefore = dsp.lastSnapshot(playerId)
                    val r = try {
                        // ONE write: the high-pass on (when chosen), this app's 10-band EQ off and the other EQ off (when chosen); undo puts the whole previous chain back
                        dsp.setup(playerId, highPass, switchOursOff = true, label = setupLabel(highPass, plan, "raw measurement"), otherEq = otherEq, adoptIndex = adoptIndexFor(playerId, highPass, adoptHighPass))
                    } catch (e: Exception) {
                        // A failed write may still have landed (answer lost, read-back failed). DspService keeps its undo entry only in
                        // that case, so a new entry means: switch this app's EQ back on before the error goes to the user.
                        if (dsp.lastSnapshot(playerId) != snapBefore) {
                            progress("${PrepMessages.SWITCH_OFF_FAILED}${e.javaClass.simpleName}: ${e.message}); it may have been switched off: putting it back")
                            rollBackDisable(playerId, p.name, e)
                        }
                        throw e
                    }
                    disabled = r.edit.changed
                    switchedOff = r.edit.switchedOff
                    progress(
                        if (disabled) "${PrepMessages.SWITCHED_OFF}${p.name} for the raw measurement (other filters ${if (switchedOff.isEmpty()) "kept" else "kept, except the other EQ switched off"})"
                        else "${PrepMessages.NONE_ON}${p.name}: nothing to switch off",
                    )
                }
                MeasureKind.REFINE -> {
                    progress("Reading the DSP config of ${p.name}")
                    // the high-pass of the session first (a write of its own; nothing of the correction filter changes), then the EQ must be on
                    val plan = requireChainConfirmed(playerId, p.name, highPass, switchOursOff = false, chainConfirmed, otherEq, adoptHighPass, recordedOtherEq)
                    // switching this app's fit back on below also switches the whole DSP on when it is off, and with it every other filter in the chain
                    if (!chainConfirmed) refineWakePlan(playerId)?.let { throw HighPassChainNeedsConfirmException(it, p.name) }
                    val hpWrite = dsp.setup(playerId, highPass, switchOursOff = false, label = setupLabel(highPass, plan, "refine measurement"), otherEq = otherEq, adoptIndex = adoptIndexFor(playerId, highPass, adoptHighPass))
                    switchedOff = hpWrite.edit.switchedOff
                    if (hpWrite.edit.changed) progress("${if (highPass != null) "High-pass ${highPass.text()}" else "High-pass removed"}${if (switchedOff.isNotEmpty()) ", other EQ switched off" else ""} written to ${p.name} and read back")
                    val live = conn.getDsp(playerId)
                    val idx = editor.locate(playerId, live)
                        ?: throw MaException("No fit from this app is stored on ${p.name} (or it was edited in Music Assistant). Run a new measurement and Apply first.")
                    val f = editor.filters(live)[idx] as JsonObject
                    val on = (f["enabled"] as? JsonPrimitive)?.booleanOrNull != false && (live["enabled"] as? JsonPrimitive)?.booleanOrNull == true
                    if (!on) {
                        // our filter is found by its fingerprint, so it only holds bands this app wrote; if it does not, it was edited
                        val bands = try { parametricBands(f) } catch (e: UnknownBandException) {
                            throw MaException("This app's fit on ${p.name} holds ${e.message}: it was edited in Music Assistant, so it is treated as yours and left alone. Run a new measurement and Apply to add a new one.")
                        }
                        dsp.applyCorrection(playerId, bands.toOurEq(), "re-enable ours (refine measurement)")
                        reenabled = true
                        progress("${PrepMessages.BACK_ON} measurement")
                    } else progress("${PrepMessages.IS_ON}${p.name}")
                }
            }
            if (settleMs > 0) { progress("Settling for ${DisplayFmt.sec(settleMs / 1000.0)} (a DSP change restarts playback)"); clock.sleep(settleMs) }
            progress("Reading the DSP config after settling")
            val during = conn.getDsp(playerId)
            if (highPass != null) {
                // read-back of the filter itself: it is in the chain, on, with the values chosen
                val now = editor.ourHighPass(playerId, during)
                if (now != highPass || editor.ourHighPassEnabled(playerId, during) != true || (during["enabled"] as? JsonPrimitive)?.booleanOrNull != true)
                    throw MaException("The high-pass on ${p.name} is not what was written (${now?.text() ?: "not in the chain"}). Check the speaker's DSP in Music Assistant.")
            }
            if (otherEq == OtherEqMode.OFF) {
                val still = editor.otherEqFilters(playerId, during).filter { it.enabled }
                if (still.isNotEmpty()) throw MaException("Other EQ is still on for ${p.name} after it was switched off: ${still.joinToString("; ") { it.description }}. Check the speaker's DSP in Music Assistant.")
            }
            sessionHighPass = highPass
            val running = editor.otherEqFilters(playerId, during).filter { it.enabled && (during["enabled"] as? JsonPrimitive)?.booleanOrNull == true }
            sessionOtherEq = OtherEqState(
                otherEq, switchedOff, editor.chainAfter(playerId, during, markOtherEq = true), OtherEq.gainsReported(during),
                kept = if (otherEq == OtherEqMode.KEEP) running.map { it.asRecord() } else emptyList(),
            ).mergedWith(recordedOtherEq?.takeIf { it.mode == otherEq })
            if (highPass != null) progress("High-pass ${highPass.text()} is on for ${p.name} (DSP on, filter in the chain, read back)")
            progress("Other EQ on ${p.name}: ${if (otherEq == OtherEqMode.OFF) "switched off" else "kept"}" + (switchedOff.takeIf { it.isNotEmpty() }?.let { " (${it.joinToString("; ") { f -> f.description }})" } ?: ""))
            return PrepareResult(kind, disabled, reenabled, during, wasPlaying)
        } catch (e: Exception) {
            if (disabled) {
                progress("${PrepMessages.PREPARING_FAILED}${e.javaClass.simpleName}: ${e.message}) after this app's fit was switched off on ${p.name}: switching it back on")
                rollBackDisable(playerId, p.name, e)
            }
            throw e
        }
    }

    /** The chain question for a refine measurement on a speaker whose DSP is off, with this app's fit in it; null when the DSP is on or nothing else would start. */
    private fun refineWakePlan(playerId: String): app.roomeq.android.ma.SetupPlan? {
        val live = conn.getDsp(playerId)
        if ((live["enabled"] as? JsonPrimitive)?.booleanOrNull == true) return null
        val idx = editor.locate(playerId, live) ?: return null
        val eq = runCatching { AppEq.fromFilter(editor.filters(live)[idx] as JsonObject) }.getOrNull() ?: return null
        return ApplyFlow.wakePlan(dsp, playerId, eq)
    }

    private fun setupLabel(hp: HighPass?, plan: app.roomeq.android.ma.SetupPlan, what: String): String {
        val other = if (plan.switchedOff.isNotEmpty()) ", other EQ off" else ""
        return if (what == "raw measurement") (if (hp != null) "high-pass on$other and raw measurement" else if (other.isNotEmpty()) "other EQ off and raw measurement" else "disable ours (raw measurement)")
        else "high-pass$other for $what"
    }

    /** The filter to take over as the app's high-pass when the user allowed it and it is what [hp] asks for; else null. */
    private fun adoptIndexFor(playerId: String, hp: HighPass?, adopt: Boolean): Int? =
        if (adopt && hp != null) dsp.adoptableHighPass(playerId)?.takeIf { it.second == hp }?.first else null

    /**
     * Throws [HighPassChainNeedsConfirmException] (nothing written) when the user has to see the chain first (DSP switched on with other filters, other EQ
     * switched off, a high-pass taken over, gains, notes) and did not confirm. Returns the plan.
     */
    private fun requireChainConfirmed(
        playerId: String, name: String, hp: HighPass?, switchOursOff: Boolean, confirmed: Boolean,
        otherEq: OtherEqMode, adoptHighPass: Boolean, recorded: OtherEqState?,
    ): app.roomeq.android.ma.SetupPlan {
        val plan = planWithStaleNotes(playerId, hp, switchOursOff, otherEq, adoptHighPass, recorded)
        progress("Chain that will run during the measurement: ${plan.chain.joinToString(" > ").ifEmpty { "(DSP off)" }}")
        if (plan.needsConfirm && !confirmed) throw HighPassChainNeedsConfirmException(plan, name)
        return plan
    }

    private fun planWithStaleNotes(
        playerId: String, hp: HighPass?, switchOursOff: Boolean, otherEq: OtherEqMode, adoptHighPass: Boolean, recorded: OtherEqState?,
    ): app.roomeq.android.ma.SetupPlan {
        val plan = dsp.planSetup(playerId, hp, switchOursOff, otherEq, adoptIndexFor(playerId, hp, adoptHighPass))
        val stale = recorded?.let { OtherEqRules.staleNotes(it, dsp.otherEqNow(playerId)) }.orEmpty()
        return if (stale.isEmpty()) plan else plan.copy(notes = plan.notes + stale)
    }

    /** What [prepare] would run: the chain and what else it turns on, read-only. For the confirmation shown before the first measurement. */
    fun planHighPass(playerId: String, kind: MeasureKind, highPass: HighPass?): app.roomeq.android.ma.SetupPlan =
        planSetup(playerId, kind, highPass, OtherEqMode.KEEP, false, null)

    /**
     * What [prepare] would do with the same arguments, read-only: the exact chain that will run, the other EQ switched off or kept, gains, an
     * adoption, notes. With [recordedOtherEq] (what the session being continued or refined saved) a changed other EQ is described in [SetupPlan.notes].
     */
    fun planSetup(playerId: String, kind: MeasureKind, highPass: HighPass?, otherEq: OtherEqMode, adoptHighPass: Boolean, recordedOtherEq: OtherEqState?): app.roomeq.android.ma.SetupPlan =
        planWithStaleNotes(playerId, highPass, kind == MeasureKind.RAW, otherEq, adoptHighPass, recordedOtherEq)

    /** Undo the last 'disable ours' write; if that fails too, throw an error that says how to put it back by hand. */
    private fun rollBackDisable(playerId: String, name: String, cause: Exception) {
        try {
            dsp.undo(playerId)
            progress("This app's fit is switched back on")
        } catch (u: Exception) {
            progress("Could not switch this app's fit back on: ${u.javaClass.simpleName}: ${u.message}")
            throw MaException(
                "Preparing failed (${cause.message}) and this app's fit on $name may still be switched off. " +
                    "Use \"Undo this app's last change\" to put it back.",
                cause = cause,
            ).also { it.addSuppressed(u) }
        }
    }

    // ---------------------------------------------------------------- level check (silent)

    /** Records [seconds] of room noise with nothing playing. */
    fun levelCheck(seconds: Double = 3.0): LevelCheck {
        beginOp()
        analysisStimulus()
        val buf = CaptureBuffer()
        input.start(buf::append)
        progress("Level check: mic started (${DisplayFmt.hz(input.sampleRate.toDouble())}), listening for ${DisplayFmt.sec(seconds)}; no sound is played")
        try { waitSamples(buf, (seconds * input.sampleRate).toInt()) } finally { input.stop() }
        val noise = buf.rmsDb(0, buf.size)
        val w = mutableListOf<String>()
        if (buf.clipped > 0) w += "Input clipped ${buf.clipped} samples with nothing playing: lower the mic gain."
        if (noise > -45.0) w += "Room noise is high (${DisplayFmt.dbfs(noise)}): quiet the room or lower the mic gain."
        if (noise < -120.0) w += "The input is silent (${DisplayFmt.dbfs(noise)}): is the mic connected and selected?"
        return LevelCheck(noise, toDb(buf.peak), buf.clipped, input.sampleRate, w)
    }

    // ---------------------------------------------------------------- sweeps

    class SweepCapture(
        val result: SweepResult, val noiseRmsDbfs: Double, val signalRmsDbfs: Double, val latencyMs: Long,
        /** Set when stopping/clearing the queue after this capture failed: the test sound may still be queued. */
        val cleanupWarning: String? = null,
        /** Harmonic distortion of this sweep (Farina) and the whole silence before its sound. */
        val distortion: DistortionResult? = null,
        val silence: SilentStretch? = null,
        /** How long the analysis of this sweep took (ms of wall time, on the worker that did it). */
        val analysisMs: Long = 0,
        /** How the sweep was placed (timing reference and clock offset, or sound level). */
        val timing: SweepTiming? = null,
    ) {
        /** This capture as a repeat that waited [waitedMs] and was started by the user's tap. */
        fun afterReadyTap(waitedMs: Long) = SweepCapture(
            result, noiseRmsDbfs, signalRmsDbfs, latencyMs, cleanupWarning, distortion, silence, analysisMs, timing?.afterReadyTap(waitedMs),
        )
    }

    /**
     * What one capture leaves behind for the analysis: the recording, the pre-roll and the figures that are cheap to read off the
     * buffer. Everything that decides a redo (volume or mute changed, clipping counted, sound found) has already happened when this exists.
     */
    private class RawCapture(
        /**
         * The whole recording as the mic delivered it (floats). The pre-roll is its first [playAt] samples. Kept as floats until the
         * analysis takes it ([takeRecording]): a capture waiting for the analysis holds 4 bytes per sample instead of 8 + 8 for
         * a double recording and a separate double pre-roll (48 kHz: about 2.7 MB instead of 6.6 MB).
         */
        samples: FloatArray, val noiseRmsDbfs: Double, val signalRmsDbfs: Double, val latencyMs: Long,
        val cleanupWarning: String?, val silentSec: Double, val hasSilentFloor: Boolean,
        /** Timing reference 1 in [rec] (null: not found, the sweep is placed by the sound level), the matched filter's noise RMS. */
        val reference: ReferenceHit? = null, val refNoise: Double = 0.0,
        /** Where the play command was given in [rec] and when the sound was detected by level (ms after it). */
        val playAt: Int = 0, val levelOnsetMs: Double = 0.0,
        /** The sweep and layout at the capture rate the capture was analysed against. */
        val analysis: AnalysisStimulus,
        /** The capture check, and why an earlier capture of this sweep was thrown away (null: it was not). */
        val health: CaptureHealth? = null, val redo: String? = null,
    ) {
        private var samples: FloatArray? = samples

        /** The pre-roll (the first [playAt] samples) in doubles: float to double is exact. */
        @Synchronized fun preRoll(): DoubleArray {
            val s = samples ?: throw IllegalStateException("capture already analyzed")
            return DoubleArray(playAt.coerceIn(0, s.size)) { s[it].toDouble() }
        }

        /**
         * The whole recording in doubles. The floats are dropped here, so a capture is held
         * once while it is analyzed. One call per capture (after [preRoll]).
         */
        @Synchronized fun takeRecording(): DoubleArray {
            val s = samples ?: throw IllegalStateException("capture already analyzed")
            samples = null
            return DoubleArray(s.size) { s[it].toDouble() }
        }
    }

    /**
     * One sweep: record pre-roll noise, play, wait until Music Assistant reports the test sound playing, detect the sound, record the
     * whole sweep plus tail, stop and clear, then analyse (here, on the calling thread: [measureSpot] analyses in the background
     * instead). A broken Music Assistant connection aborts the capture and it is done once more on a fresh connection; so is a
     * capture the speaker changed under (volume, mute). See the class doc.
     */
    fun measureSweep(playerId: String, cal: MicCal?, quiet: Boolean = false): SweepCapture = stimuli.measuring {
        try { analyse("", captureSweep(playerId, StimulusLayout.MONO, quiet), cal, announce = false) } catch (e: CaptureGapException) {
            // The timing references say samples were lost: measure the sweep once more
            progress("Redo sweep: ${e.plainReason}")
            redoReason = e.message
            sleepCancellable(REDO_SETTLE_MS)
            analyse("", captureSweep(playerId, StimulusLayout.MONO, quiet), cal, announce = false)
        }
    }

    private fun captureSweep(playerId: String, side: StimulusLayout, quiet: Boolean): RawCapture =
        withRedo(playerId, if (quiet) "the quieter sweep" else "the sweep") { micWatched { captureRaw(playerId, side, quiet) } }

    /**
     * The played file has a timing reference before and after the sweep (REW's acoustic timing reference, see
     * [app.roomeq.android.core.analysis.ReferencedSweep]). After the sound is detected by level, the capture waits for the reference
     * ("Waiting for the timing reference", like REW's "Waiting for timing reference...") and finds it by matched filter; the recording
     * then runs until the second reference is in. When no reference is found within [REF_WAIT_SEC] of the sound, the sweep is placed by
     * the sound level (logged as such; no clock offset).
     */
    private fun captureRaw(playerId: String, side: StimulusLayout, quiet: Boolean): RawCapture = guarded(playerId) { guard -> stimuli.beginSound().use { _ ->
        val an = analysisStimulus()
        // the URL is taken for this one play: a server that was closed since the last sound opens again with a new port and path
        val url = stimuli.urls(side).let { if (quiet) it.sweepM6 else it.sweep }
        val fs = an.captureRate
        val layout = an.referenced
        val ref = layout.reference
        val buf = CaptureBuffer((fs * (layout.durationSec + 14)).toInt(), input::blockTimeNanos)
        val redo = redoReason; redoReason = null
        val errors0 = input.readErrors
        val player = playerFor(playerId)
        var preEnd: Int
        var onset: Int
        var hit: ReferenceHit? = null
        var refNoise = 0.0
        var cleanupWarning: String? = null
        var stoppedState: String? = null
        val served0 = stimuli.servedCount()
        // heavy work (the analysis of the last sweep) steps back only while a test sound is being sent (StimulusServer), not for
        // the whole capture: a whole-capture window would leave the analysis at background priority most of the time, recordings would queue
        // up behind it and the phone would run out of memory. The serving threads stay at audio priority, above the analysis.
        input.start(buf::append)
        progress("Mic started (${DisplayFmt.hz(fs.toDouble())}); recording ${DisplayFmt.sec(PRE_ROLL_SEC)} of room noise before the sound")
        input.captureThreadText?.let { if (it != loggedCaptureThread) { loggedCaptureThread = it; progress("perf: capture thread $it") } }
        try {
            waitSamples(buf, (PRE_ROLL_SEC * fs).toInt())
            preEnd = buf.size
            val noise = buf.rmsDb(0, preEnd)
            refNoise = TimingReference.noiseLevel(buf.copy(0, preEnd), ref)
            playStimulus(player, url)
            val queue = awaitPlaying(playerId, url, guard)
            checkStream(playerId, url, guard, queue)
            progress("Waiting for the timing reference (${DisplayFmt.hzRange(TimingReference.F1_HZ, TimingReference.F2_HZ)} chirp)")
            // The search starts at the end of the pre-roll and is not tied to the level onset: a room noise 10 dB above the
            // pre-roll cannot trip the onset before the sound started and close the window before the chirp arrived. It stops when the
            // chirp is found (a whole chirp, scored on its own thresholds) or REF_SEARCH_SEC after the play command.
            val searchEnd = preEnd + (REF_SEARCH_SEC * fs).toInt()
            while (true) {
                waitSamples(buf, minOf(buf.size + fs / 2, searchEnd))
                val h = buf.copy().let { snap -> TimingReference.detect(snap, preEnd, snap.size - ref.size, ref, refNoise) }
                if (h != null) { hit = h; break }
                if (buf.size >= searchEnd) break
            }
            // the level onset only places the sweep when no chirp was found (and times the "sound detected" line)
            onset = waitForOnset(buf, preEnd, noise)
            val end = if (hit != null) {
                progress("Timing reference found ${DisplayFmt.ms((hit.position - preEnd) * 1000.0 / fs)} after the play command (${DisplayFmt.dbWhole(hit.scoreDb)} above the room noise)")
                (hit.position + layout.spacing * (1 + TimingReference.MAX_PPM * 1e-6) + ref.size + CAPTURE_TAIL_SEC * fs).toInt()
            } else {
                progress(
                    "Timing reference not found within ${DisplayFmt.sec(REF_SEARCH_SEC)} of the play command: placing the sweep by the sound level instead " +
                        "(less exact; clock offset not measured). Check that the speaker plays ${DisplayFmt.hzRange(TimingReference.F1_HZ, TimingReference.F2_HZ)}.",
                )
                onset + ((layout.durationSec + 1.0) * fs).toInt()
            }
            hit?.let { h ->
                // only while the closing reference is still well away: a normal end also reads paused, then idle, and Music
                // Assistant may say so before the last of the sound has reached the mic
                val watchUntil = minOf(end, (h.position + layout.spacing - STATE_END_MARGIN_SEC * fs).toInt())
                val watch = PlaybackWatch(playerId)
                // a first "not playing" just before that point still gets its second read: the stream check can leave little time
                while (stoppedState == null && (buf.size < watchUntil || watch.unconfirmed)) {
                    waitSamples(buf, minOf(buf.size + fs / 2, end))
                    stoppedState = watch.stopped()
                }
                stoppedState?.let { progress("Music Assistant reports ${playerName ?: playerId} $it ${DisplayFmt.sec((buf.size - h.position) / fs)} after the first timing reference, before the sweep can have ended: stopping the recording") }
            }
            if (stoppedState == null) waitSamples(buf, end)
            progress("Capture done: ${DisplayFmt.sec(buf.size.toDouble() / fs)} recorded")
            guard.observe(conn.player(playerId), "after the capture")
        } finally {
            input.stop()
            cleanupWarning = stopAndClear(player)
        }
        checkMic()   // once more before the recording is used
        guard.disturbance?.let { throw CaptureDisturbedException(it) }
        // How the phone delivered this test sound (a warning when it was sent slower than it plays)
        stimuli.servedSince(served0).forEach { st ->
            progress(st.text())
            if (st.slowerThanRealTime) { progress("Warning: ${st.warning()}"); cleanupWarning = listOfNotNull(cleanupWarning, st.warning().replaceFirstChar { it.uppercase() } + ".").joinToString(" ") }
        }
        // The capture check: no sweep is analysed from a recording that lost samples
        val health = buf.health(fs).withReadErrors(input.readErrors - errors0)
        progress("Capture check: ${health.text(fs)}" + (if (health.maxStallMs > 250) "; longest wait for the mic ${DisplayFmt.ms(health.maxStallMs)}" else ""))
        if (!health.ok) throw health.toException(fs)
        // The opening reference was heard and the closing one was not: the speaker stopped on the way. A speaker that plays neither
        // (no highs) is placed by the sound level as before and is not judged here.
        hit?.let { h ->
            if (stoppedState != null) throw CaptureCutShortException()
            if (!closingReferenceHeard(buf, h, layout, refNoise)) {
                progress("Capture check: the first timing reference was heard and the closing one was not")
                throw CaptureCutShortException()
            }
        }
        rateLocked = true   // a capture at this rate is kept: the session stays at it
        // one float copy (the pre-roll is its first preEnd samples); the analysis makes the doubles when it starts
        val rec = buf.copyFloats()
        val h = hit
        val soundAt = h?.position?.toInt() ?: onset
        val end = soundAt - fs / 10
        // the broadband sweep level: from the sweep (after its own pre-silence) to the end of its post-silence when the reference placed it
        val sweepFrom = if (h != null) (h.position + layout.segmentOffset + layout.sweep.preSamples).toInt() else onset
        val sweepTo = if (h != null) sweepFrom + layout.sweep.sweepSamples + layout.sweep.postSamples else rec.size
        RawCapture(
            rec, buf.rmsDb(0, preEnd), buf.rmsDb(sweepFrom, sweepTo), ((soundAt - preEnd).toLong() * 1000) / fs, cleanupWarning,
            maxOf(0, end).toDouble() / fs, end >= fs / 4, h, refNoise, preEnd, (onset - preEnd) * 1000.0 / fs, an, health, redo,
        )
    } }

    /**
     * Whether the closing timing reference is where the file puts it after [first]. The window is wider than the clock estimate's
     * (±[CLOSING_WINDOW_SEC] more): this only asks whether the speaker got to the end of the file, the analysis measures the spacing.
     */
    private fun closingReferenceHeard(buf: CaptureBuffer, first: ReferenceHit, layout: ReferencedSweep, noiseRms: Double): Boolean {
        val margin = (layout.spacing * TimingReference.MAX_PPM * 1e-6 + CLOSING_WINDOW_SEC * layout.sampleRate).toInt()
        val expected = first.position.toInt() + layout.spacing
        val from = expected - margin
        if (from < 0 || from >= buf.size) return false
        val seg = buf.copy(from, expected + margin + layout.reference.size)
        return TimingReference.detect(seg, 0, 2 * margin + 1, layout.reference, noiseRms) != null
    }

    /**
     * Music Assistant's state of the speaker while a test sound should still be playing. Two reads in a row have to say it is not
     * playing; [stopped] then gives that state.
     */
    private inner class PlaybackWatch(private val playerId: String) {
        private var seen = 0
        val unconfirmed: Boolean get() = seen == 1
        fun stopped(): String? {
            val state = conn.player(playerId).playbackState
            seen = if (state == "paused" || state == "idle" || state == "stopped") seen + 1 else 0
            return if (seen >= 2) state else null
        }
    }

    /** Why the next capture is a redo (set where a capture is thrown away, read by the capture that replaces it). */
    @Volatile private var redoReason: String? = null
    @Volatile private var loggedCaptureThread: String? = null

    /** The clock offsets (ppm) of this session's sweeps so far, for the outlier check in [analyse]. */
    private val sessionPpm = java.util.Collections.synchronizedList(ArrayList<Double>())

    /** A sweep's clock offset that says samples were lost or added between its timing references, or null when it is in line. */
    private fun ppmOutlier(ppm: Double, recordingComplete: Boolean): String? {
        // The recording's own check found no gap, so the offset is not blamed on the recording
        val cause = if (recordingComplete) "the capture check saw no gap (it cannot see a loss under 5\u00A0ms) and two ways of measuring the spacing agree, so samples were probably lost or added between the references, in the recording or in the speaker's stream" else "samples were probably lost during the sweep"
        if (kotlin.math.abs(ppm) > CHIRP_PPM_LIMIT) return "the timing references measured a clock offset of ${DisplayFmt.ppm(ppm)}, more than ${CHIRP_PPM_LIMIT.toInt()}\u00A0ppm: $cause"
        val seen = synchronized(sessionPpm) { sessionPpm.sorted() }
        if (seen.size < 2) return null
        val med = if (seen.size % 2 == 1) seen[seen.size / 2] else (seen[seen.size / 2 - 1] + seen[seen.size / 2]) / 2
        if (kotlin.math.abs(ppm - med) > CHIRP_PPM_DEVIATION) return "the timing references measured a clock offset of ${DisplayFmt.ppm(ppm)}, ${DisplayFmt.ppm(kotlin.math.abs(ppm - med)).removePrefix("+")} away from this session's other sweeps (median ${DisplayFmt.ppm(med)}): $cause"
        return null
    }

    /**
     * The analysis of one capture (deconvolution, response, SNR, distortion): the slow part of a sweep (about 3 s on a desktop JVM,
     * over 20 s on the phone). The whole silence before the sound is stored with the SNR's own noise floor (the 3 s pre-roll through the
     * same analysis, mic calibration subtracted): the whole silence is not deconvolved a second time for a floor over the longer stretch.
     * [label] names the sweep in the log ("2", "1b"); blank outside a spot.
     */
    private fun analyse(label: String, raw: RawCapture, cal: MicCal?, announce: Boolean = true, spotName: String = ""): SweepCapture {
        val prefix = if (spotName.isEmpty()) "" else "$spotName: "
        if (announce) progress("${prefix}analyzing sweep $label")
        beforeAnalysis(label)
        checkCancel()
        val t0 = System.nanoTime()
        // Cut the sweep's stretch out at the reference (same t=0 for every sweep) and undo the clock offset; else as before
        // Everything at the capture rate (the sweep built at that rate when the speaker plays another, see StimulusSpec.analysisSweep)
        val fs = raw.analysis.captureRate
        // the doubles are made here, one capture at a time (the captures waiting for the analysis stay floats)
        val pre = raw.preRoll()
        var whole: DoubleArray? = raw.takeRecording()
        val complete = raw.health?.let { it.gapCount == 0 && it.samplesGot >= it.samplesExpected } == true
        val (rec, timing) = raw.reference?.let { hit ->
            val layout = raw.analysis.referenced
            val clk = TimingReference.measureClock(whole!!, layout, hit, raw.refNoise)
            // A clock offset far from the session's others is only taken for lost samples when the capture check agrees. A complete
            // recording first gets the spacing of the two references measured a second way (their first arrivals, which a reflection that
            // is stronger in one reference than in the other cannot move); when the two ways disagree, the cross-correlation is
            // unreliable: the first arrivals' offset is used when it is in line with the session, and the sweep is not redone for it.
            var ratio: Double? = null; var note: String? = null
            if (clk != null && complete && ppmOutlier(clk.ppm, false) != null) {
                val fa = clk.firstArrivalSpacing
                if (fa != null && kotlin.math.abs(fa - clk.spacing) > TimingReference.SPACING_AGREE_SAMPLES) {
                    val alt = clk.firstArrivalPpm!!
                    if (ppmOutlier(alt, false) == null) {
                        ratio = 1.0 + alt * 1e-6
                        note = "timing reference unreliable: the cross-correlation of the two references gave ${DisplayFmt.ppm(clk.ppm)} but the capture is complete (${raw.health?.text(fs)}) and their first arrivals give ${DisplayFmt.ppm(alt)}; used ${DisplayFmt.ppm(alt)}"
                    }
                }
            }
            val al = TimingReference.alignWith(whole!!, layout, hit, clk, ratioOverride = ratio)
            val ppm = ratio?.let { (it - 1.0) * 1e6 } ?: clk?.ppm
            note?.let { progress("${prefix}sweep $label: $it") }
            al.segment to SweepTiming(label, SweepTiming.REFERENCE, (al.first.position - raw.playAt) * 1000.0 / fs, hit.scoreDb, ppm, al.corrected, clk?.second?.scoreDb, timingNote = note)
        } ?: (whole!! to SweepTiming(label, SweepTiming.LEVEL, raw.levelOnsetMs))
        @Suppress("UNUSED_VALUE")
        whole = null   // with a timing reference only the aligned segment is analyzed: the whole recording can go now
        progress(if (label.isEmpty()) "Timing reference: ${timing.text()}" else "${prefix}timing of sweep $label: ${timing.text()}")
        // A clock offset far from the rest of the session means samples were lost or added between the references: redo the sweep.
        // The numbers go to the event log as a capture-check line (the banner does not show it) and with the exception (the exported redo
        // reason); the lines the screen shows use the exception's plain reason.
        timing.ppm?.let { ppm -> ppmOutlier(ppm, complete)?.let { why -> progress("Capture check: ${prefix}sweep $label: $why"); throw CaptureGapException(why, CaptureGapFacts.CLOCK_OFFSET) } }
        val a = Deconvolve.analyse(rec, raw.analysis.sweep, pre, cal)
        val grid = a.result.response.freqHz
        val floor = if (raw.hasSilentFloor) a.noiseSmoothedDb?.let { n -> DoubleArray(grid.size) { n[it] - (cal?.dbAt(grid[it]) ?: 0.0) } } else null
        val ms = (System.nanoTime() - t0) / 1_000_000
        if (announce) progress("${prefix}analyzed sweep $label in ${DisplayFmt.sec(ms / 1000.0)}")
        // Per-sweep timing for comparing phone runs (the session log goes into the export)
        progress("perf: ${prefix}sweep ${label.ifEmpty { "-" }} analysis $ms ms on ${ThreadInfo.current()}; ${heapText()}")
        timing.ppm?.let { sessionPpm += it }
        val t = raw.health?.let { timing.withCapture(it, raw.redo) } ?: timing
        return SweepCapture(a.result, raw.noiseRmsDbfs, raw.signalRmsDbfs, raw.latencyMs, raw.cleanupWarning, a.distortion, SilentStretch(raw.silentSec, floor), ms, t)
    }

    /** Test hook: called on the thread that analyses, at the start of every sweep's analysis (label "1", "1b", "2" ...). May throw. */
    @Volatile internal var beforeAnalysis: (String) -> Unit = {}

    /** Test hook: how many analysis workers are alive. */
    internal fun liveWorkers(): Int = HeapReport.analysisThreads()

    @Volatile private var currentWorker: AnalysisWorker? = null

    /** For the heap report: recordings waiting for the analysis and analysis threads alive. */
    fun memoryText(): String = "${currentWorker?.waiting() ?: 0} recordings waiting for the analysis, ${liveWorkers()} analysis threads"

    /**
     * A spot that was stopped or failed leaves its running analysis to finish by itself (core code cannot be interrupted),
     * 20 s or more on a phone, with its 60-120 MB of work arrays. A new spot started at once (Retry) would run its own analysis next to
     * it. Wait (cancellable, at most [EARLIER_ANALYSIS_WAIT_MS]) until it has ended.
     */
    private fun awaitEarlierAnalysis(name: String) {
        if (liveWorkers() == 0) return
        val t0 = clock.nowMs()
        var said = false
        while (liveWorkers() > 0 && clock.nowMs() - t0 < EARLIER_ANALYSIS_WAIT_MS) {
            checkCancel()
            if (!said && clock.nowMs() - t0 >= 500) { said = true; progress("$name: waiting for the analysis of the stopped spot to end before measuring") }
            clock.sleep(100)
        }
    }

    private enum class Role { NORMAL, REPEAT, QUIET }
    private class Step(val label: String, val role: Role)

    /** One sweep of a spot: its capture is being analyzed (or was) on the worker. The future may complete with an exception. */
    private class Job(val step: Step, val future: Future<SweepCapture>)

    /** The single background thread that analyses captures of a spot, one at a time, in the order they were taken. */
    private class AnalysisWorker {
        private val pending = AtomicInteger()
        private val pool = Executors.newSingleThreadExecutor { r ->
            // At a fixed normal priority the analysis of the last sweep would compete on equal terms with the threads that serve the
            // next test sound over http (also nice 0), and the speaker's stream would run late. So it is a "heavy" thread of
            // [Scheduling]: background priority while a test sound is being sent, normal priority otherwise. Every capture is still checked for lost samples (CaptureHealth).
            lateinit var th: Thread
            th = Thread({ try { r.run() } finally { Fft.releaseScratch(); Scheduling.unregisterHeavy(th) } }, WORKER_PREFIX + seq.incrementAndGet()).apply { isDaemon = true }
            Scheduling.registerHeavy(th)
            th
        }
        /** captures handed over whose analysis has not started yet (each holds its recording). */
        private val waiting = AtomicInteger()
        fun submit(task: Callable<SweepCapture>): Future<SweepCapture> {
            pending.incrementAndGet(); waiting.incrementAndGet()
            return pool.submit(Callable { waiting.decrementAndGet(); try { task.call() } finally { pending.decrementAndGet() } })
        }
        fun idle() = pending.get() == 0
        fun waiting() = waiting.get()
        /** Drops what has not started; the analysis running now ends by itself (core code cannot be interrupted) and the thread goes with it. */
        fun shutdown() { pool.shutdownNow(); waiting.set(0) }
        companion object { val seq = AtomicInteger() }
    }

    /**
     * Waits for one analysis, watching the cancel flag. A failed analysis (anything but a cancel or an Error) comes back as a failure so
     * the caller can measure that sweep again; a cancel ends the measurement.
     */
    private fun await(f: Future<SweepCapture>): Result<SweepCapture> {
        while (true) {
            checkCancel()
            try { return Result.success(f.get(100, TimeUnit.MILLISECONDS)) }
            catch (e: TimeoutException) { /* still busy */ }
            catch (e: CancellationException) { throw MeasurementCancelled() }
            catch (e: ExecutionException) {
                val c = e.cause ?: e
                if (c is MeasurementCancelled) throw c
                if (c is Error) throw c
                return Result.failure(c)
            }
        }
    }

    /**
     * A spot: [n] sweeps with a pause between them for nudging the mic; power-averaged by core SpotAverage.
     *
     * With [compressionCheck] (the session's first spot, RAW measurements only) the first three sweeps play back to back with the mic
     * held still: sweep 1 (full level, also the first sweep of the spot), sweep 1b (full level again: the repeat reference) and sweep
     * 1c (6 dB quieter); only then come the nudges and sweeps 2 to n. 1b and 1c are not averaged; [CompressionCheck.judge] decides from
     * the three. A Refine measurement runs with this app's EQ on, so the check is skipped there and nothing extra is written to Music Assistant.
     *
     * Each capture is analyzed on a background worker, one at a time, while the nudge countdown and the next sweep go on. Only
     * the checks that decide a redo run before that (speaker volume and mute, queue, sound found, all inside the capture; clipping is
     * counted by the analysis and only warns). The spot's results are gathered when its last sweep is done ("analyzing spot" is logged only
     * if the worker is still busy then). A sweep whose analysis fails is measured once more, as one more step at the end of the spot; the
     * user may have left the spot by then, so that repeat waits, with no time limit, for [ready].
     * [pipeline] false analyses on this thread right after each capture (tests and timing).
     * The per-frequency SNR takes the place of a broadband "only X dB above room noise" warning (see SpotQuality); the broadband
     * figures stay in the export.
     */
    fun measureSpot(
        playerId: String, name0: String, isMlp: Boolean, n: Int, cal: MicCal?, nudgePauseMs: Long,
        compressionCheck: Boolean = false, fitRangeHz: Pair<Double, Double> = 20.0 to 20_000.0, pipeline: Boolean = true,
        /** Individual: the side this spot block measures (its test sounds play only that side); null = mono / both sides. */
        side: Side? = null,
    ): PositionResult = stimuli.measuring { spotBlock(playerId, name0, isMlp, n, cal, nudgePauseMs, compressionCheck, fitRangeHz, pipeline, side) }

    private fun spotBlock(
        playerId: String, name0: String, isMlp: Boolean, n: Int, cal: MicCal?, nudgePauseMs: Long,
        compressionCheck: Boolean, fitRangeHz: Pair<Double, Double>, pipeline: Boolean, side: Side?,
    ): PositionResult {
        opToken.set(current)   // a spot block belongs to the operation that is current when it starts
        // The progress lines say the side ("Spot 2 · Left: sweep 2 of 3"); the position keeps the spot's own name and its side
        val name = if (side == null) name0 else "$name0 \u00B7 ${side.word}"
        val layout = side?.layout ?: StimulusLayout.MONO
        stimuli.prepare(layout)   // the files now, and no private network shows before any sound; each capture takes its own URL
        val check = compressionCheck && sessionKind != MeasureKind.REFINE
        val steps = ArrayList<Step>()
        steps += Step("1", Role.NORMAL)
        if (check) { steps += Step("1b", Role.REPEAT); steps += Step("1c", Role.QUIET) }
        for (i in 2..n) steps += Step("$i", Role.NORMAL)
        if (pipeline) awaitEarlierAnalysis(name)
        val worker = if (pipeline) AnalysisWorker() else null
        currentWorker = worker
        val jobs = ArrayList<Job>()
        try {
            if (compressionCheck && !check) progress("$name: ${CompressionResult.SKIPPED_TEXT}")
            if (check) progress("$name: hold the mic still for the next 3 sweeps (about ${holdSeconds()}\u00A0s)")
            fun submit(s: Step, raw: RawCapture): Job {
                val tok = token()
                val task = Callable { opToken.set(tok); analyse(s.label, raw, cal, spotName = name) }
                if (worker != null) return Job(s, worker.submit(task))
                // no worker: analyse right here, and keep the outcome like a worker would
                val f = CompletableFuture<SweepCapture>()
                try { f.complete(task.call()) } catch (e: MeasurementCancelled) { throw e } catch (e: Exception) { f.completeExceptionally(e) }
                return Job(s, f)
            }
            fun capture(s: Step, holdStill: Boolean = false): RawCapture {
                checkCancel()
                // at most MAX_WAITING_CAPTURES recordings wait for the analysis (queueing every sweep of a spot behind a slow
                // analysis ran the phone out of memory). Never inside the hold-still group (1, 1b, 1c), whose sweeps must follow at once.
                if (worker != null && !holdStill) awaitBacklog(worker, name)
                progress(when (s.role) {
                    Role.NORMAL -> "$name: sweep ${s.label} of $n"
                    Role.REPEAT -> "$name: sweep 1b - the same again at full level, mic not moved (repeat reference)"
                    Role.QUIET -> "$name: sweep 1c - ${DisplayFmt.dbWhole(6.0)} quieter, mic not moved"
                })
                return captureSweep(playerId, layout, s.role == Role.QUIET)
            }
            for ((k, s) in steps.withIndex()) {
                jobs += submit(s, capture(s, holdStill = check && (s.label == "1b" || s.label == "1c")))
                if (k + 1 >= steps.size) break
                // no nudge inside the hold-still group (1, 1b, 1c); one after it and between the normal sweeps
                if (!(check && (s.label == "1" || s.label == "1b"))) nudgePause(name, nudgePauseMs)
            }
            if (worker != null && !worker.idle()) progress("$name: analyzing spot\u2026")
            val results = arrayOfNulls<SweepCapture>(jobs.size)
            val why = arrayOfNulls<String>(jobs.size)       // the failure as the log and the exported redo reason keep it
            val whyShown = arrayOfNulls<String>(jobs.size)  // the same as the screen shows it: a capture gap in plain words, no counts
            for ((j, job) in jobs.withIndex()) await(job.future).fold({ results[j] = it }, {
                why[j] = "${it.javaClass.simpleName}: ${it.message}"
                whyShown[j] = if (it is CaptureGapException) it.plainReason else why[j]
            })
            val extra = LinkedHashMap<String, Long>()
            val redone = HashSet<String>()
            for ((j, job) in jobs.withIndex()) {
                if (results[j] != null) continue
                val s = job.step
                progress("$name: analyzing sweep ${s.label} failed (${whyShown[j]})")
                if (s.role != Role.NORMAL) continue   // 1b / 1c: the compression check is not judged; the spot does not need them
                val waitedMs = awaitReady(name, s.label)
                progress("$name: Ready tapped after ${waitedMs / 1000}\u00A0s; hold the mic still, sweep ${s.label} is measured again in ${READY_SETTLE_MS / 1000}\u00A0s")
                sleepCancellable(READY_SETTLE_MS)   // the tap itself must not be recorded
                // the capture checks volume, mute, repeat and high-pass and reconnects like any other; the rest of the DSP config is compared here
                val earlier = captureDspKey
                if (earlier != null && dspKey(conn.getDsp(playerId)) != earlier) throw SessionDspChangedException(
                    "The EQ or DSP settings of ${playerName ?: playerId} were changed in Music Assistant while the app waited for Ready, so the repeat would not match the other sweeps. Put them back and measure the spot again.",
                )
                progress("$name: redo sweep ${s.label} of $n")
                redoReason = why[j]
                val rs = Step("${s.label} (redo)", Role.NORMAL)
                val again = submit(rs, capture(Step(s.label, Role.NORMAL)))
                val r = await(again.future).getOrElse { throw IllegalStateException("Sweep ${s.label} could not be analyzed, twice: ${it.javaClass.simpleName}: ${it.message}", it) }
                results[j] = r.afterReadyTap(waitedMs); extra[rs.label] = r.analysisMs; redone += s.label
            }
            return assemble(name, isMlp, n, compressionCheck, check, jobs, results, redone, extra, fitRangeHz).let { if (side == null) it else it.copy(name = name0, side = side) }
        } catch (e: MeasurementCancelled) {
            if (check) logCompressionBeforeStop(name, jobs, fitRangeHz)
            throw e
        } finally {
            worker?.shutdown()
            currentWorker = null
            // the FFT tables and the inverse-filter spectra are rebuilt on the next spot's first sweep (same values): between
            // spots, and after the session, they do not hold 20-60 MB
            Fft.releaseCaches()
        }
    }

    /** the Java heap in use (garbage not yet collected included) and its limit, for the perf lines of the session log. */
    private fun heapText(): String {
        val rt = Runtime.getRuntime()
        return "Java heap ${(rt.totalMemory() - rt.freeMemory()) / 1_048_576} of ${rt.maxMemory() / 1_048_576}\u00A0MB in use"
    }

    /** waits (cancellable) until fewer than [MAX_WAITING_CAPTURES] recordings wait for [worker]; says so in the log once. */
    private fun awaitBacklog(worker: AnalysisWorker, name: String) {
        if (worker.waiting() < MAX_WAITING_CAPTURES) return
        progress("$name: waiting for the analysis to catch up (${worker.waiting()} sweeps waiting) before the next sweep")
        val t0 = System.nanoTime()
        while (worker.waiting() >= MAX_WAITING_CAPTURES) { checkCancel(); Thread.sleep(50) }
        progress("perf: $name: waited ${(System.nanoTime() - t0) / 1_000_000}\u00A0ms for the analysis")
    }

    /**
     * A spot stopped after the compression check's three sweeps (1, 1b, 1c) were captured would lose that result with the
     * spot. Judge it from the analyses that finished and write it to the event log (it goes into the saved session's log and the
     * export). Best effort: nothing is judged when a sweep was not analyzed before the stop. Never throws.
     */
    private fun logCompressionBeforeStop(name: String, jobs: List<Job>, fitRangeHz: Pair<Double, Double>) {
        try {
            // The worker logs "analyzed sweep ..." just before it returns the result and completes the future, so a stop that comes
            // right after that line can reach here a few microseconds early: give an analysis that is already under way a short grace
            // (1.5 s) instead of judging it "not analyzed". Never waits for a sweep whose analysis has not started.
            fun done(label: String) = jobs.firstOrNull { it.step.label == label }?.future?.takeIf { !it.isCancelled }
                ?.let { f -> runCatching { if (f.isDone) f.get() else f.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull() }
            val first = done("1"); val repeat = done("1b"); val quiet = done("1c")
            if (first == null || repeat == null || quiet == null) {
                if (jobs.any { it.step.label == "1c" }) progress("$name: stopped; the compression check's sweeps were captured but not all analyzed, so compression was not judged")
                return
            }
            val r1 = first.result.response
            val c = CompressionCheck.judge(r1, repeat.result.response, quiet.result.response, fitRangeHz.first, fitRangeHz.second, range = UsableRange.find(r1.freqHz, r1.levelDb))
            progress("$name: stopped; the compression check had finished: ${c.logText()}")
        } catch (_: Exception) { /* a log line only */ }
    }

    private fun assemble(
        name: String, isMlp: Boolean, n: Int, wanted: Boolean, check: Boolean, jobs: List<Job>, results: Array<SweepCapture?>,
        redone: Set<String>, extra: Map<String, Long>, fitRangeHz: Pair<Double, Double>,
    ): PositionResult {
        val normal = jobs.indices.filter { jobs[it].step.role == Role.NORMAL }
        val caps = normal.map { results[it]!! }
        fun byRole(r: Role) = jobs.indices.firstOrNull { jobs[it].step.role == r }?.let { results[it] }
        val repeat = byRole(Role.REPEAT); val quiet = byRole(Role.QUIET)
        val spot = SpotAverage.average(caps.map { it.result })
        val warnings = spot.warnings.toMutableList()
        warnings += (caps + listOfNotNull(repeat, quiet)).mapNotNull { it.cleanupWarning }.distinct()
        val clipped = caps.sumOf { it.result.clippedSamples }
        if (clipped > 0) warnings += "The mic clipped ($clipped samples) in this spot: lower the volume or the mic gain and measure the spot again."
        val dist = spot.usedIndices.mapNotNull { caps[it].distortion }.takeIf { it.isNotEmpty() }?.let { DistortionResult.average(it) }
        val comp: CompressionResult? = when {
            !wanted -> null
            !check -> CompressionResult.notRun(CompressionStatus.SKIPPED, CompressionResult.SKIPPED_TEXT)
            repeat == null || quiet == null -> CompressionResult.notRun(CompressionStatus.NOT_JUDGED, "A sweep of the compression check could not be analyzed, so compression was not judged")
            "1" in redone -> CompressionResult.notRun(CompressionStatus.NOT_JUDGED, "Sweep 1 had to be measured again after the mic was nudged, so compression was not judged")
            else -> CompressionCheck.judge(
                caps[0].result.response, repeat.result.response, quiet.result.response, fitRangeHz.first, fitRangeHz.second,
                range = UsableRange.find(spot.response.freqHz, spot.response.levelDb),
            )
        }
        comp?.let { c -> progress("$name: compression check: ${c.logText()}") }
        val ms = LinkedHashMap<String, Long>()
        for (j in jobs.indices) results[j]?.let { ms[jobs[j].step.label] = it.analysisMs }
        ms.putAll(extra)
        // One timing row per sweep, in the order they were played (a redone sweep carries its "(redo)" label)
        val timing = jobs.indices.mapNotNull { results[it]?.timing }
        val byLevel = timing.filter { !it.found }.map { it.sweep }
        if (byLevel.isNotEmpty()) warnings += "The timing reference was not heard in sweep${if (byLevel.size > 1) "s" else ""} ${byLevel.joinToString(", ")}: " +
            "placed by the sound level instead (less exact), clock offset not measured. Check that the speaker plays ${DisplayFmt.hzRange(TimingReference.F1_HZ, TimingReference.F2_HZ)}."
        return PositionResult(
            name, isMlp, MeasureMode.SWEEP_SPOTS, spot.response, caps.map { it.result.response }, spot, warnings,
            toDb(caps.maxOf { it.result.peakAbs }), clipped, caps.map { it.noiseRmsDbfs }.average(),
            caps.map { it.signalRmsDbfs }.average(), caps.map { it.latencyMs }.average().toLong(),
            distortion = dist, silences = caps.mapNotNull { it.silence }, quietSweep = quiet?.result?.response, quietDistortion = quiet?.distortion?.let { Distortion.h2Only(it) }, compression = comp,
            preRollSec = PRE_ROLL_SEC, repeatSweep = repeat?.result?.response, analysisMs = ms, timing = timing, highPass = sessionHighPass, otherEq = sessionOtherEq,
        )
    }

    /** About how long sweeps 1, 1b and 1c take together: pre-roll, Music Assistant's start, the sound, the tail and the stop, three times. */
    private fun holdSeconds(): Int {
        val perSweep = PRE_ROLL_SEC + START_ESTIMATE_SEC + stimuli.referenced.durationSec + CAPTURE_TAIL_SEC + STOP_ESTIMATE_SEC
        return (Math.round(3 * perSweep / 5.0) * 5).toInt()
    }

    private fun nudgePause(name: String, ms: Long) {
        progress("$name: nudge the mic a few inches now (next sweep in ${ms / 1000}\u00A0s)"); sleepCancellable(ms)
    }

    // ---------------------------------------------------------------- moving mic

    /**
     * Moving mic (REW RTA method): play the hosted periodic pink noise, feed the capture from the detected onset into core's
     * MovingMicAccumulator (BH7, 87.5 % overlap, power average, first 3 periods dropped) until [seconds] are integrated.
     * [onProgress] gets the integrated seconds.
     */
    fun measureMovingMic(
        playerId: String, name: String, isMlp: Boolean, seconds: Double, cal: MicCal?,
        /** Individual: the side the noise plays on (the -L / -R pink-noise file); null = mono / both sides. */
        side: Side? = null,
        onProgress: (Double) -> Unit = {},
    ): PositionResult = stimuli.measuring {
        withRedo(playerId, "the moving-mic capture") { micWatched { captureMovingMic(playerId, name, isMlp, seconds, cal, onProgress, side) } }
    }

    private fun captureMovingMic(
        playerId: String, name: String, isMlp: Boolean, seconds: Double, cal: MicCal?,
        onProgress: (Double) -> Unit, side: Side? = null,
    ): PositionResult = guarded(playerId) { guard -> stimuli.beginSound().use { _ ->
        val pinkUrl = stimuli.urls(side?.layout ?: StimulusLayout.MONO).pink
        analysisStimulus()
        val fs = input.sampleRate
        // The analyser's FFT is one period of the played noise, so a capture at another rate is converted to the played rate first
        val playFs = stimuli.playRate
        val toPlay = if (fs != playFs) app.roomeq.android.core.analysis.RateConverter(fs, playFs) else null
        val stream = toPlay?.Stream()
        if (toPlay != null) progress("The microphone records at ${NativeRate.khz(fs)} and the noise plays at ${NativeRate.khz(playFs)}: the capture is converted to ${NativeRate.khz(playFs)} for the analyser")
        val acc = MovingMicAccumulator(stimuli.pinkPeriod, playFs)
        val buf = CaptureBuffer((fs * (stimuli.pinkFileSeconds + 15)).toInt())
        val player = playerFor(playerId)
        var preEnd: Int; var onset: Int; var noise: Double
        val warnings = mutableListOf<String>()
        var cleanupWarning: String? = null
        input.start(buf::append)   // heavy work steps back while the noise is being sent (StimulusServer), see captureRaw
        progress("Mic started (${DisplayFmt.hz(fs.toDouble())}); recording ${DisplayFmt.sec(PRE_ROLL_SEC)} of room noise before the sound")
        try {
            waitSamples(buf, (PRE_ROLL_SEC * fs).toInt())
            preEnd = buf.size
            noise = buf.rmsDb(0, preEnd)
            playStimulus(player, pinkUrl)
            val queue = awaitPlaying(playerId, pinkUrl, guard)
            onset = waitForOnset(buf, preEnd, noise)
            checkStream(playerId, pinkUrl, guard, queue)
            progress("$name: test sound heard - move the mic slowly around the listening area")
            var fed = onset
            val deadline = onset + ((stimuli.pinkFileSeconds - 3.0) * fs).toLong()
            // A mic that stops delivering must end the capture, as in [waitSamples]: nothing below would ever change again, and
            // the test-sound server stays open for as long as this capture holds its sound.
            val startedAt = clock.nowMs()
            var lastNew = startedAt
            val watch = PlaybackWatch(playerId)
            var nextLook = fed + fs / 2
            while (acc.secondsIntegrated < seconds) {
                checkCancel()
                clock.sleep(100)
                lookAtMic()
                val end = buf.size
                val now = clock.nowMs()
                if (end > fed) { val x = buf.copy(fed, end); acc.feed(stream?.feed(x) ?: x); fed = end; lastNew = now }
                if (now - lastNew > 3_000) throw NoSignalException("The microphone stopped delivering audio.")
                if (now - startedAt > 120_000) throw NoSignalException("Timed out waiting for audio.")
                onProgress(acc.secondsIntegrated)
                if (fed >= deadline) { warnings += "Stopped at the end of the pink-noise file."; break }
                // the noise must still be playing: last 0.5 s well above the room noise
                if (fed - onset > fs * 2 && buf.rmsDb(fed - fs / 2, fed) < noise + 10) {
                    progress("$name: the test sound stopped after ${DisplayFmt.sec((fed - onset).toDouble() / fs)} (playback ended or the speaker went quiet)")
                    throw CaptureCutShortException(CaptureCutShortException.NOISE)
                }
                // the player's own report, well before the file can have ended
                if (fed >= nextLook && fed < deadline - 2 * fs) {
                    nextLook = fed + fs / 2
                    watch.stopped()?.let { state ->
                        progress("$name: Music Assistant reports ${playerName ?: playerId} $state ${DisplayFmt.sec((fed - onset).toDouble() / fs)} into the test sound")
                        throw CaptureCutShortException(CaptureCutShortException.NOISE)
                    }
                }
                // a volume change or a mute during the minute of noise is caught by the player_updated events (see guarded); stop
                // integrating early rather than average a disturbed minute
                guard.disturbance?.let { throw CaptureDisturbedException(it) }
            }
            progress("Capture done: ${DisplayFmt.sec(acc.secondsIntegrated)} of pink noise integrated")
            guard.observe(conn.player(playerId), "after the capture")
        } finally {
            input.stop()
            cleanupWarning = stopAndClear(player)
        }
        checkMic()   // once more before the recording is used
        guard.disturbance?.let { throw CaptureDisturbedException(it) }
        rateLocked = true
        cleanupWarning?.let { warnings += it }
        val raw = acc.response(cal) ?: throw NoSignalException("No analysis frames were collected.")
        // Per-RTA-band SNR from the 3 s captured before the pink noise started, through the same analyser (no dropped periods)
        val noiseAcc = MovingMicAccumulator(stimuli.pinkPeriod, playFs, dropInitialPeriods = 0)
        noiseAcc.feed(buf.copy(0, preEnd).let { x -> toPlay?.convert(x) ?: x })
        val noiseResp = noiseAcc.response(cal)
        val resp = if (noiseResp != null) raw.copy(snrDb = MovingMicAccumulator.snrDb(raw, noiseResp)) else raw
        if (noiseResp == null) warnings += "The room-noise recording before the pink noise was too short to work out the SNR, so this spot is combined as if its SNR were good."
        if (acc.clipCount > 0) warnings += "The mic clipped (${acc.clipCount} samples): lower the volume or the mic gain and measure again."
        val sig = buf.rmsDb(onset, buf.size)
        PositionResult(
            name, isMlp, MeasureMode.MOVING_MIC, resp, emptyList(), null, warnings, toDb(acc.peakAbs), acc.clipCount,
            noise, sig, ((onset - preEnd).toLong() * 1000) / fs, preRollSec = PRE_ROLL_SEC, highPass = sessionHighPass, otherEq = sessionOtherEq, side = side,
        )
    } }

    // ---------------------------------------------------------------- helpers

    /** The reason of a discarded capture as the screen shows it: a capture gap in plain words (its counts stay in the log), anything else as it is. */
    private fun reasonForScreen(e: Exception): String? = if (e is CaptureGapException) e.plainReason else e.message

    /**
     * Runs one capture with the redo rules: a broken connection ([withConnectionRetry]) once per try; a speaker that changed under the
     * capture (volume, mute: [CaptureDisturbedException]) or a recording with lost samples ([CaptureGapException]) once; a speaker that
     * stopped before the end ([CaptureCutShortException]) [MAX_CUT_SHORT_REPEATS] times. Anything else ends the measurement.
     */
    private fun <T> withRedo(playerId: String, what: String, capture: () -> T): T {
        var redone = false
        var cutShort = 0
        try {
            while (true) {
                try {
                    return withConnectionRetry(playerId, what, capture)
                } catch (e: CaptureCutShortException) {
                    checkCancel()
                    progress("Discarding this capture${if (cutShort > 0) " again" else ""}: ${e.message}")
                    if (cutShort >= MAX_CUT_SHORT_REPEATS) throw e
                    cutShort++
                    progress("Redo: the queue was stopped and cleared; letting the room go quiet for ${REDO_SETTLE_MS / 1000}\u00A0s, then doing $what once more (repeat $cutShort of $MAX_CUT_SHORT_REPEATS)")
                    redoReason = e.message
                } catch (e: CaptureDisturbedException) {
                    checkCancel()
                    if (redone) {
                        progress("Discarding this capture again: ${e.message}")
                        throw CaptureDisturbedException("${e.message}. This happened on two tries in a row: leave the speaker's volume and mute alone while it measures.")
                    }
                    redone = true
                    discardAndRedo(what, e)
                } catch (e: CaptureGapException) {
                    checkCancel()
                    if (redone) {
                        progress("Discarding this capture again: ${e.plainReason}")
                        throw CaptureGapException.twiceInARow(e)
                    }
                    redone = true
                    discardAndRedo(what, e)
                }
                sleepCancellable(REDO_SETTLE_MS)
            }
        } finally { redoReason = null }
    }

    private fun discardAndRedo(what: String, e: Exception) {
        progress("Discarding this capture: ${reasonForScreen(e)}")
        progress("Redo: the queue was stopped and cleared; letting the room go quiet for ${REDO_SETTLE_MS / 1000}\u00A0s, then doing $what once more")
        redoReason = e.message
    }

    /**
     * Runs one capture. If Music Assistant's connection breaks during it (closed by the server, dropped, no answer in time):
     * the capture was already aborted (mic stopped, queue stop+clear attempted in its finally), so reconnect, stop and clear
     * the queue again, and do the capture ONCE more from the start. A second failure, or a failure to reconnect, propagates.
     * Only connection failures are retried here: a server error, no sound at the mic or a user stop end the measurement.
     */
    private fun <T> withConnectionRetry(playerId: String, what: String, capture: () -> T): T {
        try {
            return capture()
        } catch (e: MaConnectionException) {
            if (!conn.canReconnect) throw e
            checkCancel()
            progress("Connection to Music Assistant failed during $what: ${e.message}")
            progress("Reconnecting, then stopping and clearing the queue of $playerId")
            conn.connected()
            conn.stop(playerId)
            conn.clearQueue(playerId)
            progress("Queue stopped and cleared; letting the room go quiet for ${REDO_SETTLE_MS / 1000}\u00A0s, then doing $what once more")
            sleepCancellable(REDO_SETTLE_MS)   // the aborted attempt's sound must not end up in the redo's noise pre-roll
            return capture()
        }
    }

    /**
     * Reads the speaker and its DSP config right before a capture and watches the speaker until the capture is over: the reads
     * before, while the sound starts and after, plus the player_updated events the open socket delivers anyway. A volume change or
     * a mute marks the guard; the capture then throws [CaptureDisturbedException] and is done again. A speaker that is muted, or whose
     * volume is not the one the user confirmed for the session, stops the measurement instead (nothing to redo).
     */
    private fun <T> guarded(playerId: String, body: (CaptureGuard) -> T): T {
        progress("Reading ${playerName ?: playerId} and its DSP before the capture")
        val before = conn.player(playerId)
        playerName = before.name
        requirePlayable(before)
        requireSessionVolume(before)
        val queue0 = conn.queue(playerId)
        requireRepeatOff(before.name, queue0)
        val dspNow = conn.getDsp(playerId)
        requireSessionHighPass(before.name, playerId, dspNow)
        captureDspKey = dspKey(dspNow)
        val guard = CaptureGuard(before, dspNow, StreamCheck.currentItemId(queue0))
        progress("Before the capture: volume ${DisplayFmt.volume(before.volumeText)}${if (before.volumeMuted == true) " (muted)" else ""}, ${before.playbackState ?: "state unknown"}")
        val listener: (JsonObject) -> Unit = { o ->
            if ((o["event"] as? JsonPrimitive)?.contentOrNull == "player_updated" && (o["object_id"] as? JsonPrimitive)?.contentOrNull == playerId) {
                (o["data"] as? JsonObject)?.let { guard.observeEvent(it) }
            }
        }
        conn.addEventListener(setOf("player_updated"), playerId, listener)
        try {
            return body(guard)
        } finally {
            conn.removeEventListener(listener)
        }
    }

    /**
     * play_media returned; now wait (up to [PLAYING_TIMEOUT_MS], Music Assistant itself waits up to 5 s in play_media) until the
     * player reports `playing` and our command did not just get ignored. Without the second part an announcement is mistaken for the
     * sweep: Music Assistant ignores queue commands while one plays and only logs a warning (server queue_loader.py:738-743), the
     * player is "playing" the announcement, and the mic would measure that. This is the guard against an announcement: the app cannot
     * ask for one (the flag is not on the API). The command counts as ignored when the queue MA reports has no current item although
     * play_media returned (an accepted command sets it), or when its current item is still the one it had before play_media and is
     * not named like the test sound. A new item is accepted whatever it is called; a queue MA does not know at all proves nothing.
     * Returns the queue as last read.
     */
    private fun awaitPlaying(playerId: String, url: String, guard: CaptureGuard): JsonObject? {
        val fileName = url.substringBefore('?').substringAfterLast('/')
        val speaker = playerName ?: playerId
        val t0 = clock.nowMs()
        progress("Waiting for Music Assistant to report $speaker playing the test sound")
        var player: MaPlayer
        var queue: JsonObject?
        while (true) {
            checkCancel()
            player = conn.player(playerId)
            guard.observe(player, "while the sound starts")
            queue = conn.queue(playerId)
            val ours = StreamCheck.queueItemIs(queue, fileName)
            val itemId = StreamCheck.currentItemId(queue)
            // MA sets queue.current_item before play_media returns (server player_queues/controller.py:2260-2261) and changes nothing during an
            // announcement (queue_loader.py:741-743): a queue that MA reports with no current item after play_media did not take the command
            // (a queue MA does not know at all, queue == null, still proves nothing)
            val ignored = (queue != null && itemId == null) || (ours == false && itemId == guard.beforeItemId)
            if (player.playbackState == "playing" && !ignored) {
                progress("Music Assistant reports $speaker playing after ${DisplayFmt.sec((clock.nowMs() - t0) / 1000.0)}")
                return queue
            }
            if (clock.nowMs() - t0 >= PLAYING_TIMEOUT_MS) break
            clock.sleep(POLL_MS)
            lookAtMic()
        }
        val msg = if (player.playbackState != "playing") "Music Assistant did not start playing on $speaker (an announcement, or the file could not be fetched)"
        else if (queue != null && StreamCheck.currentItemId(queue) == null) "Music Assistant reports $speaker playing, but its queue has no current item: the queue did not take the command (an announcement, or another source took over)"
        else "Music Assistant is playing something else on $speaker ('${StreamCheck.currentItemName(queue) ?: "?"}'), not the test sound: the queue did not take the command (an announcement, or another source took over)"
        progress("$msg [player ${player.playbackState ?: "state unknown"} after ${PLAYING_TIMEOUT_MS / 1000}\u00A0s]")
        throw PlaybackNotStartedException(msg)
    }

    /**
     * After the test sound is playing and heard: read what Music Assistant reports about its stream (see [StreamCheck]), keep it for
     * the export, and stop the measurement when MA alters the test sound or runs a DSP plan other than the saved one. Done for the
     * first stimulus of a session and again for the first one after every DSP change (Apply, undo, a preset, this app's EQ switched
     * off or on): the check is remembered together with a digest of the DSP config it ran under. `audio_processing` is null until the
     * stream runs, so the queue is read again every [POLL_MS] for up to [AUDIO_PROCESSING_WAIT_MS] while the sound plays. If it never
     * attaches the result is UNVERIFIED (exported, shown on the result screen). Music Assistant swallows an error while it builds the
     * DSP plan and then plays WITHOUT DSP (server providers/sendspin/playback.py:1234-1236), and audio_processing stays null: so when
     * the saved DSP is on with at least one filter MA would keep, the measurement does not go on silently: [StreamUnconfirmedException]
     * stops it and the user decides (Stop, or "Measure anyway", which [acceptUnverifiedStream] records for the export and the result
     * screen). With the saved DSP off, the UNVERIFIED note is all there is. A read that fails does not stop the measurement; it is
     * noted and tried again next capture.
     */
    private fun checkStream(playerId: String, url: String, guard: CaptureGuard, firstQueue: JsonObject?) {
        val dspKey = JsonCanon.digest(guard.dspConfig, setOf("preset_id"))
        if (streamChecked && checkedDspKey == dspKey) return
        val speaker = playerName ?: playerId
        progress("Stream check: reading what Music Assistant reports about the test sound on $speaker")
        var queue = firstQueue
        // after "Measure anyway", or after two checks that never saw it, one plain read instead of the wait
        val patient = measureAnyway == null && unverifiedStreak < 2
        val deadline = clock.nowMs() + AUDIO_PROCESSING_WAIT_MS
        try {
            if (!patient) queue = conn.queue(playerId)
            while (patient && !StreamCheck.hasAudioProcessing(queue) && clock.nowMs() < deadline) {
                clock.sleep(POLL_MS)
                checkCancel()
                lookAtMic()
                queue = conn.queue(playerId)
            }
        } catch (e: MaException) {
            val why = "could not read the queue: ${e.javaClass.simpleName}: ${e.message}"
            streamCheck = StreamCheckResult.unread(url, why)
            // the same blind spot as a stream that reports nothing: with the saved DSP on, the user decides
            val kept = StreamCheck.expectedKeptFilters(DspExpectation(guard.dspConfig, null, sessionKind))
            if (kept > 0 && measureAnyway == null) {
                progress("Stream check: $why; the saved DSP is on, so the measurement stops and asks")
                throw StreamUnconfirmedException(StreamCheck.unconfirmedMessage(speaker, kept, sessionKind, why), streamCheck!!)
            }
            progress("Stream check could not read the queue (${e.javaClass.simpleName}: ${e.message}); measuring goes on, the check is repeated next capture")
            return
        }
        // read-only: guard.dspConfig was read before the capture and may be older than a save in flight, so it must not settle a pending record
        val oursIdx = editor.locate(playerId, guard.dspConfig, resolve = false)
        val ours = oursIdx?.let { editor.filters(guard.dspConfig).getOrNull(it) as? JsonObject }
        val hpIdx = editor.locateHp(playerId, guard.dspConfig, resolve = false)
        val hpFilter = if (sessionHighPass != null) hpIdx?.let { editor.filters(guard.dspConfig).getOrNull(it) as? JsonObject } else null
        val expectation = DspExpectation(guard.dspConfig, ours, sessionKind, hp = hpFilter, hpExpected = sessionHighPass != null)
        val r = StreamCheck.evaluate(queue, url, speaker, expectation, playerId, expectedRate = stimuli.playRate)
        streamCheck = r
        r.filtersLine()?.let { progress(it) }
        progress("Stream check: ${r.line()}")
        // Never measure silently through Music Assistant's resampler
        val rc = r.rate
        if (r.verdict != StreamVerdict.STOP && rc != null && rc.resampled) {
            if (resampleAccepted == null) {
                progress("Stream check: Music Assistant resampled the test sound (${rc.text()}); the measurement stops and asks")
                throw StreamResampledException(resampledMessage(speaker, rc), r, rc)
            }
            progress("Stream check: resampled by Music Assistant, measuring anyway as you chose")
        }
        when (r.verdict) {
            StreamVerdict.STOP -> throw StreamCheckException(StreamCheck.stopMessage(r, speaker), r)
            StreamVerdict.OK -> { streamChecked = true; checkedDspKey = dspKey; unverifiedStreak = 0 }
            StreamVerdict.UNVERIFIED -> {
                unverifiedStreak++
                val kept = StreamCheck.expectedKeptFilters(expectation)
                // a queue MA does not know at all (null) says nothing about DSP; a known queue whose stream reports no DSP plan does
                if (queue != null && !StreamCheck.dspPlanReported(queue, playerId) && kept > 0) {
                    if (measureAnyway == null) throw StreamUnconfirmedException(StreamCheck.unconfirmedMessage(speaker, kept, sessionKind, null), r)
                    progress("Stream check: not confirmed, measuring anyway as you chose")
                }
            }
        }
    }

    /**
     * The user chose "Measure anyway" after [e]: the rest of the session measures without confirmation that the speaker's EQ is in the
     * path. Recorded in [measureAnyway] (export, result screen) and in the events.
     */
    fun acceptUnverifiedStream(e: StreamUnconfirmedException) {
        if (e is StreamResampledException) {
            resampleAccepted = e.rate.text()
            progress("Measure anyway chosen: the session goes on through Music Assistant's resampler (${e.rate.text()})")
            return
        }
        measureAnyway = e.message
        progress("Measure anyway chosen: the session goes on without confirmation of how Music Assistant processes the test sound")
    }

    /** The plain-words stop message for a resampled test sound, with what MA did and the two ways on. */
    private fun resampledMessage(speaker: String, rc: RateCheck): String {
        val k = NativeRate::khz
        val fix = rc.suggested?.let { s ->
            if (rateLocked) "This session is measured at ${k(rc.generated)}, so start a new session to measure at ${k(s)}, or measure anyway."
            else "Choose ${k(s)} for the test sounds (the rate Music Assistant sends $speaker), or measure anyway."
        } ?: "Measure anyway, or check $speaker's sample-rate settings in Music Assistant."
        return "Music Assistant resampled the test sound for $speaker: ${rc.text()}. A measurement through a resampler is not exact. $fix"
    }

    private fun playStimulus(player: StimulusPlayer, url: String) {
        progress("Starting the test sound: $url")
        player.play(url)
        progress("Test sound requested: $url")
    }

    /**
     * Stops playback and clears the queue; never throws (a capture that worked must not be lost over a failed clean-up).
     * Returns a warning for the position's result when it failed (null when it worked): the test sound may still be queued.
     */
    private fun stopAndClear(player: StimulusPlayer): String? {
        progress("Stopping playback and clearing the queue")
        return runCatching { player.stopAndClear() }.fold(
            onSuccess = { progress("Queue stopped and cleared"); null },
            onFailure = {
                progress("Could not stop/clear the queue: ${it.javaClass.simpleName}: ${it.message}")
                "The queue could not be stopped and cleared after a test sound (${it.javaClass.simpleName}: ${it.message}). " +
                    "Check the speaker: a test sound may still be queued and start on the next Play."
            },
        )
    }

    /**
     * The sweep at the mic's rate for the speaker's rate (the same when they match).
     * @throws CaptureRateTooLowException when the mic's rate cannot hold the sweep's top frequency.
     */
    private fun analysisStimulus(): AnalysisStimulus {
        check(input.sampleRate > 0) { "The microphone is not open (no sample rate)." }
        return stimuli.analysis(input.sampleRate)
    }

    private fun sleepCancellable(ms: Long) {
        var left = ms
        while (left > 0) { checkCancel(); val s = minOf(100L, left); clock.sleep(s); left -= s }
    }

    private fun waitSamples(buf: CaptureBuffer, n: Int, timeoutMs: Long = 120_000) {
        val t0 = clock.nowMs()
        var last = buf.size; var lastChange = t0
        while (buf.size < n) {
            checkCancel()
            clock.sleep(20)
            lookAtMic()
            val now = clock.nowMs()
            if (buf.size != last) { last = buf.size; lastChange = now }
            if (now - lastChange > 3_000) throw NoSignalException("The microphone stopped delivering audio.")
            if (now - t0 > timeoutMs) throw NoSignalException("Timed out waiting for audio.")
        }
    }

    /** First block after [from] whose RMS is >= noise + [ONSET_DB] (and above -100 dBFS). */
    private fun waitForOnset(buf: CaptureBuffer, from: Int, noiseDb: Double): Int {
        val win = 2048
        var i = from
        val t0 = clock.nowMs()
        val threshold = maxOf(noiseDb + ONSET_DB, -100.0)
        val fs = input.sampleRate
        while (true) {
            checkCancel()
            while (i + win <= buf.size) {
                val level = buf.rmsDb(i, i + win)
                if (level >= threshold) {
                    progress("Sound detected ${DisplayFmt.sec((i - from).toDouble() / fs)} after the room-noise recording ended (${DisplayFmt.dbfs(level)}; room noise ${DisplayFmt.dbfs(noiseDb)})")
                    return i
                }
                i += win / 2
            }
            if (clock.nowMs() - t0 > ONSET_TIMEOUT_MS) {
                progress("No sound within ${DisplayFmt.sec(ONSET_TIMEOUT_MS / 1000.0)} after the play command (room noise ${DisplayFmt.dbfs(noiseDb)}, detection threshold ${DisplayFmt.dbfs(threshold)})")
                throw NoSignalException(
                    "No test sound reached the mic within ${ONSET_TIMEOUT_MS / 1000}\u00A0s. Check that the test-sound link works " +
                        "(${(stimuli.lastSweepUrl() ?: "").substringBefore('?')}), the speaker volume, and that the right speaker is picked.",
                )
            }
            clock.sleep(20)
            lookAtMic()
        }
    }

    companion object {
        /** Room noise recorded before every test sound and used for the SNR (user request: 2-3 s). */
        const val PRE_ROLL_SEC = 3.0
        const val ONSET_DB = 10.0
        const val ONSET_TIMEOUT_MS = 20_000L
        /** How long after the sound is detected the capture waits before looking for the timing reference (it is 0.7 s long). */
        const val REF_WAIT_SEC = 2.0
        /** The timing reference is searched for from the end of the pre-roll until this long after the play command (a cold start of Music Assistant took 3.6 s). */
        const val REF_SEARCH_SEC = 8.0
        /** Recorded after the second timing reference (its reflections). */
        const val CAPTURE_TAIL_SEC = 0.25

        /** About how long a sweep records after its timing reference was found (the step checklist's countdown only). */
        fun recordSecondsAfterReference(st: StimulusSet): Double {
            val l = st.referenced
            return (l.spacing + l.reference.size).toDouble() / l.sampleRate + CAPTURE_TAIL_SEC - REF_WAIT_SEC
        }
        const val REDO_SETTLE_MS = 2_000L
        /** How often a running capture looks at which input it records from. */
        const val MIC_LOOK_MS = 250L
        /** How often a capture the speaker cut short is done again before the measurement stops. */
        const val MAX_CUT_SHORT_REPEATS = 2
        /**
         * Music Assistant's "not playing" counts only when the closing reference is at least this far away (from the first reference
         * as the mic heard it): a speaker with a long output buffer is reported finished before its sound is.
         */
        const val STATE_END_MARGIN_SEC = 3.0
        /** How far beside its place the closing reference is still looked for, on top of the largest clock offset. */
        const val CLOSING_WINDOW_SEC = 0.05
        /** After the tap on Ready, before the repeat records. */
        const val READY_SETTLE_MS = 2_000L
        /** How long after play_media Music Assistant may take to report the player playing (play_media itself waits up to 5 s). */
        const val PLAYING_TIMEOUT_MS = 6_000L
        /** How long the stream check waits for streamdetails.audio_processing to attach while the sound plays (the sweep is 6.5 s long). */
        const val AUDIO_PROCESSING_WAIT_MS = 5_000L
        const val POLL_MS = 300L
        /** Used for "hold the mic still ... (about N s)" only: Music Assistant's start (a sweep's "sound detected" is about 2 s after play) and the stop. */
        const val START_ESTIMATE_SEC = 2.0
        const val STOP_ESTIMATE_SEC = 1.0
        const val WORKER_PREFIX = "roomeq-analysis-"
        const val EARLIER_ANALYSIS_WAIT_MS = 90_000L
        /** the most recordings that may wait for the analysis before the next sweep waits instead (2 x 2.7 MB at 48 kHz). */
        const val MAX_WAITING_CAPTURES = 2
        /** A sweep whose timing references measure a clock offset beyond this (ppm) lost samples (real clocks are within +-100). */
        const val CHIRP_PPM_LIMIT = 250.0
        /** ... or one this far (ppm) from the median of the session's earlier sweeps (Speaker 2 spread -9 to +17 ppm). */
        const val CHIRP_PPM_DEVIATION = 60.0
        fun toDb(a: Double) = if (a > 0) 20 * log10(a) else -200.0
    }
}
