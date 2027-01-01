package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CompressionResult
import kotlin.math.ceil

/**
 * The step checklist of one spot (sweeps or moving mic), for the sheet that opens when a spot starts.
 *
 * It is built ONLY from what [MeasurementEngine] reports through its progress messages (the same lines the session log keeps), so a
 * step can never be shown as done before the engine said so. The plan (the list of steps still to come, shown as pending) comes from the
 * settings of the spot; a state changes only when an event arrives:
 *  - a step is RUNNING from the event that starts it, DONE from the event that ends it, FAILED when the engine says so (or the run fails or
 *    is stopped: [failed], [stopped]); steps that never ran stay PENDING until the run ends, then show as SKIPPED ("not run");
 *  - a sweep that is measured again (connection lost, speaker volume changed, analysis failed) gets a NEW line; the failed one stays;
 *  - the analysis of a sweep runs on a background worker next to the following steps: it is a line of its own under the sweep it belongs to.
 *
 * Adding a sub-step to every sweep (the timing reference, for example) is two lines in [SweepSteps]: a [SubDef] in
 * [SweepSteps.subs] (its place in the order) and a [Rule] in [SweepSteps.rules] (the engine message that starts or ends it).
 * Pure Kotlin (no clock of its own: every event carries the time), so it is unit-tested on the host.
 */
enum class StepState { PENDING, RUNNING, DONE, FAILED, WARN, SKIPPED }

/** What a step of the spot is. The spot card needs it to tell the steps that wait for the hands (sweeps, pauses) from those that do not. */
enum class StepKind { SPEAKER, EQ, CAPTURE, NUDGE, ANALYSE, COMPRESSION, RESULT }

/** What is measured: [mode] sweeps (n per spot) or moving mic ([movingSeconds] of pink noise). */
class StepPlan(
    /** The name the engine puts in front of its messages: "Spot 2 (main spot)", "Moving mic 1". */
    val name: String,
    val mode: MeasureMode,
    val kind: MeasureKind,
    val sweeps: Int = 3,
    val movingSeconds: Double = 45.0,
    /** The session's first spot: it holds the compression check (the engine plays 1, 1b, 1c in a raw session, skips the check in Refine). */
    val firstSpot: Boolean = false,
    /** True when the engine prepares the speaker first (this app's EQ switched off, or checked on for Refine): the session's first position. */
    val prepares: Boolean = false,
    /** The session's protective high-pass; the prepare row then also switches it on (and reads it back). */
    val highPass: app.roomeq.android.ma.HighPass? = null,
    /** What is done with the speaker's other EQ and which filters it concerns (described): the prepare row names them. Empty list: none, no text. */
    val otherEq: app.roomeq.android.ma.OtherEqMode = app.roomeq.android.ma.OtherEqMode.KEEP,
    val otherEqFilters: List<String> = emptyList(),
    /** How long the sound is recorded after its timing reference is found (the rest of the file): for the countdown only. */
    val recordSec: Double = 8.5,
    /** The title of the sheet ("Spot 2 of 4 (main spot)"). */
    val title: String = name,
) {
    val rawCheck: Boolean get() = mode == MeasureMode.SWEEP_SPOTS && firstSpot && kind == MeasureKind.RAW
}

/** One line of the sheet. [depth] 0 is a step, 1 a sub-step or a note under it. */
class StepLine(
    val depth: Int, val state: StepState, val title: String, val detail: String? = null,
    /** The wall-clock time (ms) a running step ends, when its length is known: the sheet counts down to it. */
    val endsAtMs: Long? = null,
    val note: Boolean = false,
    /** The kind of a step (depth 0); null on sub-steps and notes. */
    val kind: StepKind? = null,
) {
    fun countdownSec(nowMs: Long): Int? = endsAtMs?.takeIf { state == StepState.RUNNING }?.let { maxOf(0, ceil((it - nowMs) / 1000.0).toInt()) }
    override fun toString() = "${"  ".repeat(depth)}${state.name} $title${detail?.let { " — $it" } ?: ""}"
}

/** The sub-steps of a capture and the engine messages that move them: the one place to add a sub-step. */
internal object SweepSteps {
    class SubDef(val id: String, val title: String)

    enum class Op { START, DONE, FAIL, WARN }

