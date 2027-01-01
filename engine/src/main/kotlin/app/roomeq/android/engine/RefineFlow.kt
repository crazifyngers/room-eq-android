package app.roomeq.android.engine

import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.fit.FitControl
import app.roomeq.android.core.fit.FitProgress
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.MaException
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * "Refine this curve" as a pass inside the SAME session (no REFINE-kind session is created), for a live or a saved session. No UI, no Android.
 *
 * Order for the app: [readLive] -> [check] (show [ConditionCheck.message]; for each mismatch ask, then [restore]) -> [measurePass] (puts the curve's
 * EQ on the speaker if it is not, prepares REFINE, measures the spots) -> [recordPass] -> [refitPass]. The app saves the session after each step
 * (a live session through its [SessionRecorder], which [recordPass] / [refitPass] accept; a saved one through its FileSessionStore).
 */
class RefineFlow(
    private val conn: MaConnection,
    private val engine: MeasurementEngine,
    private val dsp: DspService,
    private val editor: DspEditor,
) {
    /** What was read from the speaker: the conditions, and which parts could not be read (the check then reports them instead of guessing). */
    class LiveReading(val conditions: LiveConditions, val volumeReadable: Boolean, val dspReadable: Boolean)

    /** What a restore wrote (for the log). [written] false: nothing had to be written. */
    class RestoreResult(val what: ConditionMismatch.Kind, val written: Boolean, val log: String)

    /** What [putCurveOnSpeaker] did. [written] false: the speaker already had this EQ (nothing was sent). */
    class PutResult(
        val curveId: String, val nodeId: String, val fitId: String?, val option: String?, val bands: List<Band>,
        val written: Boolean, val readback: ApplyReadback?,
        /** The whole EQ put on (both sides for an Individual curve; [bands] is then the left side's). */
        val eq: AppEq = AppEq(bands),
    ) {
        /** The apply event for the session's history (so [appliedNodeId] knows the node is on the speaker). Only meaningful when [written]. */
        fun event(nowMs: Long): SessionEvent = SessionEvent(
            nowMs, SavedSession.EVENT_APPLY, fitId,
            // the rate re-read's note (a failed read, or rates that differ) reaches the event log here: it is the only consumer of the read-back
            "applied ${bands.size} filters for the refine measurement" + (readback?.ratesNote?.let { "; $it" } ?: ""), option,
        )
    }

    /** The spots of one pass, with the EQ that was on while they were measured. */
    class PassMeasurement(val curveId: String, val positions: List<PositionResult>, val appliedBands: List<Band>, val put: PutResult, val prepared: PrepareResult) {
        /** Both sides of the EQ that was on (Individual), else [appliedBands]. */
        val appliedEq: AppEq get() = put.eq
    }

    /** Thrown by [measurePass] when the speaker is not as the session was measured; nothing was measured. */
    class ConditionsDifferException(val check: ConditionCheck) : MaException(check.message() ?: "The speaker's conditions differ from the session's.")

    // ------------------------------------------------------------------------------------------------------------------ 1. read + check + restore

    /** Volume (whole percent), this app's own high-pass and the number of enabled other-EQ filters, read now. Silent on failure: the failed part is reported by [check]. */
    fun readLive(playerId: String): LiveReading {
        val vol = runCatching { conn.player(playerId).volumeLevel?.let { Math.round(it).toInt() } }
        val cfg = runCatching { conn.getDsp(playerId) }.getOrNull()
        val hp = cfg?.let { c -> runCatching { editor.ourHighPass(playerId, c) }.getOrNull() }
        val other = cfg?.let { c -> runCatching { editor.otherEqFilters(playerId, c).count { it.enabled } }.getOrNull() }
        return LiveReading(LiveConditions(vol.getOrNull(), hp, other), volumeReadable = vol.isSuccess, dspReadable = cfg != null)
    }

    /** [RefineConditions.check]; with the DSP unreadable the high-pass is not judged (its absence would be a guess) and says so. */
    fun check(session: SavedSession, live: LiveReading): ConditionCheck {
        val c = RefineConditions.check(session, live.conditions)
        if (live.dspReadable) return c
        val note = "The speaker's DSP could not be read, so its high-pass cannot be compared with the session's."
        return ConditionCheck(c.mismatches.filter { it.what != ConditionMismatch.Kind.HIGH_PASS }, c.unreadable + note)
    }

    /**
     * Performs ONE restore action ([ConditionMismatch.restore]); the app asks the user first, this never runs by itself.
     * Volume: [MeasurementEngine.setVolume] (read back, throws [VolumeNotAppliedException]). High-pass: one DSP write of the app's high-pass only (the
     * correction filter and the other EQ are left as they are). Other EQ off: one DSP write that switches the other EQ off and keeps this app's high-pass.
     */
    fun restore(playerId: String, mismatch: ConditionMismatch): RestoreResult = when (val r = mismatch.restore) {
        is ConditionMismatch.Restore.Volume -> {
            val ch = engine.setVolume(playerId, r.percent)
            RestoreResult(mismatch.what, true, "Volume set to ${app.roomeq.android.core.DisplayFmt.volume(r.percent.toString())} (read back ${ch.readBack?.let { app.roomeq.android.core.DisplayFmt.volume(Math.round(it).toString()) } ?: "?"})")
        }
        is ConditionMismatch.Restore.HighPassSetting -> {
            val w = dsp.setup(playerId, r.highPass, switchOursOff = false, label = "high-pass for refine (restore)", otherEq = OtherEqMode.KEEP)
            RestoreResult(mismatch.what, w.edit.changed, if (w.edit.changed) "High-pass ${r.highPass?.text() ?: "removed"} written and read back" else "High-pass already ${r.highPass?.text() ?: "off"}; nothing written")
        }
        ConditionMismatch.Restore.OtherEqOff -> {
            // setup() takes the high-pass the chain must have: pass the app's current one, or setup would remove it
            val hp = editor.ourHighPass(playerId, conn.getDsp(playerId))
            val w = dsp.setup(playerId, hp, switchOursOff = false, label = "other EQ off for refine (restore)", otherEq = OtherEqMode.OFF)
            RestoreResult(mismatch.what, w.edit.changed, if (w.edit.changed) "Other EQ switched off (${w.edit.switchedOff.joinToString("; ") { it.description }})" else "Other EQ already off; nothing written")
        }
    }

    // ------------------------------------------------------------------------------------------------------------------ 3. the curve's EQ on the speaker

    /**
     * The EQ of the curve's newest node ([currentBandsOf]) is put on the speaker as this app's single filter, read back and checked ([ApplyFlow]).
     * Nothing is sent when [appliedNodeId] already is that node AND the speaker's own filter holds those bands and is on.
     * The caller records [PutResult.event] in the session when [PutResult.written] (a live session through [SessionRecorder.event] would end the
     * session, so use `session.events += ...` + save instead).
     * With the speaker's DSP off and other filters in its chain, putting the EQ on switches those on too: that is the chain question
     * ([HighPassChainNeedsConfirmException], nothing written) unless [chainConfirmed].
     * @throws IllegalStateException "no fit" when the curve has no EQ; the [ApplyFlow.check] refusal (summed EQ above 0 dB) or a read-back failure.
     */
    fun putCurveOnSpeaker(
        session: SavedSession, curveId: String, chainConfirmed: Boolean = false,
        /** The newest pass, when it is measured again: the EQ is then the one it was measured with, from the node before it. */
        replaces: String? = null,
    ): PutResult {
        session.syncTree()
        val curve = session.curve(curveId) ?: throw IllegalArgumentException("no curve $curveId in this session")
        val old = session.replaceable(curveId, replaces)
        val node: TreeNode = if (old == null) session.latestNode(curveId)!! else session.passesOf(curveId).takeWhile { it.id != old }.lastOrNull() ?: curve
        val eq = session.eqOf(node.id)
            ?: throw IllegalStateException("Curve \"${curve.name}\" has no fit yet, so there is no fit to put on the speaker.")
        val bands = eq.bands
        val fit = session.chosenFit(node.id)
        val option = node.chosenOption ?: fit?.option?.ifEmpty { null }
        if (session.appliedNodeId == node.id && speakerHolds(session.playerId, eq)) return PutResult(curveId, node.id, fit?.id, option, bands, false, null, eq)
        ApplyFlow.check(eq, session.settings.eqRateHz)?.let { throw IllegalStateException(it) }
        if (!chainConfirmed) ApplyFlow.wakePlan(dsp, session.playerId, eq)?.let { throw HighPassChainNeedsConfirmException(it, session.speakerName) }
        val rb = ApplyFlow.apply(conn, dsp, editor, session.playerId, session.speakerName, eq, "refine ${curve.name}: fit on for the measurement", session.settings.eqRateHz)
        return PutResult(curveId, node.id, fit?.id, option, bands, true, rb, eq)
    }

    /**
     * [passId] while it can still be measured again in its place: the curve's newest pass, not fitted yet. A pass that was fitted (or deleted,
     * or has a newer one on it) since "Measure again" was chosen stays, and the next pass is a plain one.
     */
    private fun SavedSession.replaceable(curveId: String, passId: String?): String? =
        passId?.takeIf { passesOf(curveId).lastOrNull()?.id == it && fitsOf(it).isEmpty() }

    /** The app's own filter is in the chain, on, DSP on, and holds [eq] (both sides). */
    private fun speakerHolds(playerId: String, eq: AppEq): Boolean = try {
        val live = conn.getDsp(playerId)
        val idx = editor.locate(playerId, live)
        val f = idx?.let { editor.filters(live)[it] as? JsonObject }
        val on = f != null && (f["enabled"] as? JsonPrimitive)?.booleanOrNull != false && (live["enabled"] as? JsonPrimitive)?.booleanOrNull == true
        on && AppEq.fromFilter(f!!)?.let { appEqEquivalent(it, eq) } == true
    } catch (e: Exception) { false }

    // ------------------------------------------------------------------------------------------------------------------ 4. measure

    /**
     * One refine pass: the conditions are checked again (a difference throws [ConditionsDifferException], nothing written), the curve's EQ is put on
     * the speaker ([putCurveOnSpeaker]), [MeasurementEngine.prepare] REFINE with the session's high-pass / other-EQ setting, then the spots with the
     * root's mode, sweeps and nudge pause and NO compression check. The spots are the root's (names, which is the main spot) unless [spots] says otherwise.
     * The engine may be the live session's (same instance; the volume the test sounds were confirmed at stays the reference) or a fresh one for a
     * saved session (then the volume now, which [check] matched with the session's, becomes the reference).
     * [chainConfirmed]: the user saw the chain prompt ([HighPassChainNeedsConfirmException] says when it is needed). [onSpot] is called after each spot
     * is kept (so a stopped pass can still keep what it has); [beforeSpot] (index, name) before each, e.g. to wait
     * for the user to move the mic; in an Individual session before each side, with the side in the name.
     */
    fun measurePass(
        session: SavedSession, curveId: String, chainConfirmed: Boolean = false, settleMs: Long = 2_000,
        spots: List<Pair<String, Boolean>> = session.usedPositions().map { it.name to it.isMlp }.distinct(),
        beforeSpot: (Int, String) -> Unit = { _, _ -> }, onSpot: (Int, PositionResult) -> Unit = { _, _ -> },
        /** The newest pass, measured again ([putCurveOnSpeaker]); it stays until [recordPass] replaces it with the new one. */
        replaces: String? = null,
    ): PassMeasurement = engine.stimuli.measuring {
        val playerId = session.playerId
        val c = check(session, readLive(playerId))
        if (!c.ok) throw ConditionsDifferException(c)
        require(spots.isNotEmpty()) { "A refine pass needs at least one spot." }
        val put = putCurveOnSpeaker(session, curveId, chainConfirmed, replaces)
        val s = session.settings
        // the same checks as before the first spot of a session: playable, ungrouped, repeat off; the first confirmed volume stays the reference
        val pf = engine.preflight(playerId)
        if (engine.confirmedVolume == null) engine.confirmSession(pf)
        val prep = engine.prepare(
            playerId, MeasureKind.REFINE, settleMs, highPass = s.highPass, chainConfirmed = chainConfirmed, otherEq = s.otherEq, recordedOtherEq = session.otherEqState,
        )
        val cal: MicCal? = session.micCal
        val out = ArrayList<PositionResult>()
        for ((i, sp) in spots.withIndex()) {
            // an Individual session refines each side: every spot measures the left side, then the right (no compression check)
            if (session.channelMode == ChannelMode.INDIVIDUAL) {
                for (side in Side.entries) {
                    beforeSpot(i, "${sp.first} \u00B7 ${side.word}")   // the name the engine puts in front of this side's messages
                    val p = if (s.mode == MeasureMode.SWEEP_SPOTS)
                        engine.measureSpot(playerId, sp.first, sp.second, s.sweepsPerSpot, cal, s.nudgePauseMs, compressionCheck = false, fitRangeHz = SessionMath.rangeHz(cal), side = side)
                    else engine.measureMovingMic(playerId, sp.first, sp.second, s.movingMicSeconds, cal, side = side)
                    out += p
                    onSpot(i, p)
                }
                continue
            }
            beforeSpot(i, sp.first)
            val p = if (s.mode == MeasureMode.SWEEP_SPOTS)
                engine.measureSpot(playerId, sp.first, sp.second, s.sweepsPerSpot, cal, s.nudgePauseMs, compressionCheck = false, fitRangeHz = SessionMath.rangeHz(cal))
            else engine.measureMovingMic(playerId, sp.first, sp.second, s.movingMicSeconds, cal)
            out += p
            onSpot(i, p)
        }
        PassMeasurement(curveId, out, put.bands, put, prep)
    }

    // ------------------------------------------------------------------------------------------------------------------ 5. record + refit

    /**
     * Adds the pass under [curveId] with the EQ that was on ([appliedBands]; default the curve's current EQ), the session's conditions. With a
     * [recorder] (the live session's) the file is written; otherwise the caller saves the session.
     */
    fun recordPass(
        session: SavedSession, curveId: String, positions: List<PositionResult>, nowMs: Long, appliedBands: List<Band>? = null, recorder: SessionRecorder? = null,
        /** Both sides of the EQ that was on ([PassMeasurement.appliedEq]); wins over [appliedBands]. */
        appliedEq: AppEq? = null,
        /** The curve's newest pass that this one takes the place of; it goes only now that the new one exists. */
        replaces: String? = null,
    ): RefinePass {
        var pass: RefinePass? = null
        val add = { s: SavedSession ->
            if (s.replaceable(curveId, replaces) != null) s.removeLastPass(curveId)
            pass = s.addRefinePass(curveId, nowMs, positions, null, s.conditions, appliedEq ?: appliedBands?.let { AppEq(it) } ?: s.currentEqOf(curveId))
        }
        if (recorder != null) recorder.update(add) else add(session)
        return pass!!
    }

    /**
     * Refits the pass: [SessionMath.refine] of its spots starting from [RefinePass.appliedBands] ([Retune.fit] with the pass id), stored as a fit of the
     * pass so the new EQ appears under it. [includedPositions] indexes the pass's spots (default all). With a [recorder] the file is written.
     */
    fun refitPass(
        session: SavedSession, pass: RefinePass, settings: SessionSettings, nowMs: Long, includedPositions: List<Int> = pass.positions.indices.filter { !pass.positions[it].leftOut },
        recorder: SessionRecorder? = null, control: FitControl? = null, progress: ((FitProgress) -> Unit)? = null,
    ): StoredFit {
        val params = FitParams(settings, includedPositions, passId = pass.id)
        // an Individual pass refines each side's EQ on that side's spots (both fits stored as one, like a curve's)
        if (session.channelMode == ChannelMode.INDIVIDUAL && pass.positions.any { it.side != null }) {
            val so = Retune.fitSides(session, params, control, progress?.let { cb -> { sp: SideFitProgress -> cb(sp.progress) } })
            if (recorder != null) return recorder.addStereoFit(so)
            val f = Retune.toStoredStereo(session.nextFitId(), nowMs, so)
            session.addFit(f)
            return f
        }
        val outcome = Retune.fit(session, params, control, progress)
        if (recorder != null) return recorder.addFit(params, outcome)
        val f = Retune.toStored(session.nextFitId(), nowMs, params, outcome)
        session.addFit(f)
        return f
    }
}
