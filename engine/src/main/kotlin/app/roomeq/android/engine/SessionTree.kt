package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.fit.Band
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqMode

/*
 * Session tree.
 *
 *   session = ONE raw measurement (the root: the spots and the conditions they were measured with, plus the compression check)
 *             + curves (any number of branches, each fitted to the root's raw sweeps with its own target and fit settings)
 *               + refine passes (a linear chain under their curve: each is a measurement with that curve's EQ on, same conditions)
 *
 * New curves only ever branch from the raw sweeps: a refine pass was measured with a curve's EQ on, so another target fitted to it
 * would be wrong ([addCurve] refuses). One node is on the speaker at a time ([appliedNodeId]).
 *
 * In memory the fits and events stay two flat lists on the [SavedSession] (so the screens keep working); each fit knows its node
 * ([StoredFit.nodeId]) and each event its node through its fit. The v4 file writes them grouped under their curve / pass.
 */

/** A node of the tree below the root: a [Curve] or a [RefinePass]. [chosenFitId] / [chosenOption] are the fit (and choice) last chosen or applied for it. */
sealed class TreeNode(val id: String, val atMs: Long) {
    var chosenFitId: String? = null
    var chosenOption: String? = null
}

/**
 * A branch: a target (built-in name or imported curve data, inside [settings]) with its fit settings. Its fits are the [SavedSession.fits]
 * whose [StoredFit.nodeId] is [id]. [legacy] marks the one curve of a session migrated from an old refine session: it can still be fitted,
 * applied and undone, but nothing new branches from it.
 */
class Curve(id: String, atMs: Long, var settings: SessionSettings, val legacy: Boolean = false, var name: String = settings.target.name) : TreeNode(id, atMs) {
    val targetName: String get() = settings.target.name
    /** The name the user gave this curve (null: the automatic one, [SessionTree.displayName]). [name] stays as stored (a stable key). */
    var customName: String? = null
    /** The preset last written for this curve (the event detail), or null. */
    var preset: String? = null
}

/** What a session was measured with: fixed for all of its spots and for every refine pass. */
class SessionConditions(
    /** The speaker volume as Music Assistant reported it ("32", "?" when unknown). */
    val volumeText: String,
    val highPass: HighPass?,
    val eqRateHz: Double,
    val otherEq: OtherEqMode,
) {
    /** The volume as a whole percent, or null when unknown. */
    val volumePercent: Int? get() = volumeText.trim().removeSuffix("%").trim().toDoubleOrNull()?.let { Math.round(it).toInt() }
}

/**
 * A measurement with a curve's EQ on, under the root's conditions. [appliedBands] is the EQ that was on (the curve's, or the previous pass's);
 * its fits (refits of those bands) are the [SavedSession.fits] with this node id and their [FitParams.passId] set.
 */
class RefinePass(
    id: String,
    val curveId: String,
    atMs: Long,
    val positions: MutableList<PositionResult>,
    val appliedBands: List<Band>,
    val conditions: SessionConditions,
    /** Individual: [appliedBands] are the LEFT side's; these are the right side's and the per-side gain that were on. */
    val appliedRight: List<Band>? = null,
    val appliedGainDb: Map<Side, Double> = emptyMap(),
) : TreeNode(id, atMs) {
    /** The EQ that was on during this pass. */
    val appliedEq: AppEq get() = AppEq(appliedBands, appliedRight, appliedGainDb)
}

/** The session's compression check: measured once, at the start (spot 1: sweeps 1, 1b, 1c). Refine passes do not run it. */
class CompressionCheck(val result: CompressionResult, val quietSweep: FrequencyResponse?, val repeatSweep: FrequencyResponse?)

object SessionTree {
    /** Parent id of curves: the raw sweeps. */
    const val ROOT = "root"