    /** What a message does to the sub-step [id]. START also ends the sub-steps before it (running -> done, never started -> skipped). */
    class Act(
        val op: Op, val id: String,
        val title: ((MatchResult) -> String)? = null,
        val detail: ((MatchResult) -> String?)? = null,
        val seconds: ((MatchResult, StepPlan) -> Double?)? = null,
    )

    class Rule(val re: Regex, vararg val acts: Act)

    private fun num(s: String) = s.trim().removeSuffix(" s").toDoubleOrNull()

    /** A sweep capture, in order. */
    val subs = listOf(
        SubDef("listen", "Listen to the room"),
        SubDef("play", "Play the sweep"),
        SubDef("detect", "Sound detected"),
        // REW-style timing reference before every sweep, 1b and 1c included
        SubDef("ref", "Timing reference found"),
        SubDef("record", "Record the sweep"),
        SubDef("stop", "Stop and clear the queue"),
    )

    val rules = listOf(
        Rule(Regex("""^Mic started \(.*\); recording (\d+(?:\.\d+)?) s of room noise"""),
            Act(Op.START, "listen", { "Listen to the room for ${it.groupValues[1]} s" }, seconds = { m, _ -> num(m.groupValues[1]) })),
        Rule(Regex("""^Starting the test sound:"""), Act(Op.START, "play")),
        Rule(Regex("""^Music Assistant reports .* playing after (.+)$"""),
            Act(Op.DONE, "play", detail = { "Music Assistant reports it playing after ${it.groupValues[1]}" }), Act(Op.START, "detect")),
        Rule(Regex("""^Sound detected (\S+ s) after (?:the play command|the room-noise recording ended)"""),
            Act(Op.DONE, "detect", { "Sound detected after ${it.groupValues[1]}" }),
            Act(Op.START, "ref", { "Wait for the timing reference" })),
        Rule(Regex("""^Timing reference found (\S+ ms) after the play command"""),
            Act(Op.DONE, "ref", { "Timing reference found" }, detail = { "at ${it.groupValues[1]} after the play command" }),
            Act(Op.START, "record", seconds = { _, p -> p.recordSec })),
        Rule(Regex("""^Timing reference not found within (\S+ s) of the (?:sound|play command)"""),
            Act(Op.WARN, "ref", { "Timing reference not found" }, detail = { "sweep placed by the sound level instead (less exact)" }),
            Act(Op.START, "record", seconds = { _, p -> p.recordSec })),
        Rule(Regex("""^No sound within (.+?) after the play command"""), Act(Op.FAIL, "detect", detail = { it.groupValues[0] })),
        Rule(Regex("""^Capture done: (.+?) recorded"""), Act(Op.DONE, "record", detail = { "${it.groupValues[1]} recorded" })),
        Rule(Regex("""^Stopping playback and clearing the queue"""), Act(Op.START, "stop")),
        Rule(Regex("""^Queue stopped and cleared"""), Act(Op.DONE, "stop")),
        Rule(Regex("""^Could not stop/clear the queue: (.*)"""), Act(Op.WARN, "stop", detail = { it.groupValues[1] })),
    )

    /** A moving-mic capture, in order: the same listen, play and detect, then the pink noise with its countdown. */
    val movingSubs = listOf(
        SubDef("listen", "Listen to the room"),
        SubDef("play", "Play the pink noise"),
        SubDef("detect", "Sound detected"),
        SubDef("move", "Move the mic slowly around the listening area"),
        SubDef("stop", "Stop and clear the queue"),
    )

    val movingRules: List<Rule> = rules.filter { r -> r.acts.none { it.id == "record" || it.id == "ref" } } + listOf(
        Rule(Regex("""^test sound heard - move the mic slowly"""),
            Act(Op.START, "move", seconds = { _, p -> p.movingSeconds })),
        Rule(Regex("""^Capture done: (.+?) of pink noise integrated"""), Act(Op.DONE, "move", detail = { "${it.groupValues[1]} of pink noise" })),
    )
}

/** A row of the checklist without its texts, for [SpotSteps]. */
internal class StepFact(
    val kind: StepKind, label: String?, val state: StepState, val detail: String?, val endsAtMs: Long?, val subs: List<Part>,
    /** Why the analysis of this sweep failed; null: it did not. */
    val analysisFailure: String?,
    /** The same as the engine said it, an exception's name in front when it is technical text. */
    val analysisRaw: String?,
    /** The engine said it does this capture once more. */
    val repeatComing: Boolean,
) {
    class Part(val id: String, val state: StepState, val endsAtMs: Long?)
    /** The sweep this row is a try of: "2" for sweep 2 and for its redo. */
    val base: String = label.orEmpty().removeSuffix(StepChecklist.REDO_SUFFIX)
    /** The first spot's two extra sweeps (compression check only). */
    val extra: Boolean get() = base == "1b" || base == "1c"
}

