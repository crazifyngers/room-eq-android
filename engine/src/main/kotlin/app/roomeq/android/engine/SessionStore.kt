package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CompressionResult
import app.roomeq.android.core.analysis.CompressionStatus
import java.io.File
import java.security.SecureRandom

/** Saved sessions as one file each (`<id>.json`, the [SessionFile] text) in [dir]. Writes are atomic (temp file, then rename). */
class FileSessionStore(private val dir: File) {
    init { dir.mkdirs() }

    private fun file(id: String): File {
        require(ID_RE.matches(id)) { "bad session id" }
        return File(dir, "$id.json")
    }

    @Synchronized fun save(s: SavedSession) {
        val f = file(s.id)
        val tmp = File(dir, "${s.id}.json.tmp")
        tmp.writeText(SessionFile.encode(s))
        if (!tmp.renameTo(f)) { f.delete(); check(tmp.renameTo(f)) { "could not write ${f.name}" } }
    }

    @Synchronized fun load(id: String): SavedSession? = file(id).takeIf { it.isFile }?.let { SessionFile.decode(it.readText()) }

    @Synchronized fun text(id: String): String? = file(id).takeIf { it.isFile }?.readText()

    /**
     * Removes the saved session's file (and a half-written temp file of it). Returns whether there was a session to delete.
     * It only touches this phone's files: nothing is sent to Music Assistant, so the speaker's EQ and the undo history stay as they are.
     */
    @Synchronized fun delete(id: String): Boolean {
        val f = file(id)
        File(dir, "$id.json.tmp").delete()
        return f.delete()
    }

    /** Newest first. Files that are not readable sessions are skipped. */
    @Synchronized fun list(): List<SessionSummary> =
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray())
            .mapNotNull { f -> runCatching { SessionFile.summary(f.readText()) }.getOrNull() }
            .sortedByDescending { it.createdAtMs }

    /**
     * Reads a session file and stores it. Returns the session and whether this phone already had one with that id (then the file
     * is NOT stored again: the copy on the phone may have newer fits). Throws [SessionFileException] for anything not a session-2 file.
     */
    @Synchronized fun import(text: String): Pair<SavedSession, Boolean> {
        val s = SessionFile.decode(text)
        if (!ID_RE.matches(s.id)) throw SessionFileException("The session file has an id this app does not accept.")
        file(s.id).takeIf { it.isFile }?.let { return SessionFile.decode(it.readText()) to true }
        s.imported = true
        save(s)
        return s to false
    }

    companion object {
        val ID_RE = Regex("[A-Za-z0-9_-]{1,80}")
        private val rnd = SecureRandom()
        fun newId(nowMs: Long, playerId: String): String {
            val t = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date(nowMs))
            return t + "-" + playerId.replace(Regex("[^A-Za-z0-9]+"), "").take(12) + "-" + "%04x".format(rnd.nextInt(0x10000))
        }
    }
}

/** The note on the compression check after the first spot was measured again. */
const val FIRST_SPOT_AGAIN_NOTE = "The first spot was measured again, so compression was not judged"

/**
 * Keeps the saved record of one live session up to date: written after every position, fit, apply, undo, preset and when the
 * session ends, so a session that stops partway (app closed, killed, error) is still there. Nothing is written before the first
 * position exists (there is nothing to redo yet). Save failures never stop the measurement: they go to [onError].
 */