    const val REFINE_BRANCH_MESSAGE = "A new curve can only be fitted to the session's raw sweeps. A refine pass was measured with a curve's fit on, so another target fitted to it would be wrong."
    const val LEGACY_BRANCH_MESSAGE = "This session was made by the old Refine and its measurement already has a fit in it, so no new curve can be fitted to it. Measure a new session to try another target."
    const val LEGACY_REFINE_MESSAGE = "This is a legacy refine session: it can be refitted, applied and undone, but not refined again. Refine a curve of a new session instead."

    /** An event of a deleted curve / pass keeps its place with its fit id prefixed by this (\"deleted:fit-3\"). */
    const val DELETED_FIT_PREFIX = "deleted:"
    /** The applied-stack entry of an Apply whose node was deleted (never a node id). */
    const val DELETED_NODE = "(deleted)"
    const val ROOT_NOT_DELETABLE = "The raw sweeps are the session's measurement and cannot be deleted on their own. Delete the session instead."

    /** The fit settings a curve name can be told apart by (key to compare, words with this curve's value), in the order they are shown. */
    val SETTING_LABELS: List<Pair<(SessionSettings) -> Any?, (SessionSettings) -> String>> = listOf(
        { s: SessionSettings -> s.targetImportText } to { _: SessionSettings -> "imported" },
        { s: SessionSettings -> s.maxBoostDb } to { s: SessionSettings -> "boost ${DisplayFmt.dbWhole(s.maxBoostDb).let { t -> if (s.maxBoostDb == Math.rint(s.maxBoostDb)) t else DisplayFmt.db(s.maxBoostDb) }}" },
        { s: SessionSettings -> s.maxCutDb } to { s: SessionSettings -> "cut ${if (s.maxCutDb == Math.rint(s.maxCutDb)) DisplayFmt.dbWhole(s.maxCutDb) else DisplayFmt.db(s.maxCutDb)}" },
        { s: SessionSettings -> s.maxFilters } to { s: SessionSettings -> "${s.maxFilters} filters" },
        { s: SessionSettings -> s.flatnessDb } to { s: SessionSettings -> "flat \u00B1${DisplayFmt.db(s.flatnessDb)}" },
        { s: SessionSettings -> s.allowLowShelf to s.allowHighShelf } to { s: SessionSettings -> when { s.allowLowShelf && s.allowHighShelf -> "shelves"; s.allowLowShelf -> "low shelf only"; s.allowHighShelf -> "high shelf only"; else -> "no shelves" } },
        { s: SessionSettings -> s.narrowBass } to { s: SessionSettings -> if (s.narrowBass) "narrow bass" else "wide filters" },
        { s: SessionSettings -> s.levelOffsetDb } to { s: SessionSettings -> "level ${DisplayFmt.dbSigned(s.levelOffsetDb)}" },
        { s: SessionSettings -> s.smoothingScale } to { s: SessionSettings -> "smoothing \u00D7${s.smoothingScale}" },
        { s: SessionSettings -> s.alignLowHz to s.alignHighHz } to { s: SessionSettings -> "level ${DisplayFmt.hzRange(s.alignLowHz, s.alignHighHz)}" },
        { s: SessionSettings -> s.matchSideLevels } to { s: SessionSettings -> if (s.matchSideLevels) "sides matched" else "sides as measured" },
        { s: SessionSettings -> s.peakAllowDb to s.peakAllowGoal } to { s: SessionSettings -> "peaks ${DisplayFmt.db(s.peakAllowDb)}/${DisplayFmt.db(s.peakAllowGoal)}" },
        { s: SessionSettings -> s.rmsToleranceDb } to { s: SessionSettings -> "error allowance ${DisplayFmt.db(s.rmsToleranceDb)}" },
    )
}

// ---------------------------------------------------------------------------------------------------------------------- queries

/** True for a session migrated from an old Refine: its root measurement already contained an EQ. */
val SavedSession.rootIsLegacyRefine: Boolean get() = kind == MeasureKind.REFINE