class StepChecklist(val plan: StepPlan) {
    private class Sub(val id: String, var title: String, var state: StepState = StepState.PENDING, var detail: String? = null, var endsAtMs: Long? = null) {
        /** What the engine said when it failed, before the exception's name was taken off [detail]. */
        var raw: String? = null
    }

    private class Row(val kind: StepKind, var title: String, val label: String? = null, var state: StepState = StepState.PENDING) {
        var detail: String? = null
        var endsAtMs: Long? = null
        val subs = ArrayList<Sub>()
        /** The analysis of this capture, on the background worker. */
        var background: Sub? = null
        /** "found at 1234 ms, clock offset +42.3 ppm (corrected)", reported by the analysis. */
        var timing: String? = null
        val notes = ArrayList<String>()
        /** The engine said it does this (discarded) capture once more. */
        var repeatComing = false
    }

    private val rows = ArrayList<Row>()
    private var cur: Row? = null            // the capture row that sub-step messages go to
    private var redoNext: Row? = null       // a "redo sweep k" row waiting for its "sweep k of n" message
    private var failReason: String? = null  // why the capture just discarded was discarded: the reason on its line
    var ended = false; private set
    /** Why the spot did not finish ([failed], [stopped]); null while it runs and after [finish]. */
    var failure: String? = null; private set
    /** The next sweep waits until the analysis of the earlier ones has caught up. */
    internal var catchingUp = false; private set
    /** A repeat at the end of the spot waits for the user's tap; [settling]: tapped, the short pause before it records. */
    internal var waitingForReady = false; private set
    internal var settling = false; private set
    /** The name without its side: the engine's moving-mic messages leave the side out. */
    private val spotName = Side.entries.fold(plan.name) { n, s -> n.removeSuffix(" \u00B7 ${s.word}") }

    private val subDefs get() = if (plan.mode == MeasureMode.SWEEP_SPOTS) SweepSteps.subs else SweepSteps.movingSubs
    private val subRules get() = if (plan.mode == MeasureMode.SWEEP_SPOTS) SweepSteps.rules else SweepSteps.movingRules

    init {
        rows += Row(StepKind.SPEAKER, "Check the speaker and volume")
        if (plan.prepares) rows += Row(StepKind.EQ, run {
            val parts = listOfNotNull(
                plan.highPass?.let { "switch on the high-pass (${it.text().replace('\u00A0', ' ')})" },
                if (plan.kind == MeasureKind.RAW) "switch off this app's fit (raw measurements only)" else "check this app's fit is on (refine measures with it on)",
                OtherEqRules.checklistText(plan.otherEq, plan.otherEqFilters)?.replaceFirstChar { it.lowercase() },
            )
            parts.joinToString("; ").replaceFirstChar { it.uppercase() }
        })
        if (plan.mode == MeasureMode.SWEEP_SPOTS) {
            val labels = ArrayList<String>()
            labels += "1"; if (plan.rawCheck) { labels += "1b"; labels += "1c" }
            for (i in 2..plan.sweeps) labels += "$i"
            for ((k, l) in labels.withIndex()) {
                rows += captureRow(l)
                if (k + 1 < labels.size && !(plan.rawCheck && (l == "1" || l == "1b"))) rows += Row(StepKind.NUDGE, "Pause between sweeps")
            }
            rows += Row(StepKind.ANALYSE, "Analyze the spot (response, noise, distortion)")
            if (plan.firstSpot) rows += Row(StepKind.COMPRESSION, "Compression check")
        } else {
            rows += Row(StepKind.CAPTURE, "Pink noise with the mic moving").also { r -> subDefs.forEach { r.subs += Sub(it.id, it.title) } }
            rows += Row(StepKind.ANALYSE, "Analyze the capture (response, noise)")
        }
        rows += Row(StepKind.RESULT, "Result")
    }

    private fun sweepTitle(l: String) = when (l) {
        "1b" -> "Sweep 1b: repeat at full level (used only for the compression check)"
        "1c" -> "Sweep 1c: ${nb("6 dB")} quieter (used only for the compression check)"
        "1" -> "Sweep 1 of ${plan.sweeps}"
        else -> "Sweep $l of ${plan.sweeps}"
    }

