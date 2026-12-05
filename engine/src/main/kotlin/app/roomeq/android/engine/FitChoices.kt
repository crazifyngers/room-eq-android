package app.roomeq.android.engine

/** Where the last choice of the fit screen is kept (SharedPreferences in the app, memory in host tests). */
interface ChoiceStore { var key: String? }

class MemoryChoiceStore(override var key: String? = null) : ChoiceStore

/**
 * v0.2.7: which of the fits is on screen and used by Apply. The three toggle choices (most accurate, fewest filters with peaks
 * within the first limit, ... within the second) are remembered as the last choice; a row picked from the filters-vs-error
 * table is a fourth, temporary one and is not remembered. The first default is the first-limit fit (what v0.2.4-v0.2.6 chose).
 */
class FitChoiceState(private val store: ChoiceStore) {
    fun last(): String = store.key?.let { SessionMath.normaliseOption(it) }?.takeIf { it in SessionMath.TOGGLE_OPTIONS } ?: SessionMath.OPTION_TIGHT

    /** Remembers a toggle choice; a picked row is not kept. */
    fun remember(key: String) { SessionMath.normaliseOption(key).let { if (it in SessionMath.TOGGLE_OPTIONS) store.key = it } }

    /** The fit to show and apply for [o]: the remembered choice, or [o] itself when this fit has no such choice (older fits, refine). */
    fun resolve(o: FitOutcome): FitOutcome = o.choice(last()) ?: o
}

object FitChoices {
    /** One column of the compare table: the choices whose filters are identical are one column, "same result". */
    class Column(val keys: List<String>, val title: String, val outcome: FitOutcome) { val sameResult get() = keys.size > 1 }

    /** The fits the toggle offers for [primary] (accurate, first limit, second limit; only those that exist), in that order. */
    fun toggle(primary: FitOutcome): List<FitOutcome> = SessionMath.TOGGLE_OPTIONS.mapNotNull { primary.choice(it) }

    fun columns(primary: FitOutcome): List<Column> {
        val out = ArrayList<Column>()
        for (o in toggle(primary)) {
            val same = out.firstOrNull { it.outcome.bands == o.bands && it.outcome.structureLabel == o.structureLabel }
            if (same == null) out += Column(listOf(o.option), nameOf(o), o)
            else out[out.indexOf(same)] = Column(same.keys + o.option, same.title, same.outcome)
        }
        return out
    }

    fun nameOf(o: FitOutcome) = SessionMath.optionName(o.option, o.bands.size, o.peakAllowDb, o.peakAllowGoalDb)
}
