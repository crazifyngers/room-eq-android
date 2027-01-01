package app.roomeq.android.engine

import kotlin.math.ceil

/** How one line of the spot's popup stands. REPEATED: this try was thrown away and is done again; NOT_USED: thrown away, the spot does not need it. */
enum class PlainState { WAITING, RUNNING, DONE, REPEATED, NOT_USED, FAILED, NOT_RUN }

/** The three phases of a sweep that is recorded now. */
enum class SweepPhase { NOISE, PLAYING, SAVING }

/** What a line of the popup is about. */
enum class PlainKind { CHECK, SWEEP, RESULT }

/** One line of the spot's popup, in plain words. */
class PlainStep(
    val kind: PlainKind, val title: String, val state: PlainState,
    /** "Step [number] of n": a repeat has the number of the sweep it repeats. */
    val number: Int,
    /** The small line under the title (why a try was not used, what to do before this sweep); null: none. */
    val note: String? = null,
    /** The phase of a sweep that runs now; null: it has not begun to record. */
    val phase: SweepPhase? = null,
    /** True in the pause before this sweep: the mic is to be moved now. */
    val pause: Boolean = false,
    /** "Repeating sweep 2" on a repeated sweep; null on a first try. */
    val repeating: String? = null,
    /** The wall-clock time (ms) the running part ends, when its length is known. */
    val endsAtMs: Long? = null,
) {
    override fun toString() = "$state $title" + (phase?.let { " [$it]" } ?: "") + (note?.let { " ($it)" } ?: "")
}

/**
 * The steps of a spot as its popup lists them: one line per real step, all of them from the start. It is made from [StepChecklist] each
 * time and keeps nothing of its own, so it can never be ahead of the engine. The checklist's own lines ([StepChecklist.lines]) keep the
 * technical wording for Details; this is the only place that says them plainly:
 *  - "Check the speaker" is the speaker, EQ and high-pass set-up together; "Check the result" is the analysis, the compression check and the result;
 *  - the two extra sweeps of the first spot are "Same sweep again" and "Quieter sweep";
 *  - a try that was thrown away stays as a line with its reason, and its repeat is a new line ("Sweep 2 again").
 */
