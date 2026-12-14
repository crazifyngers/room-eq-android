package app.roomeq.android.engine

import app.roomeq.android.core.loudness.AbxPlan
import app.roomeq.android.core.loudness.AbxSession
import app.roomeq.android.core.loudness.AbxTrialRecord
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.DspSnapshot
import app.roomeq.android.ma.PresetSetEntry
import java.security.SecureRandom
import java.util.Random

enum class ComparisonMode { SIGHTED, BLIND_ABX }

/** A comparison ended without finishing because a step failed (the speaker was put back first when [restored]); [cause] has the details. */
class ComparisonInterruptedException(message: String, val restored: Boolean, cause: Throwable) : IllegalStateException(message, cause)

/**
 * What the screen may show. In BLIND mode it holds only the trial number, how many trials are answered (no score, no right/wrong: see
 * [ComparisonController]) and which buttons work. [liveLabel] is set in SIGHTED mode only.
 */
class ComparisonView(
    val mode: ComparisonMode,
    val running: Boolean,
    val finished: Boolean,
    /** Blind: the trial in progress, counted from 1. */
    val trial: Int?,
    val trials: Int?,
    /** Blind: trials answered so far (never how many were right). */
    val answered: Int?,
    val canPressA: Boolean,
    val canPressB: Boolean,
    val canPressX: Boolean,
    /** Blind: "X is A" / "X is B" may be pressed (X was listened to in this trial). */
    val canAnswer: Boolean,
    /** Sighted only: "A" or "B", the preset that plays now. Always null in blind mode. */
    val liveLabel: String?,
    /** "Trial 3 of 16 (2 answered)" / "Switching ...": plain words, nothing that tells which preset plays. */
    val statusText: String,
    /** The speaker's queue as last read (null when the controller has no music port). Never says which preset plays. */
    val music: MusicState? = null,
    /** The Play button works: the queue is paused (or idle) with items, and nothing plays before it is tapped. */
    val canPlay: Boolean = false,
)

/** A switch was pressed while the speaker's queue is not playing (the user paused it in Music Assistant); the run goes on. */
class MusicNotPlayingException(message: String) : IllegalStateException(message)

/** The end of a run: for the result screen. Blind runs reveal everything here and only here. */
class ComparisonOutcome(
    val record: ComparisonRunRecord,
    /** "11 of 16" (blind runs; sighted: null). */
    val scoreText: String?,
    val pValue: Double?,
    val verdict: String?,
    val trialLog: List<AbxTrialRecord>,
)

/**
 * Comparison of two presets of a set at the same loudness: SIGHTED A/B (the user knows which preset plays) or BLIND ABX
 * (core [AbxSession]; X is A or B, hidden).
 *
 * Switching. EVERY press of A, B or X runs the identical sequence: [DspService.switchComparison] of the target preset with the app's level-match
 * gain ON (one `config/players/dsp/save` plus the read-back; the same calls also when the target is what is already live), then the same
 * fixed pause of [SWITCH_PAUSE_MS]. Every DSP save while playing restarts the stream, so every switch has the same gap; nothing differs between
 * the same and a different target, and in blind mode nothing is shown, logged by this class or returned that tells which preset is live.
 * (The wording of the DSP service's own event lines names the preset: the UI must not show the event log during a blind run.)
 *
 * Feedback rule for blind runs (decision): the user is told NOTHING about right or wrong while the run goes on. After each answer the view moves to
 * the next trial and shows only how many trials are answered; the score, the p-value, the verdict and the log (with X) appear at the end
 * ([outcome]). Feedback after each answer would let the listener learn which sound is which and bias the later trials.
 *
 * Music. A/B and ABX never play a test sound (pink noise belongs to the level match only): they listen to the speaker's own queue through
 * [music]. [start] reads it first and refuses an empty queue ([NoMusicException]) before anything is written. A queue that is playing keeps
 * playing and each switch acts on it. A queue that is paused (or idle with items) stays silent until [playMusic] (the Play button) resumes it,
 * and the presses are refused until it plays. At the end a queue that was NOT playing at the start is paused again if it plays then (before the
 * DSP is put back, so nothing restarts); a queue that was playing is left playing. Music Assistant 2.10.15 restarts a playing queue on every
 * DSP save through `_resume_queue_after_dsp_change` -> `player_queues.resume(queue_id, False)`, which, because the queue is PLAYING, takes
 * `queue.corrected_elapsed_time` as the resume position and plays the same item from there (whole seconds): the same track at about the same
 * position, after the restart gap. The app does not seek.
 *
 * Safety. [start] reads the speaker's DSP ([DspService.beginComparison]), writes the "comparison running" marker BEFORE the first switch, and
 * [stop]/[close] (also after an exception, a lost connection or when the user leaves) put the config from before back with the gain OFF
 * ([DspService.endComparison]) and clear the marker AFTER that. A failed switch is never repeated; the speaker is put back (reconnecting if needed)
 * and [ComparisonInterruptedException] says what happened. If even the restore fails the marker stays and [LevelGainSafety] switches the gain off on the next connect.
 */