    private fun captureRow(label: String, title: String = sweepTitle(label)) = Row(StepKind.CAPTURE, title, label).also { r -> subDefs.forEach { r.subs += Sub(it.id, it.title) } }

    // ---------------------------------------------------------------- events

    /** The speaker was read and the volume checked before the sheet opened (preflight): "volume 32 %". */
    fun speakerChecked(volumeText: String) {
        rows.first { it.kind == StepKind.SPEAKER }.apply { state = StepState.DONE; detail = "volume $volumeText" }
    }

    /** One progress message of the engine, at wall-clock time [nowMs]. Messages that are no step are ignored. */
    fun onProgress(raw: String, nowMs: Long) {
        if (ended) return
        val msg = raw.replace('\u00A0', ' ')
        val own = listOf(plan.name, spotName).map { "$it: " }.firstOrNull { msg.startsWith(it) }
        if (own != null) spotEvent(msg.removePrefix(own), nowMs) else plainEvent(msg, nowMs)
    }

    private fun spotEvent(m: String, now: Long) {
        Regex("""^hold the mic still for the next 3 sweeps \(about (\d+) s\)""").find(m)?.let { closePrep(); return }
        Regex("""^sweep (\d+) of \d+$""").find(m)?.let { openSweep(it.groupValues[1], now); return }
        if (m.startsWith("sweep 1b -")) { openSweep("1b", now); return }
        if (m.startsWith("sweep 1c -")) { openSweep("1c", now); return }
        Regex("""^nudge the mic a few inches now \(next sweep in (\d+) s\)""").find(m)?.let { nudge(it.groupValues[1].toDouble(), now); return }
        Regex("""^redo sweep (\S+) of \d+$""").find(m)?.let { redo(it.groupValues[1]); return }
        Regex("""^waiting for Ready before sweep (\S+) is measured again$""").find(m)?.let { waitForReady(it.groupValues[1]); return }
        Regex("""^Ready tapped after (\d+) s; hold the mic still, sweep (\S+) is measured again in (\d+) s$""").find(m)?.let { x ->
            readyTapped(x.groupValues[1].toLong(), x.groupValues[2], x.groupValues[3].toDouble(), now); return
        }
        if (m.startsWith("waiting for the analysis to catch up")) { catchingUp = true; return }
        if (m.startsWith("analyzing spot")) { closeCapture(); closePrep(); rows.first { it.kind == StepKind.ANALYSE }.apply { state = StepState.RUNNING; detail = "waiting for the last sweeps to finish analyzing" }; return }
        Regex("""^timing of sweep (.+?): (.*)$""").find(m)?.let { x -> timing(x.groupValues[1], x.groupValues[2]); return }
        Regex("""^analyzing sweep (.+?) failed \((.*)\)$""").find(m)?.let { x -> background(x.groupValues[1], create = true) { it.state = StepState.FAILED; it.detail = plain(x.groupValues[2]); it.raw = x.groupValues[2] }; return }
        Regex("""^analyzing sweep (.+)$""").find(m)?.let { x -> background(x.groupValues[1], create = true) { it.state = StepState.RUNNING; it.detail = null }; return }
        Regex("""^analyzed sweep (.+) in (.+)$""").find(m)?.let { x -> background(x.groupValues[1]) { it.state = StepState.DONE; it.detail = "analyzed in ${x.groupValues[2]}" }; return }
        Regex("""^compression check: (.*)$""").find(m)?.let { compression(it.groupValues[1].substringBefore(";").trim()); return }
        if (m.startsWith(CompressionResult.SKIPPED_TEXT.substringBefore(" because"))) { compression(m); return }
        if (m.contains("test sound heard") || Regex("""^\d+ of \d+ s integrated$""").containsMatchIn(m)) { movingEvent(m, now); return }
    }

    private fun movingEvent(m: String, now: Long) {
        if (plan.mode != MeasureMode.MOVING_MIC) return
        val row = cur ?: return
        if (m.startsWith("test sound heard")) { applyRules(row, m, now); return }
        val x = Regex("""^(\d+) of (\d+) s integrated$""").find(m) ?: return
        val move = row.subs.first { it.id == "move" }
        if (move.state != StepState.RUNNING) return
        val have = x.groupValues[1].toDouble(); val total = x.groupValues[2].toDouble()
        move.detail = "${x.groupValues[1]} of ${x.groupValues[2]} s integrated"
        move.endsAtMs = now + ((total - have) * 1000).toLong()
    }