/** The conditions of the root: editable before the first spot, fixed after (shown as "Measured with"). */
val SavedSession.conditions: SessionConditions get() = SessionConditions(volumeText, settings.highPass, settings.eqRateHz, settings.otherEq)

/** Volume, high-pass and other EQ can be edited until the first spot is kept; spots at other conditions do not combine. */
val SavedSession.conditionsEditable: Boolean get() = positions.isEmpty() && passes.isEmpty()

fun SavedSession.curve(id: String): Curve? = curves.firstOrNull { it.id == id }
fun SavedSession.pass(id: String): RefinePass? = passes.firstOrNull { it.id == id }
fun SavedSession.node(id: String): TreeNode? = curve(id) ?: pass(id)

/** The refine passes of a curve, oldest first (the chain). */
fun SavedSession.passesOf(curveId: String): List<RefinePass> = passes.filter { it.curveId == curveId }

/** The curve a node belongs to (a curve itself, or the curve of a pass). */
fun SavedSession.curveOf(nodeId: String): Curve? = curve(nodeId) ?: pass(nodeId)?.let { curve(it.curveId) }

/** The newest node of a curve's chain: its last refine pass, else the curve. This is the node a refine refines. */
fun SavedSession.latestNode(curveId: String): TreeNode? = passesOf(curveId).lastOrNull() ?: curve(curveId)

/** The node a fit belongs to; null for an unknown fit id. */
fun SavedSession.nodeOfFit(fitId: String?): TreeNode? {
    syncTree()
    val f = fits.firstOrNull { it.id == fitId } ?: return null
    return node(f.nodeId)
}

fun SavedSession.fitsOf(nodeId: String): List<StoredFit> { syncTree(); return fits.filter { it.nodeId == nodeId } }

/** The positions (spots) a fit was made from: the root's, or a refine pass's. */
fun SavedSession.positionsOf(p: FitParams): List<PositionResult> = p.passId?.let { pass(it)?.positions ?: throw IllegalArgumentException("no refine pass $it in this session") } ?: positions

/** The fit that stands for a node: the chosen one, else its newest. */
fun SavedSession.chosenFit(nodeId: String): StoredFit? {
    val n = node(nodeId) ?: return null
    return fits.firstOrNull { it.id == n.chosenFitId && it.nodeId == nodeId } ?: fitsOf(nodeId).lastOrNull()
}

/** The EQ of a node: the bands of its chosen fit (and choice, e.g. fewest filters); null when it has no fit. Individual: the LEFT side's ([eqOf]). */
fun SavedSession.bandsOf(nodeId: String): List<Band>? {
    val f = chosenFit(nodeId) ?: return null
    val n = node(nodeId)
    return f.optionBands(n?.chosenOption ?: f.option)
}

/** The whole EQ a node writes with the choice [option] (default the node's chosen one): mono, or both sides with their gain. */
fun SavedSession.eqOf(nodeId: String, option: String? = null): AppEq? {
    val f = chosenFit(nodeId) ?: return null
    return f.eqFor(option ?: node(nodeId)?.chosenOption ?: f.option)
}

/** The EQ of the curve's newest node (what a refine measures with), both sides. */
fun SavedSession.currentEqOf(curveId: String): AppEq? = latestNode(curveId)?.let { eqOf(it.id) }

/**
 * The Apply that put [nodeId] on the speaker and is not undone: its time and option, or null when the node is not the applied one.
 * The time is the newest Apply event of that node.
 */
fun SavedSession.appliedEventOf(nodeId: String): SessionEvent? {
    if (appliedNodeId != nodeId) return null
    return events.lastOrNull { it.type == SavedSession.EVENT_APPLY && nodeOfFit(it.fitId)?.id == nodeId }
}