class SpotSteps private constructor(
    val steps: List<PlainStep>,
    /** How many steps the spot has (repeats are not counted). */
    val total: Int,
    val ended: Boolean,
    /** Why the spot did not finish (null: it runs, or it finished). */
    val failure: String?,
    private val moving: Boolean,
    private val catchingUp: Boolean,
    /** A repeat waits for the user to tap Ready: nothing records and nothing is counted down. */
    val waitingForReady: Boolean = false,
) {
    /** The step that runs now, or the one that failed; null before the first and after the last. */
    val current: PlainStep? = steps.firstOrNull { it.state == PlainState.RUNNING } ?: steps.firstOrNull { it.state == PlainState.FAILED }

    /** The step the spot is at ("Step 3 of 5"). */
    val number: Int get() = current?.number ?: steps.firstOrNull { it.state == PlainState.WAITING }?.number ?: total

    /** The line under the instruction: what happens now and the time left ("Playing the sweep \u00B7 4 s left"); why the spot did not finish once it failed. */
    fun status(nowMs: Long): String {
        failure?.let { return it }
        val c = current ?: return if (ended) "Spot measured" else "Starting"
        val left = c.endsAtMs?.let { ceil((it - nowMs) / 1000.0).toInt() }?.takeIf { it > 0 }?.let { "$it\u00A0s" }
        fun timed(what: String) = if (left == null) what else "$what \u00B7 $left left"
        return when {
            c.kind == PlainKind.CHECK -> timed("Checking the speaker")
            c.kind == PlainKind.RESULT -> "Checking the result"
            catchingUp -> "Checking the last sweep first"
            waitingForReady -> "Tap Ready when the mic is back"
            c.pause && c.repeating != null -> if (left == null) c.repeating else "${c.repeating} in $left"
            c.pause -> if (left == null) "The next sweep starts now" else "Next sweep in $left"
            c.repeating != null -> c.phase?.let { p -> "${c.repeating} \u00B7 ${PHASE.getValue(p).lowercase()}" + (left?.let { ", $it" } ?: "") }
                ?: if (left == null) c.repeating else "${c.repeating} in $left"
            else -> when (c.phase) {
                SweepPhase.NOISE -> timed("Listening to the room")
                SweepPhase.PLAYING -> timed(if (moving) "Playing the test sound" else "Playing the sweep")
                SweepPhase.SAVING -> "Saving the recording"
                null -> "Getting ready"
            }
        }
    }

    companion object {
        /** The phases by name, in order. */
        val PHASE: Map<SweepPhase, String> = linkedMapOf(SweepPhase.NOISE to "Room noise", SweepPhase.PLAYING to "Playing", SweepPhase.SAVING to "Saving")
        const val MOVE_FIRST = "Move the mic a few inches first"
        const val BACK_FIRST = "Move the mic back to this spot first"
        const val STRAIN = "Checks that the speaker isn't straining"

        fun of(m: StepChecklist): SpotSteps {
            val rows = m.facts()
            val moving = m.plan.mode == MeasureMode.MOVING_MIC
            val sweeps = rows.filter { it.kind == StepKind.CAPTURE }
            val out = ArrayList<PlainStep>()
            out += checkStep(rows, started = sweeps.any { it.state != StepState.PENDING }, ended = m.ended)

            // the sweeps, each repeat a line of its own; a repeat the engine has announced but not begun is listed at once
            val lastTry = sweeps.associateBy { it.base }   // the last one wins
            // the sweeps were not all done when the run stopped: in a sweep, or in the pause before one. The engine measures a sweep whose analysis
            // failed again only after the last one, so a sweep that was still being analyzed then is not where the run stopped
            val stoppedInSweep = sweeps.any { it.state == StepState.SKIPPED || it.state == StepState.FAILED && lastTry[it.base] === it }
            val number = HashMap<String, Int>(); val tries = HashMap<String, Int>()
            val later = ArrayList<PlainStep>()
            fun line(base: String, state: PlainState, note: String?, phase: SweepPhase? = null, endsAt: Long? = null): PlainStep {
                val no = number.getOrPut(base) { number.size + 2 }
                val n = (tries[base] ?: 0) + 1; tries[base] = n
                return PlainStep(PlainKind.SWEEP, titleOf(base, n, m.plan, moving), state, no, note, phase, repeating = if (n > 1) repeatingOf(base, moving) else null, endsAtMs = endsAt)
            }
            for (r in sweeps) {
                val last = lastTry[r.base] === r
                val state = when (r.state) {
                    // a repeat of a sweep that was all recorded ("redo sweep 1 of 3") is announced right before it starts
                    StepState.PENDING -> if (r.base in tries) PlainState.RUNNING else PlainState.WAITING
                    StepState.RUNNING -> PlainState.RUNNING
                    StepState.SKIPPED -> PlainState.NOT_RUN
                    StepState.FAILED -> if (!last || r.repeatComing && !m.ended) PlainState.REPEATED else PlainState.FAILED
                    StepState.DONE, StepState.WARN -> when {
                        r.analysisFailure == null -> PlainState.DONE
                        !last -> PlainState.REPEATED
                        // the run stopped at another sweep while this one was still being analyzed
                        m.failure != null && stoppedInSweep && r.analysisFailure == m.failure -> PlainState.DONE
                        // the engine measures a normal sweep again; without the extra ones only the compression check is not judged
                        r.extra -> PlainState.NOT_USED
                        !m.ended -> PlainState.REPEATED
                        m.failure == null -> PlainState.DONE
                        stoppedInSweep -> PlainState.NOT_USED
                        else -> PlainState.FAILED
                    }
                }
                val note = when (state) {
                    PlainState.REPEATED, PlainState.NOT_USED -> if (r.state == StepState.FAILED) notUsed(r.detail) else notAnalyzed(r.analysisRaw)
                    PlainState.FAILED -> STOPPED_HERE
                    PlainState.NOT_RUN -> NOT_RUN
                    else -> if (r.extra) STRAIN else null
                }
                val phase = if (state == PlainState.RUNNING) phaseOf(r, moving) else null
                out += line(r.base, state, note, phase, if (phase == null) null else r.subs.firstOrNull { it.state == StepState.RUNNING }?.endsAtMs)
                if (last && !m.ended && state == PlainState.REPEATED) {
                    if (r.state == StepState.FAILED) out += line(r.base, PlainState.RUNNING, null) else later += line(r.base, PlainState.WAITING, null)
                }
            }
            out += later

            // the pause belongs to the sweep that follows it. A sweep whose analysis failed is repeated after all the others: by then the card
            // may have said that the mic can be moved, so from the moment the repeat is known the mic has to go back to this spot
            val pause = rows.firstOrNull { it.kind == StepKind.NUDGE && it.state == StepState.RUNNING }
            val next = out.indexOfFirst { it.kind == PlainKind.SWEEP && it.state == PlainState.WAITING }
            if (next >= 0 && !m.ended) {
                val p = out[next]
                val sweepRuns = out.any { it.kind == PlainKind.SWEEP && it.state == PlainState.RUNNING }
                if (p.repeating != null && !sweepRuns && m.settling) {
                    // Ready was tapped: the mic is back, it only has to stay still until the repeat records
                    out[next] = p.with(PlainState.RUNNING, null, endsAtMs = pause?.endsAtMs)
                } else if (p.repeating != null && !sweepRuns) {
                    out[next] = p.with(PlainState.RUNNING, BACK_FIRST, pause = true)
                } else if (pause != null && !sweepRuns) {
                    out[next] = p.with(PlainState.RUNNING, if (m.catchingUp) null else MOVE_FIRST, pause = !m.catchingUp, endsAtMs = pause.endsAtMs)
                } else if (p.note == null && p.repeating == null && next > 1) out[next] = p.with(p.state, MOVE_FIRST)
            }
            val total = number.size + 2
            out += resultStep(rows, m, total, sweepsLeft = out.any { it.state == PlainState.RUNNING || it.kind == PlainKind.SWEEP && it.state == PlainState.WAITING }, sweepFailed = out.any { it.state == PlainState.FAILED })

            // a run that failed between two steps: the first one that did not run is where it stopped
            if (m.failure != null && out.none { it.state == PlainState.FAILED }) {
                val i = out.indexOfFirst { it.state == PlainState.NOT_RUN }.let { if (it < 0) out.lastIndex else it }
                out[i] = out[i].with(PlainState.FAILED, STOPPED_HERE)
            }
            return SpotSteps(out, total, m.ended, m.failure, moving, m.catchingUp, m.waitingForReady)
        }

        private const val STOPPED_HERE = "Stopped here"
        private const val NOT_RUN = "Not run"

        private fun PlainStep.with(state: PlainState, note: String?, pause: Boolean = false, endsAtMs: Long? = null) =
            PlainStep(kind, title, state, number, note, null, pause, repeating, endsAtMs)

        private fun checkStep(rows: List<StepFact>, started: Boolean, ended: Boolean): PlainStep {
            val own = rows.filter { it.kind == StepKind.SPEAKER || it.kind == StepKind.EQ }
            val state = when {
                own.any { it.state == StepState.FAILED } -> PlainState.FAILED
                own.any { it.state == StepState.SKIPPED } -> PlainState.NOT_RUN
                started || ended || own.all { it.state == StepState.DONE } -> PlainState.DONE
                else -> PlainState.RUNNING
            }
            val note = when (state) { PlainState.FAILED -> STOPPED_HERE; PlainState.NOT_RUN -> NOT_RUN; else -> null }
            return PlainStep(PlainKind.CHECK, "Check the speaker", state, 1, note, endsAtMs = own.firstNotNullOfOrNull { it.endsAtMs }.takeIf { state == PlainState.RUNNING })
        }

        private fun resultStep(rows: List<StepFact>, m: StepChecklist, number: Int, sweepsLeft: Boolean, sweepFailed: Boolean): PlainStep {
            val analyse = rows.first { it.kind == StepKind.ANALYSE }.state
            val state = when {
                m.failure != null -> if (analyse == StepState.FAILED && !sweepFailed) PlainState.FAILED else PlainState.NOT_RUN
                m.ended -> PlainState.DONE
                analyse == StepState.RUNNING && !sweepsLeft -> PlainState.RUNNING
                else -> PlainState.WAITING
            }
            val note = when (state) { PlainState.FAILED -> STOPPED_HERE; PlainState.NOT_RUN -> NOT_RUN; else -> null }
            return PlainStep(PlainKind.RESULT, "Check the result", state, number, note)
        }

        private fun phaseOf(r: StepFact, moving: Boolean): SweepPhase? {
            fun st(id: String) = r.subs.firstOrNull { it.id == id }?.state ?: StepState.PENDING
            val sound = if (moving) "move" else "record"
            return when {
                st("stop") != StepState.PENDING || st(sound) == StepState.DONE -> SweepPhase.SAVING
                listOf("play", "detect", "ref", sound).any { st(it) != StepState.PENDING } -> SweepPhase.PLAYING
                st("listen") != StepState.PENDING -> SweepPhase.NOISE
                else -> null
            }
        }

        private fun titleOf(base: String, attempt: Int, plan: StepPlan, moving: Boolean): String {
            val first = when {
                moving -> "Record while the mic moves"
                base == "1b" -> "Same sweep again"
                base == "1c" -> "Quieter sweep"
                else -> "Sweep $base of ${plan.sweeps}"
            }
            if (attempt == 1) return first
            val again = when {
                moving -> "Record again"
                base == "1b" -> "Same sweep once more"
                base == "1c" -> "Quieter sweep again"
                else -> "Sweep $base again"
            }
            return if (attempt == 2) again else "$again (try $attempt)"
        }

        private fun repeatingOf(base: String, moving: Boolean) = when {
            moving -> "Recording again"
            base == "1b" -> "Repeating the same sweep"
            base == "1c" -> "Repeating the quieter sweep"
            else -> "Repeating sweep $base"
        }

        /** When something was noticed ("(after the capture)"): of no use to the reader; the whole reason stays in Details. */
        private val WHEN = Regex("""\s*\((?:before|after|during|while|reported by)\b[^)]*\)$""")
        private const val REASON_MAX = 90

        private val TECHNICAL = Regex("""^\s*[A-Za-z0-9_.]*(?:Exception|Error)\b:?\s*""")

        /**
         * Why a recorded sweep could not be analyzed, in plain words. A capture gap comes from the engine as a plain sentence already;
         * anything with an exception's name in front is technical text, which stays in Details, the log and the export.
         */
        internal fun notAnalyzed(raw: String?): String {
            val t = raw.orEmpty().trim()
            val tech = TECHNICAL.find(t) ?: return notUsed(t)
            val why = t.substring(tech.range.last + 1)
            return when {
                "recording too short" in why -> "The recording was too short. Not used."
                "pre-roll shorter" in why -> "Too little room noise was recorded first. Not used."
                else -> "The recording could not be used."
            }
        }

        /** Why a try was thrown away, as one short sentence. A reason this app does not know is shown as the engine said it, its first sentence, shortened. */
        internal fun notUsed(raw: String?): String {
            val r = StepChecklist.plain(raw.orEmpty().trim()).substringBefore(". ").trim().trimEnd('.').replace(WHEN, "").trim()
            val said = when {
                r.isEmpty() || r.equals("null", ignoreCase = true) -> "This try went wrong"
                r.startsWith("The connection to Music Assistant failed") -> "The connection to Music Assistant broke"
                r.startsWith("The capture was started again") -> "This try was interrupted"
                r.length > REASON_MAX -> return r.take(REASON_MAX).substringBeforeLast(' ').trimEnd(',', ';', ':') + "\u2026 Not used."
                else -> r
            }
            return "$said. Not used."
        }
    }
}
