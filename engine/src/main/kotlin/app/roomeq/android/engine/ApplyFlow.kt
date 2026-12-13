package app.roomeq.android.engine

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.ma.ApplyPlan
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.MaDspPreset
import app.roomeq.android.ma.NativeRate
import app.roomeq.android.ma.PlayerRates
import app.roomeq.android.ma.SetupPlan
import app.roomeq.android.ma.SwitchedOffFilter
import app.roomeq.android.ma.OtherEqMode
import kotlinx.serialization.json.JsonObject

/** What Apply stored on the speaker, as read back. [eq] holds both sides for an Individual curve ([stored] is then the left side's). */
class ApplyReadback(val filterIndex: Int, val stored: List<Band>, val maxSummedDb: Double, val eq: AppEq = AppEq(stored), val rateHz: Double,
    /** The other-EQ filters this Apply deleted (the ones the app had switched off for the sweeps). */
    val removed: List<SwitchedOffFilter> = emptyList(),
    /** The Music Assistant preset saved with this Apply (null: none asked for, or [presetError]). */
    val preset: MaDspPreset? = null,
    /** Why the preset could not be saved; the Apply itself landed. */
    val presetError: String? = null,
    /** Set when the speaker's current output rates differ from the session's EQ rate: what was checked (for the event log). */
    val ratesNote: String? = null,
    /** True when Music Assistant's DSP was off for the speaker and this Apply turned it on. */
    val dspTurnedOn: Boolean = false,
) {
    /** v0.3.1: the summed maximum of each side (bands + its gain); key null for mono. */
    val maxSummedBySide: Map<Side?, Double> get() = eq.summedMaxDb(rateHz)
}

/** An Apply refused before anything was written (the speaker is untouched). */
class ApplyRefused(message: String) : IllegalStateException(message)

/** v0.3.1: the session's conditions an Apply also sets (when the applied state says they differ): the app's high-pass and the other-EQ mode. */
class ApplyConditions(val highPass: HighPass?, val otherEq: OtherEqMode)

/** The write of this app's own filter and its read-back (the v0.2.2 Apply rules), shared by the live session and saved sessions. */
object ApplyFlow {
    /** Refusals before anything is written. */
    fun check(bands: List<Band>, summedEqMaxDb: Double, rateHz: Double): String? = when {
        // a NaN is a refusal too: only a number at or below 0 dB passes
        !(summedEqMaxDb <= 0.0) || !(EqCurve.maxSummedDb(bands, rateHz) <= 0.0) -> "The total boost of this fit is above 0\u00A0dB, so it could clip. Nothing was applied. Fit again."
        bands.isEmpty() -> "No filters to apply; nothing was changed on the speaker."
        else -> null
    }

    /**
     * The sample rates Music Assistant may stream to this player now: what it lists as supported plus the rate it would pick for a stream at
     * [eqRateHz] ([NativeRate.outputRate]), read from the player's current config. Empty when the player reports nothing. Null when the config
     * could not be read; [onFailure] then gets the reason, so the caller can say that the check was skipped.
     */
    fun speakerRates(conn: MaConnection, playerId: String, eqRateHz: Double, onFailure: (String) -> Unit = {}): List<Int>? {
        val reported = try { PlayerRates.fromConfig(conn.playerConfig(playerId)) } catch (e: Exception) {
            onFailure("${EventLog.className(e)}: ${e.message}")
            return null
        }
        return (reported.rates.orEmpty() + listOfNotNull(NativeRate.outputRate(eqRateHz.toInt(), reported))).distinct().sorted()
    }

