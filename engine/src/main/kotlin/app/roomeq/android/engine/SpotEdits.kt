package app.roomeq.android.engine

/*
 * Leaving a spot out of the curve and deleting it. A spot is the positions with one [PositionResult.spotId]: one, or the left and right
 * blocks of an Individual session, which always go together. A fit remembers its spots by that number, so deleting a spot in the middle
 * never makes it point at another one.
 */

/** Numbers every position that has no [PositionResult.spotId] yet (a new measurement, or a file saved before spots were numbered). */
fun SavedSession.ensureSpotIds() {
    val all = positions + passes.flatMap { it.positions }
    var next = maxOf(nextSpotId, 1 + (all.maxOfOrNull { it.spotId } ?: 0))
    for (i in positions.indices) {
        val p = positions[i]
        if (p.spotId != 0) continue
        // the other side of the same spot (Individual) has the same name
        val twin = positions.firstOrNull { it.spotId != 0 && p.side != null && it.side != null && it.side != p.side && SpotNames.plain(it.name) == SpotNames.plain(p.name) }
        positions[i] = p.copy(spotId = twin?.spotId ?: next++)
    }
    // a refine pass measures the session's own spots again: the same spot, so the same number
    for (pass in passes) for (i in pass.positions.indices) {
        val p = pass.positions[i]
        if (p.spotId != 0) continue
        val root = positions.firstOrNull { SpotNames.plain(it.name) == SpotNames.plain(p.name) }
        pass.positions[i] = p.copy(spotId = root?.spotId ?: next++, leftOut = root?.leftOut ?: p.leftOut)
    }
    nextSpotId = next
    // a side check with no spot number (an older file) was made with the first pair
    if (sideCheck != null && sideCheckSpot == 0) sideCheckSpot = positions.firstOrNull()?.spotId ?: 0
}

/** The number of a new spot's name: one past the highest number still in the session, so no two spots ever share a name. */
fun SavedSession.nextSpotNumber(): Int {
    val all = positions + passes.flatMap { it.positions }
    return 1 + (all.mapNotNull { Regex("(\\d+)$").find(SpotNames.plain(it.name))?.value?.toIntOrNull() }.maxOrNull() ?: 0)
}

/** The session's spots as their numbers, in the order measured. */
fun SavedSession.spotIds(): List<Int> = positions.map { it.spotId }.distinct()

/** The spots in use, and all of the session's spots: left and right of an Individual spot count once. */
fun SavedSession.spotCount(): Pair<Int, Int> {
    ensureSpotIds()   // unnumbered positions would all count as one
    return positions.filter { !it.leftOut }.map { it.spotId }.distinct().size to spotIds().size
}

/** Forgets the side check when spot [spotId], the one it was made with, goes. */
internal fun SavedSession.dropSideCheckOf(spotId: Int) {
    if (sideCheckSpot != spotId) return
    sideCheck = null; sideCheckSpot = 0
}

/** The indices of the positions in use: in the root, or in the refine pass [passId]. */
fun SavedSession.usedIndices(passId: String? = null): List<Int> {
    val from = if (passId == null) positions else pass(passId)?.positions ?: emptyList()
    return from.indices.filter { !from[it].leftOut }
}

/** The root positions in use (of [side] in an Individual session). */
fun SavedSession.usedPositions(side: Side? = null): List<PositionResult> = positionsOf(side).filter { !it.leftOut }

/** Why spot [spotId] cannot be left out, in words for the screen; null when it can. */
fun SavedSession.leaveOutRefusal(spotId: Int): String? =
    if (positions.none { !it.leftOut && it.spotId != spotId }) "At least one spot must stay in use." else null

/** Why spot [spotId] cannot be deleted; null when it can. The only spot of a session can be: the session is then empty. */
fun SavedSession.deleteRefusal(spotId: Int): String? {
    val others = positions.filter { it.spotId != spotId }
    return when {
        others.isEmpty() && (fits.isNotEmpty() || passes.isNotEmpty()) -> "It is the only spot, and the session has curves. Delete the session instead."
        others.isNotEmpty() && others.all { it.leftOut } -> "It is the only spot in use. Put another spot back first."
        else -> null
    }
}

/** Leaves spot [spotId] out of the curve, or puts it back. No fit and nothing on the speaker changes. */
fun SavedSession.setSpotLeftOut(spotId: Int, out: Boolean) {
    ensureSpotIds()
    if (out) leaveOutRefusal(spotId)?.let { throw IllegalStateException(it) }
    for (list in listOf(positions) + passes.map { it.positions })
        for (i in list.indices) if (list[i].spotId == spotId) list[i] = list[i].copy(leftOut = out)
}