class ComparisonController(
    private val dsp: DspService,
    private val marker: ComparisonMarker,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val now: () -> Long = System::currentTimeMillis,
    private val random: Random = SecureRandom(),
    /** Opens the connection to Music Assistant again (the app passes `conn::connected`); used before a restore that failed. */
    private val reconnect: () -> Unit = {},
    private val progress: (String) -> Unit = {},
    /** Called once when a run ends (finished, stopped or interrupted) with the record for the session. */
    private val onFinished: (ComparisonRunRecord) -> Unit = {},
    /** The speaker's own Music Assistant queue; null in tests that need no music. */
    private val music: MusicPort? = null,
) : AutoCloseable {
    private enum class Phase { IDLE, RUNNING, ENDED }

    @Volatile private var phase = Phase.IDLE
    @Volatile private var busy = false
    private var mode = ComparisonMode.SIGHTED
    private lateinit var playerId: String
    private lateinit var a: PresetSetEntry
    private lateinit var b: PresetSetEntry
    private lateinit var before: DspSnapshot
    private var startedAt = 0L
    private var presses = 0
    private var live: String? = null   // sighted display only
    // blind
    private var abx: AbxSession? = null
    private var hiddenXIsA = BooleanArray(0)
    private var xHeardThisTrial = false
    @Volatile private var shownTrial = 0
    @Volatile private var shownAnswered = 0
    @Volatile private var shownTrials = 0
    @Volatile private var xHeardShown = false
    @Volatile private var outcome: ComparisonOutcome? = null
    private var restoreFailed = false
    private var musicAtStart: MusicState? = null
    @Volatile private var musicNow: MusicState? = null

    val isRunning: Boolean get() = phase == Phase.RUNNING

    /**
     * Starts a comparison of [presetA] and [presetB] (two different presets of the set) on [playerId]: reads the config to restore, writes the marker, and loads
     * A with the gain on (the first switch). [trials] is the ABX length (8..32, default 16; ignored for SIGHTED).
     */
    @Synchronized fun start(playerId: String, presetA: PresetSetEntry, presetB: PresetSetEntry, mode: ComparisonMode, trials: Int = AbxPlan.DEFAULT_TRIALS) {
        check(phase != Phase.RUNNING) { "A comparison is already running." }
        require(presetA.presetId != presetB.presetId) { "Choose two different presets to compare." }
        require(mode == ComparisonMode.SIGHTED || trials in AbxPlan.MIN_TRIALS..AbxPlan.MAX_TRIALS) { "A blind test has ${AbxPlan.MIN_TRIALS} to ${AbxPlan.MAX_TRIALS} trials." }
        this.playerId = playerId; a = presetA; b = presetB; this.mode = mode
        outcome = null; presses = 0; live = null; restoreFailed = false; xHeardThisTrial = false
        if (mode == ComparisonMode.BLIND_ABX) {
            // X of every trial: one seed from [random] makes both the plan (core, private to the session) and this copy of it; the copy never leaves this class
            val seed = random.nextLong()
            abx = AbxSession(AbxPlan(trials, Random(seed)))
            Random(seed).let { r -> hiddenXIsA = BooleanArray(trials) { r.nextBoolean() } }
            shownTrials = trials; shownTrial = 1; shownAnswered = 0; xHeardShown = false
        } else { abx = null; hiddenXIsA = BooleanArray(0); shownTrials = 0 }
        music?.let { m ->
            val s = m.read(playerId)
            if (s.kind == MusicKind.EMPTY) throw NoMusicException(ComparisonMusicText.startSomeMusic(presetA.name.substringBefore(" - req - ")))
            musicAtStart = s; musicNow = s
        }
        before = dsp.beginComparison(playerId)
        startedAt = now()
        marker.begin(playerId, startedAt)
        phase = Phase.RUNNING
        progress("Comparison started (${if (mode == ComparisonMode.BLIND_ABX) "blind test" else "A/B"})")
        guarded { switchTo(a); live = "A" }
    }

    @Synchronized fun pressA() { requireRunning(); requireListening(); guarded { switchTo(a); onPress("A") } }
    @Synchronized fun pressB() { requireRunning(); requireListening(); guarded { switchTo(b); onPress("B") } }

    /** Reads the queue again (the screen calls it about once a second while it waits for Play, and after every press). */
    @Synchronized fun refreshMusic(): MusicState? {
        val m = music ?: return null
        if (phase == Phase.RUNNING) runCatching { m.read(playerId) }.onSuccess { musicNow = it }
        return musicNow
    }

    /** The Play button: resumes the speaker's queue (audible, so only on this tap). A failure leaves the run as it is. */
    @Synchronized fun playMusic() {
        requireRunning()
        val m = music ?: throw IllegalStateException("No music queue to play.")
        val s = refreshMusic()
        if (s?.kind == MusicKind.PLAYING) return
        if (s?.kind == MusicKind.EMPTY) throw NoMusicException(ComparisonMusicText.startSomeMusic(a.name.substringBefore(" - req - ")))
        m.resume(playerId)
        refreshMusic()
        progress("Comparison: the queue was resumed")
    }

    private fun requireListening() {
        if (music == null) return
        if (refreshMusic()?.kind != MusicKind.PLAYING) throw MusicNotPlayingException("The music is not playing. Press Play to resume the queue, then switch.")
    }

    /** Blind only: plays X (A or B, hidden). */
    @Synchronized fun pressX() {
        requireRunning()
        check(mode == ComparisonMode.BLIND_ABX) { "X exists only in a blind test." }
        requireListening()
        val s = abx!!
        guarded {
            switchTo(if (hiddenXIsA[s.currentTrial - 1]) a else b)
            s.recordSwitch(); presses++
            xHeardThisTrial = true; xHeardShown = true
        }
    }

    /** Blind only: the user's answer for this trial, "X is A" ([xIsA] true) or "X is B". The last answer ends the run and restores the speaker. */
    @Synchronized fun answer(xIsA: Boolean) {
        requireRunning()
        check(mode == ComparisonMode.BLIND_ABX) { "Only a blind test is answered." }
        check(xHeardThisTrial) { "Listen to X before answering." }
        val s = abx!!
        s.answer(xIsA)   // the result of this trial is not looked at here: it is shown at the end only
        shownAnswered = s.answeredCount
        if (s.finished) { finish(completed = true); return }
        s.nextTrial(); xHeardThisTrial = false; xHeardShown = false; shownTrial = s.currentTrial
    }

    /** Ends the run now (also what the user leaving the screen does): the speaker is put back with the gain off, the marker cleared, the record made. */
    @Synchronized fun stop(): ComparisonOutcome? {
        if (phase == Phase.RUNNING) finish(completed = false)
        return outcome
    }

    override fun close() { stop() }

    /** What the screen shows now (not locked: a switch in progress shows as busy). */
    fun view(): ComparisonView {
        val running = phase == Phase.RUNNING
        val blind = mode == ComparisonMode.BLIND_ABX
        val listening = music == null || musicNow?.kind == MusicKind.PLAYING
        val free = running && !busy && listening
        return ComparisonView(
            mode, running, phase == Phase.ENDED, if (blind && running) shownTrial else null, if (blind) shownTrials else null, if (blind) shownAnswered else null,
            canPressA = free, canPressB = free, canPressX = free && blind, canAnswer = free && blind && xHeardShown,
            liveLabel = if (!blind && running) live else null,
            statusText = when {
                phase == Phase.IDLE -> "Not started"
                phase == Phase.ENDED -> if (restoreFailed) "Ended; the speaker could not be put back" else "Finished"
                busy -> "Switching..."
                running && !listening -> "Press Play to start the music"
                blind -> "Trial $shownTrial of $shownTrials ($shownAnswered answered)"
                else -> "A/B: press A or B"
            },
            music = musicNow,
            canPlay = running && !busy && musicNow?.kind == MusicKind.QUEUED,
        )
    }

    /** The finished run's score, p-value, verdict and log; null while it is running. */
    fun outcome(): ComparisonOutcome? = outcome

    // ------------------------------------------------------------------ internals

    private fun requireRunning() = check(phase == Phase.RUNNING) { "No comparison is running." }

    private fun onPress(label: String) {
        presses++
        if (mode == ComparisonMode.BLIND_ABX) abx!!.recordSwitch() else live = label
    }

    /** The one switch sequence, the same for every press and every target. */
    private fun switchTo(target: PresetSetEntry) {
        busy = true
        try {
            dsp.switchComparison(playerId, target.preset, gainOn = true)
            pause(SWITCH_PAUSE_MS)
        } finally { busy = false }
    }

    /**
     * Runs [step]; when it throws, the run ends: the speaker is put back (never the step repeated) and the failure is reported. An Error
     * (OutOfMemoryError and the like) also puts the speaker back first, then goes on unwrapped to the crash handler: the app dies after it, so
     * nothing else would restore the user's DSP.
     */
    private inline fun guarded(step: () -> Unit) {
        try { step() } catch (e: Exception) {
            progress("Comparison: a step failed (${e.javaClass.simpleName}: ${e.message}); putting the speaker back")
            val ok = finishQuietly()
            throw ComparisonInterruptedException(
                "The comparison stopped: ${e.message ?: e.javaClass.simpleName}. " + if (ok) "The speaker's DSP is back as it was and the level match gain is off."
                else "The speaker's DSP could not be put back; the app switches the level match gain off the next time it connects.", ok, e,
            )
        } catch (e: Error) {
            try { finishQuietly() } catch (t: Throwable) { e.addSuppressed(t) }
            throw e
        }
    }

    private fun finishQuietly(): Boolean = try { finish(completed = false) ; !restoreFailed } catch (_: Exception) { false }

    private fun finish(completed: Boolean) {
        if (phase != Phase.RUNNING) return
        phase = Phase.ENDED
        pauseIfWeStartedIt()
        val restored = restore()
        restoreFailed = !restored
        if (restored) marker.end(playerId)
        val endedAt = now()
        val s = abx
        val blind = mode == ComparisonMode.BLIND_ABX
        val answered = s?.answeredCount ?: 0
        val rec = ComparisonRunRecord(
            if (blind) ComparisonRunRecord.KIND_ABX else ComparisonRunRecord.KIND_AB, startedAt, endedAt, playerId, a.name.substringBefore(" - req - "),
            a.presetId, a.name, b.presetId, b.name, completed && blind, if (blind) shownTrials else 0, answered, s?.correctCount ?: 0,
            if (blind && answered > 0) s!!.pValue() else null, if (blind && answered > 0) s!!.verdict() else null, presses, if (blind) s!!.logJson() else null,
        )
        outcome = ComparisonOutcome(rec, if (blind && answered > 0) s!!.scoreText else null, rec.pValue, rec.verdict, s?.log ?: emptyList())
        progress("Comparison ended" + if (restored) "" else " (the speaker could not be put back)")
        onFinished(rec)
    }

    /**
     * Leaves the music as the user had it: a queue that was paused (or idle) at the start and plays now is paused again BEFORE the DSP is put
     * back (a DSP save restarts only a playing stream). A queue that was playing is not touched. A failed pause is logged and the DSP is restored anyway.
     */
    private fun pauseIfWeStartedIt() {
        val m = music ?: return
        if (musicAtStart?.kind != MusicKind.QUEUED) return
        try {
            if (m.read(playerId).kind == MusicKind.PLAYING) { m.pause(playerId); progress("Comparison: the queue was paused again, as it was") }
        } catch (e: Exception) { progress("Comparison: pausing the queue failed (${e.javaClass.simpleName}: ${e.message})") }
    }

    /** Puts the config from before back (gain off). Idempotent; after a lost connection it reconnects first and tries again, up to three times. */
    private fun restore(): Boolean {
        var last: Throwable? = null
        for (attempt in 0 until 3) {
            try {
                if (attempt > 0) { reconnect(); pause(RESTORE_RETRY_MS) }
                dsp.endComparison(playerId, before)
                return true
            } catch (e: Exception) { last = e; progress("Comparison: putting the speaker back failed (${e.javaClass.simpleName}: ${e.message})") }
        }
        progress("Comparison: giving up putting the speaker back (${last?.message})")
        return false
    }

    companion object {
        /** The fixed pause after every switch (the stream restarts on every DSP save; every switch has the same gap). */
        const val SWITCH_PAUSE_MS = 400L
        const val RESTORE_RETRY_MS = 1_000L
    }
}