    /**
     * Checks [eq] at every rate in [rates] (the speaker's, read at Apply) besides [eqRateHz] (checked by [check]): Music Assistant computes the
     * biquads at the rate it streams, so the combined boost must stay at or below 0 dB at each. Null when all pass or [rates] is empty.
     */
    fun checkRates(eq: AppEq, eqRateHz: Double, rates: List<Int>): String? {
        for (r in rates.distinct().sorted()) {
            if (r.toDouble() == eqRateHz) continue
            val bad = if (!eq.stereo) !(EqCurve.maxSummedDb(eq.bands, r.toDouble()) <= 0.0)
            else eq.summedMaxDb(r.toDouble()).values.any { !(it <= 0.0) }
            if (bad) return "At the speaker's ${r}\u00A0Hz output rate this fit's total boost is above 0\u00A0dB, so it could clip. Nothing was applied. Fit again."
        }
        return null
    }

    /** v0.3.1: [check] for each side of [eq]: its bands plus its gain must stay at or below 0 dB on the fine grid (EqCurve.maxSummedDb). */
    fun check(eq: AppEq, rateHz: Double): String? {
        if (!eq.stereo) return check(eq.bands, EqCurve.maxSummedDb(eq.bands, rateHz), rateHz)
        if (eq.bands.isEmpty() && eq.right!!.isEmpty()) return "No filters to apply; nothing was changed on the speaker."
        if (eq.gainDb.values.any { !(it <= 0.0) }) return "A side's gain is above 0\u00A0dB. Nothing was applied."
        for ((side, max) in eq.summedMaxDb(rateHz)) if (!(max <= 0.0)) return "The total boost of the ${side!!.word.lowercase()} side is above 0\u00A0dB, so it could clip. Nothing was applied. Fit again."
        return null
    }

    /** Read-only look before [apply]: whether the speaker's DSP is off (Apply turns it on) and which other filters then start running. */
    fun planDsp(dsp: DspService, playerId: String, eq: AppEq, conditions: ApplyConditions? = null, remove: List<SwitchedOffFilter> = emptyList()): ApplyPlan =
        dsp.planApply(playerId, eq.toOurEq(), conditions?.let { it.highPass to it.otherEq }, remove)

    /**
     * The chain question for a write of [eq] that would switch a DSP on that is off, with other filters in its chain that then start running
     * (Music Assistant has one switch for the whole chain); null when it wakes nothing. Read-only. Every write path that is not the Apply
     * screen itself (a refine pass) shows this to the user first ([HighPassChainNeedsConfirmException]) and writes only after the confirm.
     */
    fun wakePlan(dsp: DspService, playerId: String, eq: AppEq): SetupPlan? {
        val p = planDsp(dsp, playerId, eq)
        return if (p.dspWasOff && p.othersSwitchedOn.isNotEmpty()) SetupPlan(changed = true, dspWasOff = true, chain = p.chain, others = p.othersSwitchedOn) else null
    }

    /** Writes only this app's filter (ownership fingerprint, undo entry), reads the chain back and checks the bands. */
    fun apply(conn: MaConnection, dsp: DspService, editor: DspEditor, playerId: String, speaker: String, bands: List<Band>, label: String, rateHz: Double): ApplyReadback =
        apply(conn, dsp, editor, playerId, speaker, AppEq(bands), label, rateHz)