/** True when the compression check of the session was made with spot [spotId] (the first one measured). */
fun SavedSession.holdsCompressionCheck(spotId: Int): Boolean =
    (compressionCheck != null || compressionBySide.isNotEmpty() || positions.any { it.compression != null }) &&
        (positions.firstOrNull { it.compression != null } ?: positions.firstOrNull())?.spotId == spotId

/** The compression check was deleted with its spot, or that spot was measured again: what the user answered about it no longer applies. */
fun SavedSession.compressionCheckGone(): Boolean = compressionCheckDeleted ||
    (listOfNotNull(compressionCheck) + compressionBySide.values).any { it.result.note == FIRST_SPOT_AGAIN_NOTE }

/**
 * The refine passes that measured only spot [spotId]: deleting it leaves those measurements where they are, because a pass without a
 * measurement would have nothing behind its curve. They stay marked as left out.
 */
fun SavedSession.passesOnlyOf(spotId: Int): List<RefinePass> =
    passes.filter { p -> p.positions.isNotEmpty() && p.positions.all { it.spotId == spotId } }

/**
 * Deletes spot [spotId] for good: its sweeps and results, its measurements in refine passes (except where they are all a pass has,
 * [passesOnlyOf]), and the compression check when it was made with this spot. Fits keep their filters; nothing on the speaker changes.
 */
fun SavedSession.deleteSpot(spotId: Int) {
    ensureSpotIds()
    deleteRefusal(spotId)?.let { throw IllegalStateException(it) }
    val check = holdsCompressionCheck(spotId)
    val only = passesOnlyOf(spotId).map { it.id }
    dropSideCheckOf(spotId)
    positions.removeAll { it.spotId == spotId }
    for (p in passes) {
        if (p.id in only) for (i in p.positions.indices) p.positions[i] = p.positions[i].copy(leftOut = true)
        else p.positions.removeAll { it.spotId == spotId }
    }
    if (check) {
        compressionCheck = null; compressionBySide.clear()
        compressionCheckDeleted = true
    }
    syncFitSpots()
}

/** The refine passes' recordings of spot [from] and the fits made from them go by [to]: the same spot, measured again at the root. */
internal fun SavedSession.renumberInPasses(from: Int, to: Int) {
    for (pass in passes) for (i in pass.positions.indices) if (pass.positions[i].spotId == from) pass.positions[i] = pass.positions[i].copy(spotId = to)
    fun renumber(f: StoredFit) {
        if (f.params.passId != null) f.params.spotIds = f.params.spotIds.map { if (it == from) to else it }
        f.right?.let { renumber(it) }
        f.alternatives.forEach { renumber(it) }
    }
    fits.forEach { renumber(it) }
}

/** Gives every recorded fit its spot numbers (once), and works out where those spots are now. */
fun SavedSession.syncFitSpots() {
    ensureSpotIds()
    for (f in fits) syncFit(f, f.side)
}

private fun SavedSession.syncFit(f: StoredFit, side: Side?) {
    val p = f.params
    val from = if (p.passId == null) positions else pass(p.passId)?.positions ?: return
    if (p.spotIds.isEmpty()) p.spotIds = p.includedPositions.mapNotNull { from.getOrNull(it)?.spotId }.distinct()
    else p.includedPositions = from.indices.filter { from[it].spotId in p.spotIds && (side == null || from[it].side == side) }
    f.right?.let { syncFit(it, it.side) }
    f.alternatives.forEach { syncFit(it, it.side ?: side) }
}

/** The curves and refine passes whose chosen fit was made from other spots than the ones in use now, each curve before its passes. */
fun SavedSession.nodesWithChangedSpots(): List<String> =
    curves.flatMap { c -> listOf(c.id) + passesOf(c.id).map { it.id } }.filter { id -> chosenFit(id)?.let { fitSpotsChange(it) } != null }

/** How the spots a fit would use now differ from the spots it was made from. */
class FitSpotsChange(
    /** One of the fit's spots was deleted: its measured line is drawn without it. */
    val deleted: Boolean,
    /** No spot is in use for this fit (all of a refine pass's spots left out or deleted): it cannot be fitted again. */
    val noneUsed: Boolean,
)

/** Null when [f] was fitted from exactly the spots in use now. */
fun SavedSession.fitSpotsChange(f: StoredFit): FitSpotsChange? {
    val had = (f.params.spotIds + (f.right?.params?.spotIds ?: emptyList())).toSet()
    if (had.isEmpty()) return null
    val from = if (f.params.passId == null) positions else pass(f.params.passId)?.positions ?: return null
    val now = from.filter { !it.leftOut }.map { it.spotId }.toSet()
    if (now == had) return null
    val gone = had.any { id -> from.none { it.spotId == id } }
    return FitSpotsChange(deleted = gone, noneUsed = now.isEmpty())
}
