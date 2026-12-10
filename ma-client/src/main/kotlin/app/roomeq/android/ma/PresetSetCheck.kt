package app.roomeq.android.ma

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One preset of a set as the check sees it: its curve label ("Uncorrected", "Harman", ...) and its stored config. */
class SetMember(val curve: String, val config: JsonObject) {
    val isUncorrected: Boolean get() = curve == DspService.UNCORRECTED
}

/**
 * Why a set cannot be level-matched as it is: [text] in full sentences, [short] as a clause for "Because ..." (no capital, no full stop).
 * [uncorrectedHoldsCorrection]: the Uncorrected preset holds a curve's correction and is saved again to fix it.
 */
class SetProblem(val text: String, val uncorrectedHoldsCorrection: Boolean, val curves: List<String>, val short: String)

/**
 * Checks that the presets of a level-matched set really differ, before anything is played.
 *
 * Why: "Uncorrected" is saved from the speaker's live chain with this app's correction filter left out. When the app could not tell which
 * filter of the live chain is its correction (a curve preset switched in by a comparison or by Music Assistant, while the app's record pointed
 * at another curve), the correction stayed in, and Uncorrected became a copy of that curve. A level match of such a set measures one curve twice
 * and reports equal levels, correctly, for presets that are not what their names say.
 *
 * A correction filter of the set is a parametric EQ that some curve presets hold and others do not (the speaker's own EQ is in all of them), or
 * one whose hash the app committed for the speaker ([known], from [DspEditor.committedHashes]).
 */
object PresetSetCheck {
    private fun typeOf(e: JsonElement?): String? = ((e as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull

    fun peqs(config: JsonObject): List<JsonObject> = LevelGain.filtersOf(config).filter { typeOf(it) == "parametric_eq" }.map { it as JsonObject }

    /** The chain without gain filters (the level-match gain is the one thing a match changes), to compare presets with each other. */
    fun chainWithoutGain(config: JsonObject): JsonArray = JsonArray(LevelGain.filtersOf(config).filterNot(LevelGain::isGain))

    /** Two chains are the same sound when their filters other than gain are equal. */
    fun sameChain(a: JsonObject, b: JsonObject): Boolean = JsonCanon.equivalent(chainWithoutGain(a), chainWithoutGain(b))

    /** Hashes ([DspEditor.hashOf]) of the correction filters of the set's curves (see the class comment). */
    fun correctionHashes(members: List<SetMember>, known: Collection<String> = emptyList()): Set<String> {
        val curves = members.filterNot { it.isUncorrected }
        val per = curves.map { c -> peqs(c.config).map(DspEditor::hashOf).toSet() }
        val out = HashSet<String>()
        if (per.size >= 2) {
            val common = per.reduce { a, b -> a intersect b }
            per.forEach { out += it - common }
        }
        if (known.isNotEmpty()) curves.forEach { c -> peqs(c.config).filter { DspEditor.matchesAny(it, known) }.forEach { out += DspEditor.hashOf(it) } }
        return out
    }

    /** The problem of the set, or null when every preset holds its own chain and Uncorrected holds no correction. */
    fun problem(members: List<SetMember>, known: Collection<String> = emptyList()): SetProblem? {
        val u = members.firstOrNull { it.isUncorrected }
        val curves = members.filterNot { it.isUncorrected }
        if (u != null) {
            val corr = correctionHashes(members, known)
            val held = peqs(u.config).filter { DspEditor.hashOf(it) in corr || DspEditor.matchesAny(it, known) }.map(DspEditor::hashOf).toSet()
            val holders = curves.filter { c -> peqs(c.config).any { DspEditor.hashOf(it) in held } || sameChain(c.config, u.config) }.map { it.curve }
            val who = holders.ifEmpty { listOf("a curve") }.joinToString(" and ")
            if (held.isNotEmpty() || holders.isNotEmpty()) return SetProblem(
                "The preset Uncorrected holds the correction of $who, so it is not uncorrected and the level match would measure that curve twice.",
                uncorrectedHoldsCorrection = true, curves = holders, short = "the preset Uncorrected holds the correction of $who",
            )
        }
        for (i in curves.indices) for (j in i + 1 until curves.size) if (sameChain(curves[i].config, curves[j].config)) return SetProblem(
            "${curves[i].curve} and ${curves[j].curve} hold the same filters, so they sound the same and the level match would measure the same level twice. Apply the curve again or delete one of the two presets.",
            uncorrectedHoldsCorrection = false, curves = listOf(curves[i].curve, curves[j].curve), short = "${curves[i].curve} and ${curves[j].curve} hold the same filters",
        )
        return null
    }
}