class SessionRecorder(
    private val store: FileSessionStore,
    val session: SavedSession,
    private val now: () -> Long = System::currentTimeMillis,
    private val onError: (Throwable) -> Unit = {},
    /** The live session log: every save keeps the file's log up to date, so nothing after the last position is lost. */
    private val logSource: (() -> List<String>)? = null,
    /**
     * The log the session file already held when this recorder was made for a REOPENED saved session. It stays in front of what
     * this opening logs, so reopening and leaving never replaces the measurement's own log.
     */
    private val priorLog: List<String> = emptyList(),
    /** Called after the session file was written (never after a refused or failed save): the caller then drops what it only held until the file had it. */
    private val onSaved: () -> Unit = {},
) {
    /** The log to store and export for [live] lines of this opening: [priorLog], a marker, then [live]; just [live] for a new session. */
    fun fullLog(live: List<String>): List<String> = mergeLog(priorLog, live)

    /** True once [deleteSession] ran: nothing is written again (the screen that was showing the session still saves on its way out). */
    @Volatile var deleted = false
        private set

    /** Deletes this session's file for good. Never touches the speaker. A later save does nothing, so it cannot come back. */
    @Synchronized fun deleteSession(): Boolean { deleted = true; return store.delete(session.id) }

    @Synchronized fun addPosition(p: PositionResult) { session.positions += p; session.ensureSpotIds(); save() }

    /**
     * Individual: adds one spot's left and right blocks; the first block of each side carries its compression check (stored per side on the
     * session) and the first pair the side check ([SavedSession.sideCheck]).
     */
    @Synchronized fun addSidePair(pair: MeasurementEngine.SidePair) {
        val first = session.positions.isEmpty()
        session.positions += pair.left; session.positions += pair.right
        for (p in listOf(pair.left, pair.right)) {
            val side = p.side ?: continue
            if (session.compressionBySide[side] == null) p.compression?.let { session.compressionBySide[side] = CompressionCheck(it, p.quietSweep, p.repeatSweep) }
        }
        session.ensureSpotIds()
        if (first || session.sideCheck == null) { session.sideCheck = pair.sideCheck(); session.sideCheckSpot = session.positions.last().spotId }
        save()
    }

    /**
     * A spot measured again: [fresh] (one position, or the left and right blocks) takes the place of the positions named [name], so
     * names, order and a left-out mark stay. The new recording gets a new spot number. A curve fitted from the old recording keeps
     * the old number, so it counts as fitted from another set of spots until it is fitted again; its filters do not change. A refine
     * pass holds recordings of its own of the same spot: those, and the pass's fits, follow the new number.
     *
     * A new first spot replaces the compression check that came from the old one: a spot measured again while others are kept makes
     * none, so it is marked not judged. The side check is replaced when it was made with the replaced spot.
     */
    @Synchronized fun replaceSpot(name: String, fresh: List<PositionResult>) {
        // fits and positions are numbered first: a fit still without numbers would otherwise take the new recording's
        session.syncFitSpots()
        val found = session.positions.indexOfFirst { it.name == name }
        val old = session.positions.getOrNull(found)
        val at = if (found < 0) session.positions.size else found
        session.positions.removeAll { it.name == name }
        session.positions.addAll(at, fresh.map { it.copy(spotId = 0, leftOut = old?.leftOut == true) })
        if (at == 0) {
            for (i in fresh.indices) {
                val p = session.positions[i]
                val side = p.side
                val was = if (side == null) session.compressionCheck else session.compressionBySide[side]
                val c = p.compression ?: if (was == null) continue else CompressionResult.notRun(CompressionStatus.NOT_JUDGED, FIRST_SPOT_AGAIN_NOTE)
                val check = CompressionCheck(c, p.quietSweep, p.repeatSweep)
                if (side == null) session.compressionCheck = check else session.compressionBySide[side] = check
                // as a reload would read it: the check travels with the first spot
                session.positions[i] = p.copy(compression = c)
            }
        }
        session.ensureSpotIds()
        val id = session.positions[at].spotId
        if (old != null) session.renumberInPasses(old.spotId, id)
        if (fresh.size == 2 && (session.sideCheck == null || session.sideCheckSpot == old?.spotId)) {
            session.sideCheck = MeasurementEngine.SidePair(fresh[0], fresh[1]).sideCheck()
            session.sideCheckSpot = id
        }
        session.syncFitSpots()
        save()
    }

    /** Drops the last spot: its left and right blocks in an Individual session, else the last position. */
    @Synchronized fun removeLastSpot() {
        if (session.channelMode != ChannelMode.INDIVIDUAL) { removeLastPosition(); return }
        val last = session.positions.lastOrNull()?.spotId
        repeat(2) { if (session.positions.lastOrNull()?.side != null) session.positions.removeLastOrNull() }
        last?.let { session.dropSideCheckOf(it) }
        if (session.positions.isEmpty()) { session.compressionBySide.clear(); session.sideCheck = null; store.delete(session.id) } else save()
    }

    /** Leaves a spot out of the curve or puts it back ([setSpotLeftOut]) and saves. Never touches the speaker. */
    @Synchronized fun setSpotLeftOut(spotId: Int, out: Boolean) { session.setSpotLeftOut(spotId, out); save() }

    /** Deletes a spot ([SavedSession.deleteSpot]) and saves; deleting the only spot empties the session and removes its file. */
    @Synchronized fun deleteSpot(spotId: Int) {
        session.deleteSpot(spotId)
        if (session.positions.isEmpty()) { session.compressionCheckDeleted = false; store.delete(session.id) } else save()
    }

    /** Deletes a curve with its passes ([SavedSession.removeCurve]) and saves. Never touches the speaker. */
    @Synchronized fun removeCurve(curveId: String): Removed = session.removeCurve(curveId).also { save() }

    /** Deletes the newest refine pass of [curveId] ([SavedSession.removeLastPass]) and saves. */
    @Synchronized fun removeLastPass(curveId: String): Removed = session.removeLastPass(curveId).also { save() }

    @Synchronized fun removeLastPosition() {
        session.positions.removeLastOrNull()
        if (session.positions.isNotEmpty()) save() else store.delete(session.id)
    }

    /** Records a fit made from the first [FitParams.includedPositions] positions with [params]; returns the stored fit. */
    @Synchronized fun addFit(params: FitParams, o: FitOutcome, curveId: String? = null): StoredFit {
        val f = Retune.toStored(session.nextFitId(), now(), params, o)
        session.addFit(f, curveId)
        save()
        return f
    }

    /** Records an Individual curve's two fits ([Retune.fitSides]) as one stored fit (left, with the right one attached). */
    @Synchronized fun addStereoFit(o: Retune.StereoOutcome, curveId: String? = null): StoredFit {
        val f = Retune.toStoredStereo(session.nextFitId(), now(), o)
        session.addFit(f, curveId)
        save()
        return f
    }

    /** An Apply ends the session (a Refine or a New measurement that wrote the EQ is finished, same as after "End session"). */
    @Synchronized fun event(type: String, fitId: String?, detail: String, option: String? = null) {
        session.events += SessionEvent(now(), type, fitId, detail, option)
        if (type == SavedSession.EVENT_APPLY) {
            session.status = SessionStatus.ENDED
            if (fitId != null) runCatching { session.choose(fitId, option) }
        }
        if (type == SavedSession.EVENT_PRESET) fitId?.let { id -> session.nodeOfFit(id)?.let { n -> session.curveOf(n.id)?.preset = detail } }
        save()
    }

    @Synchronized fun update(block: (SavedSession) -> Unit) { block(session); save() }

    @Synchronized fun end(log: List<String>) { session.status = SessionStatus.ENDED; session.log = fullLog(log); save() }

    /** Writes the session file; true when it was written (false: deleted, nothing measured yet, or the write failed, which goes to the error callback). */
    @Synchronized fun save(log: List<String>? = null): Boolean {
        if (deleted) return false
        (log ?: logSource?.invoke())?.let { session.log = fullLog(it) }
        if (session.positions.isEmpty()) return false
        session.updatedAtMs = now()
        try { store.save(session) } catch (e: Exception) { onError(e); return false }
        runCatching { onSaved() }.onFailure { onError(it) }
        return true
    }
}

/** Marker between the log a saved session already held and the lines of the opening that follows it. */
const val REOPENED_MARKER = "--- saved session reopened: the lines below are from this opening, the lines above from when it was measured ---"

/**
 * [prior] (the stored log of a saved session) followed by [live] (this opening's lines). An opening that only logged its own
 * "session opened" line changes nothing, so opening and closing a session again and again does not grow the file.
 */
fun mergeLog(prior: List<String>, live: List<String>): List<String> = when {
    prior.isEmpty() -> live
    live.size <= 1 -> prior
    else -> prior + REOPENED_MARKER + live
}
