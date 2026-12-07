package app.roomeq.android.engine

import app.roomeq.android.ma.DspService

/** What [LevelGainSafety.check] found; the UI shows [message] once when it is not null. */
class SafetyResult(val switchedOff: Boolean, val message: String?, val failed: Boolean = false) {
    companion object {
        val NOTHING = SafetyResult(false, null)
        const val LEFT_ON_MESSAGE = "Level-match gain was left on after an interrupted comparison; switched it off"
    }
}

/**
 * v0.4 safety net: the app's level-match gain (a cut, for comparing presets at one loudness) must never stay on after a comparison.
 * Call [check] when the app connects to a speaker and at app start: when the live DSP has the app's gain switched ON and no comparison is
 * running in this process (no marker, or a marker a dead process left: see [ComparisonMarker]), the gain is switched off (one save, only that
 * filter), the event is logged and the result tells the UI what to say. A comparison that really runs in this process is left alone, without
 * even reading the DSP. With nothing on, nothing is written.
 */
class LevelGainSafety(
    private val dsp: DspService,
    private val log: EventLog,
    private val processToken: String = ComparisonMarker.PROCESS_TOKEN,
) {
    fun check(playerId: String, markerPort: KeyValuePort): SafetyResult {
        val marker = ComparisonMarker(markerPort, processToken)
        if (marker.runningHere(playerId)) return SafetyResult.NOTHING
        return try {
            val off = dsp.recoverLevelGain(playerId)
            val had = marker.read(playerId)
            if (had != null) marker.clearStale(playerId)
            if (off) {
                log.add("Level-match gain on $playerId was left on" + (had?.let { " by an earlier run of the app (comparison started ${it.startedAtMs})" } ?: "") + "; switched it off")
                SafetyResult(true, SafetyResult.LEFT_ON_MESSAGE)
            } else SafetyResult.NOTHING
        } catch (e: Exception) {
            // never take the app down over a check; say so in the log and to the UI
            log.error("Level-match gain check on $playerId", e)
            SafetyResult(false, "Could not check whether the level-match gain is off: ${e.message ?: e.javaClass.simpleName}", failed = true)
        }
    }
}
