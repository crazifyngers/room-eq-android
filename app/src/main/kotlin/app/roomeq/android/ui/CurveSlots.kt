package app.roomeq.android.ui

/**
 * Which colour slot a curve has on every chart (see [Pal.curve]). The slot comes from the curve's id ("curve-3" is slot 2), which is
 * handed out once and never reused after a delete, so a curve keeps its colour when another curve is removed. A refine pass uses its curve's slot.
 */
object CurveSlots {
    /** Zero-based slot of [curveId]; [positionInSession] (its place in the session's curve list) is used only when the id has no number. */
    fun slot(curveId: String, positionInSession: Int): Int =
        curveId.removePrefix("curve-").toIntOrNull()?.takeIf { it >= 1 }?.minus(1) ?: positionInSession
}