    private fun plainEvent(m: String, now: Long) {
        // preparing the speaker (the session's first position)
        if (plan.prepares && prepEvent(m, now)) return
        // a capture that is discarded and done again, or whose connection failed
        Regex("""^Discarding this capture(?: again)?: (.*)$""").find(m)?.let { discard(it.groupValues[1]); return }
        Regex("""^Connection to Music Assistant failed during (.*?): (.*)$""").find(m)?.let {
            discard("the connection to Music Assistant failed: ${it.groupValues[2]}")
            // the engine says this only when it reconnects and does the capture once more; its "once more" line comes after the reconnect
            cur?.repeatComing = true
            return
        }
        if (m.startsWith("Mic started")) { micStarted(m, now); return }
        if (ONCE_MORE.containsMatchIn(m)) cur?.repeatComing = true
        cur?.let { applyRules(it, m, now) }
    }

    private fun prepEvent(m: String, now: Long): Boolean {
        val eq = rows.firstOrNull { it.kind == StepKind.EQ } ?: return false
        if (eq.state == StepState.DONE || eq.state == StepState.FAILED) return false
        fun run() { if (eq.state == StepState.PENDING) eq.state = StepState.RUNNING }
        when {
            m.startsWith("Reading the DSP config of ") -> run()
            m.startsWith(PrepMessages.SWITCHED_OFF) -> { run(); eq.detail = "switched off" }
            m.startsWith(PrepMessages.NONE_ON) -> { run(); eq.detail = "none on the speaker, nothing to switch off" }
            m.startsWith(PrepMessages.IS_ON) -> { run(); eq.detail = "on" }
            m.startsWith(PrepMessages.BACK_ON) -> { run(); eq.detail = "was off, switched back on" }
            m.startsWith("High-pass ") -> { run(); eq.detail = (eq.detail?.let { "$it; " } ?: "") + if (m.contains("is on for")) "high-pass on, read back" else "high-pass written" }
            m.startsWith("Chain that will run") -> run()
            m.startsWith("Settling for ") -> { run(); Regex("""^Settling for (\S+) s""").find(m)?.let { eq.endsAtMs = now + ((it.groupValues[1].toDoubleOrNull() ?: 0.0) * 1000).toLong() } }
            m.startsWith(PrepMessages.SWITCH_OFF_FAILED) || m.startsWith(PrepMessages.PREPARING_FAILED) -> { eq.state = StepState.FAILED; eq.detail = m; eq.endsAtMs = null }
            else -> return false
        }
        return true
    }

    private fun closePrep() {
        rows.firstOrNull { it.kind == StepKind.EQ }?.let { if (it.state == StepState.RUNNING) { it.state = StepState.DONE; it.endsAtMs = null } }
        rows.firstOrNull { it.kind == StepKind.SPEAKER }?.let { if (it.state == StepState.RUNNING) it.state = StepState.DONE }
    }

    private fun closeCapture() {
        cur?.let { if (it.state == StepState.RUNNING) { it.state = StepState.DONE; it.subs.forEach { s -> s.endsAtMs = null } } }
        cur = null
    }

    private fun closeNudges() {
        rows.filter { it.kind == StepKind.NUDGE && it.state == StepState.RUNNING }.forEach { it.state = StepState.DONE; it.endsAtMs = null }
    }

    private fun suffixIndex() = rows.indexOfFirst { it.kind == StepKind.ANALYSE }.let { if (it < 0) rows.size - 1 else it }

    private fun openSweep(label: String, now: Long) {
        closeCapture(); closePrep(); closeNudges(); catchingUp = false
        val row = redoNext?.also { redoNext = null }
            ?: rows.firstOrNull { it.kind == StepKind.CAPTURE && it.label == label && it.state == StepState.PENDING }
            ?: captureRow(label).also { rows.add(suffixIndex(), it) }   // a sweep the plan did not have: shown, as it happened
        row.state = StepState.RUNNING; cur = row; failReason = null
    }

    private fun nudge(sec: Double, now: Long) {
        closeCapture(); closePrep(); closeNudges()
        val row = rows.firstOrNull { it.kind == StepKind.NUDGE && it.state == StepState.PENDING }
            ?: Row(StepKind.NUDGE, "Pause between sweeps").also { rows.add(suffixIndex(), it) }
        row.state = StepState.RUNNING; row.endsAtMs = now + (sec * 1000).toLong()
    }