    /**
     * v0.3.1: [eq] mono (channel ALL, preamp 0, exactly as before) or per side (FL / FR bands, per-side preamp) in the one filter. With
     * [conditions] the app's high-pass and the other-EQ mode are set in the same write (one undo entry). The read-back must hold the same bands
     * on each side and the same per-side gain. A stereo [eq] is checked ([check]) before anything is written; a mono one by the caller, as before.
     */
    fun apply(conn: MaConnection, dsp: DspService, editor: DspEditor, playerId: String, speaker: String, eq: AppEq, label: String, rateHz: Double, conditions: ApplyConditions? = null,
        remove: List<SwitchedOffFilter> = emptyList(), presetCurve: String? = null,
        speakerRates: (() -> List<Int>?)? = null): ApplyReadback {
        if (eq.stereo) check(eq, rateHz)?.let { throw ApplyRefused(it) }
        // the speaker's rate is read again now, not taken from the session: MA may stream it at another rate than the one measured at
        // A read that fails is never silent: the Apply goes on at the session's rate only, and the note says so (it reaches the event log).
        var failure: String? = null
        val rates: List<Int>? = try {
            if (speakerRates != null) speakerRates() else this@ApplyFlow.speakerRates(conn, playerId, rateHz) { failure = it }
        } catch (e: Exception) { failure = "${EventLog.className(e)}: ${e.message}"; null }
        if (rates != null) checkRates(eq, rateHz, rates)?.let { throw ApplyRefused(it) }
        val ratesNote = when {
            rates == null -> "could not re-read the speaker's rates (${failure ?: "no reason given"}); the fit was checked at ${rateHz.toInt()}\u00A0Hz only"
            rates.any { it.toDouble() != rateHz } ->
                "the speaker's rates now are ${rates.joinToString(", ") { "${it}\u00A0Hz" }}, the session's fit rate is ${rateHz.toInt()}\u00A0Hz; the fit stays within 0\u00A0dB at each"
            else -> null
        }
        val ours = eq.toOurEq()
        val w = if (conditions == null) dsp.applyCorrection(playerId, ours, label, remove)
        else dsp.applyCorrectionWithConditions(playerId, ours, conditions.highPass, conditions.otherEq, label, remove)
        val live = conn.getDsp(playerId)
        val idx = editor.locate(playerId, live) ?: throw IllegalStateException("read-back: this app's filter not found")
        val stored = AppEq.fromFilter(editor.filters(live)[idx] as JsonObject)
            ?: throw IllegalStateException("read-back: this app's filter on $speaker now holds a band type this app does not know (edited in Music Assistant while writing?)")
        if (!appEqEquivalent(stored, eq)) throw IllegalStateException("read-back differs from what was written")
        // v0.3.6: the whole chain, with this app's EQ on, is saved as the speaker's preset "<speaker> - req - <curve>" (the caller has asked before overwriting)
        var preset: MaDspPreset? = null; var presetError: String? = null
        if (presetCurve != null) try { preset = dsp.savePreset(playerId, speaker, presetCurve) } catch (e: Exception) { presetError = e.message ?: e.javaClass.simpleName }
        return ApplyReadback(idx, stored.bands, stored.summedMaxDb(rateHz).values.max(), stored, rateHz, w.edit.removed, preset, presetError, ratesNote, w.edit.dspWasDisabled)
    }

    /** What is on the speaker after an apply that ended in an error. */
    enum class Settled { LANDED, NOT_LANDED, UNREADABLE }

    class SettleResult(val state: Settled, val text: String)

    /**
     * v0.3.1: after an apply that failed (a dropped socket between the save and its read-back, for one), reads the speaker's chain again, on
     * a new connection if needed, and says plainly what is there: the filter that was being written, or not. An interrupted apply is never
     * left as an unexplained error. Reads only; it writes nothing.
     */
    fun settle(conn: MaConnection, editor: DspEditor, playerId: String, speaker: String, intended: AppEq): SettleResult {
        val live = try { conn.getDsp(playerId) } catch (e: Exception) {
            return SettleResult(Settled.UNREADABLE, "The speaker's filter chain could not be read again (${EventLog.className(e)}: ${e.message}). Check $speaker in Music Assistant; this app's Undo entry was kept, so \"Undo\" restores the state from before the apply.")
        }
        val idx = try { editor.locate(playerId, live) } catch (e: Exception) { null }
        val stored = idx?.let { runCatching { AppEq.fromFilter(editor.filters(live)[it] as JsonObject) }.getOrNull() }
        return if (stored != null && appEqEquivalent(stored, intended))
            SettleResult(Settled.LANDED, "The speaker was read again: this app's filter on $speaker has the bands that were being written, so the apply did land. Nothing is half-done.")
        else
            SettleResult(Settled.NOT_LANDED, "The speaker was read again: $speaker does not have the new filter (${if (stored == null) "this app has no filter on it" else "this app's filter there is an earlier version"}), so the apply did not land. Nothing else was changed. Apply again when the connection is steady.")
    }
}