/** Renames a curve (shown name only; its id and stored keys stay). Blank = back to the automatic name. */
fun SavedSession.renameCurve(curveId: String, name: String?) {
    val c = curve(curveId) ?: throw IllegalArgumentException("no curve $curveId in this session")
    c.customName = name?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * The name a curve is shown with. The user's name when set; else the target's name, and when other curves of this session have the same
 * target name, " · " plus each fit setting that differs among them with this curve's value ("Harman · boost 5 dB"); when none differs, " · 2",
 * " · 3" ... by the order they were added (the first keeps the plain name).
 */
fun SavedSession.displayName(c: Curve): String {
    c.customName?.let { return it }
    val base = c.name
    val same = curves.filter { it.customName == null && it.name == base }
    if (same.size < 2) return base
    val parts = SessionTree.SETTING_LABELS.filter { (key, _) -> same.map { key(it.settings) }.distinct().size > 1 }.map { (_, label) -> label(c.settings) }
    if (parts.isNotEmpty()) return base + " \u00B7 " + parts.joinToString(" \u00B7 ")
    val k = same.indexOf(c)
    return if (k <= 0) base else "$base \u00B7 ${k + 1}"
}

/** The EQ that "refine this curve" puts on the speaker and measures with: the bands of the curve's newest node. Null when the curve has no fit yet. */
fun SavedSession.currentBandsOf(curveId: String): List<Band>? = latestNode(curveId)?.let { bandsOf(it.id) }

// ---------------------------------------------------------------------------------------------------------------------- applied node

/**
 * The nodes written to the speaker and not undone, oldest first: an Apply pushes the node of its fit, an Undo pops the last one (the speaker
 * goes back to what it had before that Apply, i.e. the node applied earlier, or none).
 */
fun SavedSession.appliedStack(): List<String> {
    val st = ArrayList<String>()
    for (e in events) when (e.type) {
        // the Apply of a deleted curve / pass still counts (as a deleted node), so a later Undo pops it and not an older Apply
        SavedSession.EVENT_APPLY -> (nodeOfFit(e.fitId)?.id ?: SessionTree.DELETED_NODE.takeIf { e.fitId?.startsWith(SessionTree.DELETED_FIT_PREFIX) == true })?.let { st += it }
        SavedSession.EVENT_UNDO -> if (st.isNotEmpty()) st.removeAt(st.size - 1)
    }
    return st
}

/** The node whose EQ is on the speaker now (through applies and undos), or null when none (or this app's EQ is off, or the node was deleted). */
val SavedSession.appliedNodeId: String? get() = appliedStack().lastOrNull()?.takeIf { it != SessionTree.DELETED_NODE }

/** The curve of the applied node. */
val SavedSession.appliedCurveId: String? get() = appliedNodeId?.let { curveOf(it)?.id }

// ---------------------------------------------------------------------------------------------------------------------- building the tree

/** The curve a fit made with [s] belongs to: of a legacy refine session its one curve; else the newest curve with the same target (name and imported data). */
private fun SavedSession.curveForSettings(s: SessionSettings, createdAtMs: Long): Curve {
    if (rootIsLegacyRefine) return curves.firstOrNull() ?: Curve("curve-1", createdAtMs, s, legacy = true).also { curves += it }
    curves.lastOrNull { !it.legacy && it.settings.target.name == s.target.name && it.settings.targetImportText == s.targetImportText }?.let { return it }
    return Curve(nextCurveId(), createdAtMs, s).also { curves += it }
}

/**
 * Places every fit that has no node yet (made by a screen that does not know about curves): in the refine pass named by its params, else on
 * the curve of its target (created when there is none), and takes the chosen fit of each node from its last Apply. Cheap and idempotent.
 */
fun SavedSession.syncTree() {
    for (f in fits) {
        if (f.nodeId.isNotEmpty() && node(f.nodeId) != null) continue
        val pid = f.params.passId
        val n: TreeNode = if (pid != null && pass(pid) != null) pass(pid)!! else curveForSettings(f.params.settings, f.atMs)
        f.nodeId = n.id
        if (n is Curve) n.settings = f.params.settings
    }
    for (e in events) if (e.type == SavedSession.EVENT_APPLY && e.fitId != null) {
        val f = fits.firstOrNull { it.id == e.fitId } ?: continue
        val n = node(f.nodeId) ?: continue
        if (n.chosenFitId == null) { n.chosenFitId = f.id; n.chosenOption = e.option }
    }
}

/**
 * "Add a curve": a new branch from the raw sweeps, with its own target and fit settings; fit it with [SessionRecorder.addFit] (curve id) or
 * [SavedSession.addFit]. No new measurement. [parentNodeId] is where it is asked to branch from: null or [SessionTree.ROOT] (the raw sweeps).
 * A refine pass is refused (its measurement contains a curve's EQ) and so is a legacy refine session (its root does).
 */
fun SavedSession.addCurve(settings: SessionSettings, nowMs: Long, parentNodeId: String? = null): Curve {
    if (parentNodeId != null && parentNodeId != SessionTree.ROOT) {
        if (pass(parentNodeId) != null) throw IllegalArgumentException(SessionTree.REFINE_BRANCH_MESSAGE)
        if (curve(parentNodeId) == null) throw IllegalArgumentException("no node $parentNodeId in this session")
        // a curve is not a place to branch from either: curves come from the sweeps, not from each other
    }
    if (rootIsLegacyRefine) throw IllegalStateException(SessionTree.LEGACY_BRANCH_MESSAGE)
    syncTree()
    return Curve(nextCurveId(), nowMs, settings).also { curves += it }
}

/** Records [fit] under [curveId] (a new curve is never created here; null = the curve of the fit's target, or a refine pass named by its params). */
fun SavedSession.addFit(fit: StoredFit, curveId: String? = null): TreeNode {
    syncTree()
    val pid = fit.params.passId
    val n: TreeNode = when {
        pid != null -> pass(pid) ?: throw IllegalArgumentException("no refine pass $pid in this session")
        curveId != null -> curve(curveId) ?: throw IllegalArgumentException("no curve $curveId in this session")
        else -> curveForSettings(fit.params.settings, fit.atMs)
    }
    fit.nodeId = n.id
    ensureSpotIds()
    val from = positionsOf(fit.params)
    for (f in listOfNotNull(fit, fit.right) + fit.alternatives + (fit.right?.alternatives ?: emptyList()))
        if (f.params.spotIds.isEmpty()) f.params.spotIds = f.params.includedPositions.mapNotNull { from.getOrNull(it)?.spotId }.distinct()
    fit.alternatives.forEach { it.nodeId = n.id }
    fits += fit
    if (n is Curve) n.settings = fit.params.settings
    settings = fit.params.settings
    return n
}

/** Marks [fitId] (and the choice [option]) as the node's current EQ, e.g. after Apply or after the user picks another choice. */
fun SavedSession.choose(fitId: String, option: String? = null) {
    syncTree()
    val f = fits.firstOrNull { it.id == fitId } ?: throw IllegalArgumentException("no fit $fitId in this session")
    val n = node(f.nodeId) ?: return
    n.chosenFitId = fitId; n.chosenOption = option?.let { SessionMath.normaliseOption(it) }
}

/**
 * Adds a refine pass under [curveId]: the spots measured with that curve's current EQ on, under the session's conditions ([conditions], from
 * [RefineConditions.check] passing). The pass chains after the curve's newest pass. [appliedBands] defaults to [currentBandsOf] the curve.
 */
fun SavedSession.addRefinePass(
    curveId: String, nowMs: Long, positions: List<PositionResult>, appliedBands: List<Band>? = null, conditions: SessionConditions = this.conditions,
    appliedEq: AppEq? = null,
): RefinePass {
    syncTree()
    val c = curve(curveId) ?: throw IllegalArgumentException("no curve $curveId in this session")
    if (c.legacy || rootIsLegacyRefine) throw IllegalStateException(SessionTree.LEGACY_REFINE_MESSAGE)
    // an Individual curve's EQ is both sides ([appliedEq]); [appliedBands] alone is the mono form
    val eq = appliedEq ?: appliedBands?.let { AppEq(it) } ?: currentEqOf(curveId) ?: throw IllegalStateException("Curve \"${c.name}\" has no fit yet, so there is nothing to refine.")
    require(positions.isNotEmpty()) { "A refine pass needs at least one spot." }
    val p = RefinePass("${curveId}-pass-${passesOf(curveId).size + 1}", curveId, nowMs, positions.toMutableList(), eq.bands, conditions, eq.right, eq.gainDb)
    passes += p
    ensureSpotIds()
    return passes.last()
}

// ---------------------------------------------------------------------------------------------------------------------- delete

/** What a delete took away: the curve / pass ids, how many fits, and whether the node on the speaker was among them. */
class Removed(val nodeIds: List<String>, val passIds: List<String>, val fits: Int, val wasOnSpeaker: Boolean)

/**
 * Deletes curve [curveId] with every refine pass under it, their fits and the passes' measurements. Nothing is sent to the speaker.
 * The Apply / preset events of the deleted fits stay in the session with their fit id marked [SessionTree.DELETED_FIT_PREFIX], so the applied
 * stack keeps its order (a later Undo still pops the right Apply) and the tree shows no On-speaker marker until the next Apply.
 * The raw sweeps (the root) cannot be deleted this way.
 */
fun SavedSession.removeCurve(curveId: String): Removed {
    if (curveId == SessionTree.ROOT) throw IllegalArgumentException(SessionTree.ROOT_NOT_DELETABLE)
    syncTree()
    val c = curve(curveId) ?: throw IllegalArgumentException("no curve $curveId in this session")
    // the one curve of a session migrated from the old Refine IS its measurement: delete the session instead
    if (c.legacy || rootIsLegacyRefine) throw IllegalStateException(SessionTree.ROOT_NOT_DELETABLE)
    val passIds = passesOf(curveId).map { it.id }
    return removeNodes(listOf(curveId) + passIds, passIds) { curves.remove(c) }
}

/** Deletes the NEWEST refine pass of [curveId] (passes chain: an older one cannot go on its own), its fits and its measurement. */
fun SavedSession.removeLastPass(curveId: String): Removed {
    syncTree()
    val p = passesOf(curveId).lastOrNull() ?: throw IllegalArgumentException("curve $curveId has no refine pass")
    return removeNodes(listOf(p.id), listOf(p.id)) {}
}

/** True when [passId] is the newest pass of its curve (the only one that can be deleted on its own). */
fun SavedSession.isNewestPass(passId: String): Boolean = pass(passId)?.let { p -> passesOf(p.curveId).lastOrNull()?.id == p.id } == true

private fun SavedSession.removeNodes(nodeIds: List<String>, passIds: List<String>, dropCurve: () -> Unit): Removed {
    val onSpeaker = appliedNodeId in nodeIds
    val fitIds = fits.filter { it.nodeId in nodeIds }.map { it.id }.toSet()
    fits.removeAll { it.id in fitIds }
    passes.removeAll { it.id in passIds }
    dropCurve()
    for (i in events.indices) {
        val e = events[i]
        if (e.fitId != null && e.fitId in fitIds) events[i] = SessionEvent(e.atMs, e.type, SessionTree.DELETED_FIT_PREFIX + e.fitId, e.detail, e.option)
    }
    return Removed(nodeIds, passIds, fitIds.size, onSpeaker)
}

/**
 * The id of the next fit. Without a delete this is "fit-" + (fits + 1); after a delete it never repeats an id that is
 * still in the session or named by an event (a deleted fit's events keep their number).
 */
fun SavedSession.nextFitId(): String {
    val used = fits.mapNotNull { it.id.removePrefix("fit-").toIntOrNull() } + events.mapNotNull { e -> e.fitId?.substringAfterLast("fit-", "")?.toIntOrNull() }
    return "fit-" + (maxOf(fits.size, used.maxOrNull() ?: 0) + 1)
}

/** The id of the next curve ("curve-N"), never one still in the session after a delete. */
internal fun SavedSession.nextCurveId(): String =
    "curve-" + (maxOf(curves.size, curves.mapNotNull { it.id.removePrefix("curve-").toIntOrNull() }.maxOrNull() ?: 0) + 1)

// ---------------------------------------------------------------------------------------------------------------------- refine: are the conditions the same?

/** What the speaker has now, as the app reads it before a refine: null = could not be read. */
class LiveConditions(val volumePercent: Int?, val highPass: HighPass?, val otherEqOn: Int?)

/** One thing that is not as it was measured, and what restoring it means. */
class ConditionMismatch(val what: Kind, val text: String, val restore: Restore) {
    enum class Kind { VOLUME, HIGH_PASS, OTHER_EQ }

    sealed class Restore {
        data class Volume(val percent: Int) : Restore()
        data class HighPassSetting(val highPass: HighPass?) : Restore()
        /** Switch the speaker's other EQ off again (the session was measured with it off). */
        object OtherEqOff : Restore()
    }
}

class ConditionCheck(val mismatches: List<ConditionMismatch>, val unreadable: List<String> = emptyList()) {
    val ok: Boolean get() = mismatches.isEmpty() && unreadable.isEmpty()

    /** What to show: what differs and that the app can set it back. */
    fun message(): String? = when {
        ok -> null
        else -> (mismatches.map { it.text } + unreadable).joinToString(" ") + (if (mismatches.isNotEmpty()) " Restore the session's conditions before measuring: spots measured under other conditions do not compare with the first measurement." else "")
    }
}

/** The refine condition check: a refine pass is measured under the SAME conditions as the root (volume, high-pass, other EQ). */
object RefineConditions {
    fun check(session: SavedSession, live: LiveConditions): ConditionCheck = check(session.conditions, live)

    fun check(measured: SessionConditions, live: LiveConditions): ConditionCheck {
        val out = ArrayList<ConditionMismatch>()
        val unread = ArrayList<String>()
        val mv = measured.volumePercent
        if (mv != null) when {
            live.volumePercent == null -> unread += "The speaker's volume could not be read; the session was measured at ${DisplayFmt.volume(mv.toString())}."
            live.volumePercent != mv -> out += ConditionMismatch(ConditionMismatch.Kind.VOLUME,
                "The volume is ${DisplayFmt.volume(live.volumePercent.toString())}, the session was measured at ${DisplayFmt.volume(mv.toString())}.", ConditionMismatch.Restore.Volume(mv))
        }
        if (live.highPass != measured.highPass) out += ConditionMismatch(ConditionMismatch.Kind.HIGH_PASS,
            "The speaker's protective high-pass is ${live.highPass?.text() ?: "off"}, the session was measured with ${measured.highPass?.text() ?: "none"}.",
            ConditionMismatch.Restore.HighPassSetting(measured.highPass))
        if (measured.otherEq == OtherEqMode.OFF) when {
            live.otherEqOn == null -> unread += "The speaker's other EQ could not be read; the session was measured with it switched off."
            live.otherEqOn > 0 -> out += ConditionMismatch(ConditionMismatch.Kind.OTHER_EQ,
                "${live.otherEqOn} other EQ ${if (live.otherEqOn == 1) "filter is" else "filters are"} on, the session was measured with the speaker's other EQ switched off.", ConditionMismatch.Restore.OtherEqOff)
        }
        return ConditionCheck(out, unread)
    }
}