    private fun waitForReady(label: String) {
        closeCapture(); closePrep(); closeNudges(); catchingUp = false
        waitingForReady = true
        rows.add(suffixIndex(), Row(StepKind.NUDGE, "Wait for Ready, then sweep $label again").also { it.state = StepState.RUNNING })
    }

    private fun readyTapped(waitedSec: Long, label: String, settleSec: Double, now: Long) {
        rows.lastOrNull { it.kind == StepKind.NUDGE && it.state == StepState.RUNNING }?.detail = "Ready tapped after $waitedSec\u00A0s"
        closeNudges()
        waitingForReady = false; settling = true
        rows.add(suffixIndex(), Row(StepKind.NUDGE, "Hold the mic still before sweep $label").also { it.state = StepState.RUNNING; it.endsAtMs = now + (settleSec * 1000).toLong() })
    }

    private fun redo(label: String) {
        closeCapture(); closeNudges(); waitingForReady = false; settling = false
        val row = captureRow("$label$REDO_SUFFIX", "Redo sweep $label of ${plan.sweeps}")
        rows.add(suffixIndex(), row); redoNext = row
    }

    private fun micStarted(m: String, now: Long) {
        closePrep()
        if (cur == null && plan.mode == MeasureMode.MOVING_MIC) cur = rows.first { it.kind == StepKind.CAPTURE }.also { it.state = StepState.RUNNING }
        val row = cur ?: return
        val listen = row.subs.firstOrNull { it.id == "listen" }
        // the capture starts again (discarded, or the connection broke): the first try stays as a failed line, the new one follows it
        if (listen != null && (listen.state != StepState.PENDING || row.state == StepState.FAILED)) {
            if (row.state != StepState.FAILED) fail(row, failReason ?: "the capture was started again")
            val tries = rows.count { it.kind == StepKind.CAPTURE && it.label == row.label && it.title.startsWith(row.title.substringBefore(" (try ")) } + 1
            val again = captureRow(row.label ?: "", "${row.title.substringBefore(" (try ")} (try $tries)")
            rows.add(rows.indexOf(row) + 1, again); again.state = StepState.RUNNING; cur = again
        }
        failReason = null
        applyRules(cur!!, m, now)
    }

    private fun discard(why: String) {
        failReason = why
        cur?.let { if (it.state != StepState.FAILED) fail(it, why) }
    }

    private fun fail(row: Row, why: String) {
        row.state = StepState.FAILED; row.detail = why; row.endsAtMs = null
        row.subs.forEach { s -> if (s.state == StepState.RUNNING) { s.state = StepState.FAILED; s.detail = why }; s.endsAtMs = null }
    }

    private fun applyRules(row: Row, m: String, now: Long) {
        for (rule in subRules) {
            val x = rule.re.find(m) ?: continue
            for (a in rule.acts) act(row, a, x, now)
            return
        }
    }

    private fun act(row: Row, a: SweepSteps.Act, x: MatchResult, now: Long) {
        val idx = subDefs.indexOfFirst { it.id == a.id }
        if (idx < 0) return
        val sub = row.subs[idx]
        a.title?.let { sub.title = it(x) }
        when (a.op) {
            SweepSteps.Op.START -> {
                for (i in 0 until idx) row.subs[i].let { s ->
                    if (s.state == StepState.RUNNING) { s.state = StepState.DONE; s.endsAtMs = null }
                    else if (s.state == StepState.PENDING) { s.state = StepState.SKIPPED; s.detail = "not run" }
                }
                sub.state = StepState.RUNNING; sub.endsAtMs = a.seconds?.invoke(x, plan)?.let { now + (it * 1000).toLong() }
            }
            SweepSteps.Op.DONE -> { sub.state = StepState.DONE; sub.endsAtMs = null; a.detail?.let { sub.detail = it(x) } }
            SweepSteps.Op.FAIL -> { sub.state = StepState.FAILED; sub.endsAtMs = null; sub.detail = a.detail?.invoke(x); fail(row, sub.detail ?: "failed") }
            SweepSteps.Op.WARN -> { sub.state = StepState.WARN; sub.endsAtMs = null; sub.detail = a.detail?.invoke(x) }
        }
    }

    private fun rowFor(label: String): Row? =
        rows.lastOrNull { it.kind == StepKind.CAPTURE && it.label == label && it.state != StepState.PENDING && it.state != StepState.FAILED }
            ?: rows.lastOrNull { it.kind == StepKind.CAPTURE && it.label == label && it.state != StepState.PENDING }

    /** The analysis placed the sweep: where the timing reference was and the clock offset (or that the sound level was used). */
    private fun timing(label: String, text: String) {
        val row = rowFor(label) ?: return
        row.timing = text
        row.subs.firstOrNull { it.id == "ref" }?.let { if (it.state == StepState.DONE) it.detail = text }
    }

    private fun background(label: String, create: Boolean = false, f: (Sub) -> Unit) {
        val row = rowFor(label) ?: return
        val sub = row.background ?: if (create) Sub("analyze", "Analyze the sweep (in the background)").also { row.background = it } else return
        f(sub)
    }

    private fun compression(text: String) {
        closeCapture()
        val row = rows.firstOrNull { it.kind == StepKind.COMPRESSION } ?: return
        row.detail = text
        row.state = when {
            text.startsWith("No compression found") -> { row.detail = "OK: no compression found"; StepState.DONE }
            text.startsWith("Compresses") -> { row.detail = "Compression found: the speaker compresses at this volume"; StepState.WARN }
            text.startsWith(CompressionResult.NOT_RELIABLE_TEXT.substringBefore(";")) -> StepState.WARN
            else -> StepState.SKIPPED   // skipped in Refine, or not judged: said in words, not a warning
        }
    }

    /** The spot is measured: [warnings] are the spot's own warnings; [analysisMs] the sweeps' analysis time added up. */
    fun finish(warnings: List<String>, analysisMs: Long = 0) {
        if (ended) return
        closeCapture(); closePrep(); closeNudges()
        rows.firstOrNull { it.kind == StepKind.ANALYSE }?.let {
            it.state = StepState.DONE; it.detail = if (analysisMs > 0) "${nb(String.format(java.util.Locale.US, "%.1f s", analysisMs / 1000.0))} of analysis, all sweeps" else null
        }
        rows.firstOrNull { it.kind == StepKind.COMPRESSION }?.let { if (it.state == StepState.PENDING) it.state = StepState.SKIPPED.also { _ -> it.detail = "no result reported" } }
        rows.last().apply {
            if (warnings.isEmpty()) { state = StepState.DONE; title = "Result: OK" }
            else { state = StepState.WARN; title = "Result: ${if (warnings.size == 1) "1 warning" else "${warnings.size} warnings"}"; notes += warnings }
        }
        ended = true
    }

    /** The user pressed Stop. */
    fun stopped() = end("Stopped", "stopped by you")

    /** The run failed with [reason] (the error text). */
    fun failed(reason: String) = end("Failed", plain(reason))

    private fun end(label: String, why: String) {
        if (ended) return
        waitingForReady = false; settling = false
        // whatever was running is what stopped: it carries the reason; the rest never ran
        fun stopRow(r: Row) {
            val captured = r.kind == StepKind.CAPTURE && r.state == StepState.RUNNING && r.subs.none { it.state == StepState.RUNNING } && r.subs.any { it.id == "stop" && it.state == StepState.DONE }
            if (captured) { r.state = StepState.DONE; return }
            if (r.state == StepState.RUNNING) { r.state = StepState.FAILED; r.detail = r.detail ?: why; r.endsAtMs = null }
            r.subs.forEach { s -> if (s.state == StepState.RUNNING) { s.state = StepState.FAILED; s.detail = why }; s.endsAtMs = null }
            if (r.subs.any { it.state == StepState.FAILED } && r.state != StepState.FAILED) { r.state = StepState.FAILED; r.detail = r.detail ?: why }
            r.background?.let { if (it.state == StepState.RUNNING) { it.state = StepState.FAILED; it.detail = why } }
        }
        rows.forEach { stopRow(it) }
        rows.forEach { r ->
            if (r.state == StepState.PENDING && r.kind != StepKind.RESULT) { r.state = StepState.SKIPPED; r.detail = "not run" }
            r.subs.forEach { s -> if (s.state == StepState.PENDING) { s.state = StepState.SKIPPED; s.detail = "not run" } }
        }
        rows.last().apply { state = StepState.FAILED; title = "Result: $label"; detail = why }
        failure = why
        ended = true
    }

    // ---------------------------------------------------------------- what the sheet shows

    /**
     * The lines to show, top to bottom. A step that is done is ONE line (its sub-steps folded into its detail); one that is running or
     * failed shows its sub-steps; pending steps are one line each.
     */
    fun lines(): List<StepLine> {
        val out = ArrayList<StepLine>()
        for (r in rows) {
            val open = r.state == StepState.RUNNING || r.state == StepState.FAILED
            val bg = r.background
            val shown = if (r.kind == StepKind.CAPTURE && r.state == StepState.DONE && bg?.state == StepState.FAILED) StepState.WARN else r.state
            // a failed sweep shows its reason on the failed sub-step; the sweep's own line repeats it only when no sub-step carries it
            val detail = if (r.kind == StepKind.CAPTURE && r.state == StepState.DONE) foldedDetail(r)
                else if (r.subs.any { it.state == StepState.FAILED && it.detail == r.detail }) null else r.detail
            out += StepLine(0, shown, nb(r.title), detail?.let { nb(it) }, r.endsAtMs.takeIf { r.state == StepState.RUNNING }, kind = r.kind)
            if (r.kind == StepKind.CAPTURE && open) {
                r.subs.forEach { out += StepLine(1, it.state, nb(it.title), it.detail?.let { d -> nb(d) }, it.endsAtMs) }
            }
            if (r.kind == StepKind.CAPTURE && bg != null && (open || r.state == StepState.DONE && bg.state == StepState.RUNNING || bg.state == StepState.FAILED)) {
                out += StepLine(1, bg.state, bg.title, bg.detail?.let { nb(it) })
            }
            r.notes.forEach { out += StepLine(1, StepState.WARN, nb(it), note = true) }
        }
        return out
    }

    /** A done sweep as one line: the sound's time and where its analysis stands. */
    private fun foldedDetail(r: Row): String? {
        val detect = r.subs.firstOrNull { it.id == "detect" && it.state == StepState.DONE }?.title?.replaceFirstChar { c -> c.lowercase() }
        val move = r.subs.firstOrNull { it.id == "move" && it.state == StepState.DONE }?.detail
        // a running or failed analysis has its own line under the sweep (with the reason): the folded line adds only a finished one
        val bg = r.background?.takeIf { it.state == StepState.DONE }?.detail
        // The timing reference row ("timing reference found at 1234 ms, clock offset +42.3 ppm (corrected)")
        val ref = r.timing?.let { "timing reference $it" }
            ?: r.subs.firstOrNull { it.id == "ref" && it.state == StepState.WARN }?.let { "timing reference not found" }
            ?: r.subs.firstOrNull { it.id == "ref" && it.state == StepState.DONE }?.let { "timing reference found" }
        return listOfNotNull(move ?: detect, ref, bg).joinToString(" · ").ifEmpty { null }
    }

    /** The rows as they stand, for the popup's plain steps ([SpotSteps]). */
    internal fun facts(): List<StepFact> = rows.map { r ->
        StepFact(r.kind, r.label, r.state, r.detail, r.endsAtMs, r.subs.map { StepFact.Part(it.id, it.state, it.endsAtMs) },
            r.background?.takeIf { it.state == StepState.FAILED }?.let { it.detail ?: "" }, r.background?.raw, r.repeatComing)
    }

    /** One text of the whole checklist, for the tests and the session log. */
    fun dump(): String = lines().joinToString("\n")

    companion object {
        /** Ends the label of a sweep that is measured again after its analysis failed. */
        internal const val REDO_SUFFIX = " (redo)"
        /** "... letting the room go quiet for 3 s, then doing the sweep once more": the discarded capture is done again. */
        private val ONCE_MORE = Regex("""\bthen doing .+ once more\b""")
        private val EXCEPTION = Regex("""^[A-Z][A-Za-z]*(Exception|Error): """)
        /** The reason without a leading exception class name ("NoSignalException: No sound ..." -> "No sound ..."): the sheet is for people. */
        fun plain(s: String) = s.replace(EXCEPTION, "").replaceFirstChar { it.uppercase() }
        private val UNIT = Regex("""(\d) (s|ms|dB|dBFS|%|Hz|kHz|ppm)(?![A-Za-z])""")
        /** A non-breaking space between a number and its unit, so a line wrap never splits them. */
        fun nb(s: String) = s.replace(UNIT, "$1\u00A0$2")
    }
}
