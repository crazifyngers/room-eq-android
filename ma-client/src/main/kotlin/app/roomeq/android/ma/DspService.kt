package app.roomeq.android.ma

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * A full DSP config as it was before one of our writes. The app should persist these so undo survives a restart.
 *
 * It also carries the ownership record that was valid for that config: [fingerprint] is where this app's filter sat in [config] and
 * what it held (null: the config had no filter of this app). [DspService.undo] puts it back together with the config, so the filter an
 * undo brings back is still found as ours. [ownershipKnown] is false for a snapshot saved by v0.2.1 or earlier, which did not record
 * it: the undo then looks for a filter whose hash this app has committed for that speaker ([DspEditor.restoreOwnership]).
 */
data class DspSnapshot(
    val playerId: String,
    val label: String,
    val takenAtMillis: Long,
    val config: JsonObject,
    val fingerprint: OurFingerprint? = null,
    val ownershipKnown: Boolean = false,
    /** Where this app's high-pass sat in [config] (key [DspEditor.hpKey]) and what it held; null: the config had none. */
    val hpFingerprint: OurFingerprint? = null,
    /**
     * The config this app last wrote under this entry (its edit as sent, kept as JSON and compared like [DspService]'s read-back check). Undo
     * compares the live config with it to notice changes made by someone else after the write. Null for an entry saved without it: undo then
     * cannot tell its own write from a later change, so undo asks first ([DspService.undoChecked]).
     */
    val written: JsonObject? = null,
)

/** What an Apply would do to the speaker's DSP switch ([DspService.planApply]). */
class ApplyPlan(val dspWasOff: Boolean, val othersSwitchedOn: List<String>, val chain: List<String> = emptyList())

/** What [DspService.undoChecked] did. */
sealed class UndoResult {
    /** The earlier config is back ([config] is what was saved; the live one when it already was that). */
    class Restored(val config: JsonObject) : UndoResult()
    /** No undo entry. */
    object NothingToUndo : UndoResult()
    /** The live config differs from what this app wrote: nothing was changed. [description] says in short what differs. */
    class LiveChanged(val description: String) : UndoResult()
}

interface SnapshotStore {
    fun push(s: DspSnapshot)
    fun last(playerId: String): DspSnapshot?
    fun pop(playerId: String): DspSnapshot?
    /** Puts [s] in place of the player's newest entry (pushes it when there is none) in ONE write: a crash between a pop and a push would lose the entry. */
    fun replaceLast(s: DspSnapshot)
}

class InMemorySnapshotStore : SnapshotStore {
    private val m = ConcurrentHashMap<String, ArrayDeque<DspSnapshot>>()
    @Synchronized override fun push(s: DspSnapshot) { m.getOrPut(s.playerId) { ArrayDeque() }.addLast(s) }
    @Synchronized override fun last(playerId: String) = m[playerId]?.lastOrNull()
    @Synchronized override fun pop(playerId: String) = m[playerId]?.removeLastOrNull()
    @Synchronized override fun replaceLast(s: DspSnapshot) { m.getOrPut(s.playerId) { ArrayDeque() }.apply { removeLastOrNull(); addLast(s) } }
}

/**
 * What a measurement setup write would change: [chain] is the exact list of filters that will RUN during the measurement (the app's two marked
 * "(this app)", other EQ left on "(other EQ, kept)"); [others] are filters that DSP's switching on turns on too.
 */
data class SetupPlan(
    val changed: Boolean,
    val dspWasOff: Boolean,
    val chain: List<String>,
    val others: List<String>,
    /** Other EQ this setup switches off (they stay in the list, switched off). */
    val switchedOff: List<String> = emptyList(),
    /** Other EQ left running (mode Keep, or none could be switched off), described. */
    val keptOther: List<String> = emptyList(),
    /** Config-level gains that are not 0 dB ("input gain +3 dB"): reported, not changed. */
    val gainsReported: List<String> = emptyList(),
    /** The user's high-pass the app takes over, described; null when none is. */
    val adopted: String? = null,
    /** The user's enabled high-passes that are not the app's (listed when there are several). */
    val userHighPasses: List<String> = emptyList(),
    /** Sentences the user must see before measuring (a declined adoption, several high-passes, a changed chain ...). */
    val notes: List<String> = emptyList(),
    /** The filters switched off with their identity, for the session to record and for [DspService.reenableOtherEq]. */
    val switchedOffFilters: List<SwitchedOffFilter> = emptyList(),
) {
    /** True when the user must see the chain first: DSP was off with other filters, or something is switched off, adopted, reported or noted. */
    val needsConfirm: Boolean get() = (dspWasOff && others.isNotEmpty()) || switchedOff.isNotEmpty() || notes.isNotEmpty() || adopted != null || gainsReported.isNotEmpty()
}

/** One preset of a speaker's level-matched set: [curve] is the label after "<speaker> - req - " ("Uncorrected" for the reference), [gainDb] the matched cut it stores (0 dB or lower). */
data class PresetSetEntry(val name: String, val presetId: String, val gainDb: Double, val curve: String, val preset: MaDspPreset) {
    val isUncorrected: Boolean get() = curve == DspService.UNCORRECTED
}

data class ApplyResult(val edit: DspEdit, val saved: JsonObject, val snapshot: DspSnapshot?)

/** A speaker's DSP as [DspService.currentSetup] found it: the config with its ownership records, and the newest undo entry of that moment. */
class DspSetup(val snapshot: DspSnapshot, val undoTop: DspSnapshot?)

/**
 * Glue between [MaConnection] and [DspEditor]: every write is preceded by a read and a snapshot, followed by a read-back that
 * checks (a) our filter is stored as intended and (b) every other filter is identical to what was read before.
 * A save restarts playback when the player is playing (server players/controller.py:2570 on_player_dsp_change): callers
 * should stop playback (or wait for it to settle) before a measurement that follows a write.
 *
 * The connection is asked for the live client on every call, so a reconnect between two steps is harmless. A DSP save
 * that fails with a connection error is NEVER repeated blindly (the server may have applied it, and a repeat restarts
 * playback again or overwrites a change made meanwhile): [saveChecked] reconnects, re-reads the config and compares.
 */
class DspService(
    private val conn: MaConnection,
    private val editor: DspEditor = DspEditor(),
    private val snapshots: SnapshotStore = InMemorySnapshotStore(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val onEvent: (String) -> Unit = {},
) {
    /** One fixed client, no reconnect (tests and simple callers). */
    constructor(
        client: MaClient,
        editor: DspEditor = DspEditor(),
        snapshots: SnapshotStore = InMemorySnapshotStore(),
        clock: () -> Long = System::currentTimeMillis,
    ) : this(MaConnection.fixed(client), editor, snapshots, clock, {})

    /** Insert or replace our filter, leave the rest. Refuses grouped players. */
    fun applyCorrection(playerId: String, ours: OurEq, label: String = "apply fit", remove: List<SwitchedOffFilter> = emptyList()): ApplyResult {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        val (base, gone) = editor.withoutFilters(playerId, live, remove)
        return write(playerId, live, withRemoved(editor.withOurs(playerId, base, ours), live, gone), label)
    }

    /** [edit] was built on [base] (= [live] minus [gone]): it now reads as an edit of [live], with the removal counted as a change. */
    private fun withRemoved(edit: DspEdit, live: JsonObject, gone: List<SwitchedOffFilter>) =
        if (gone.isEmpty()) edit else edit.copy(previous = live, changed = true, removed = gone)

    /**
     * [applyCorrection] that also sets the app's high-pass to [hp] and the speaker's other EQ to [otherEq] (the session's
     * conditions), in ONE write with one undo entry ([DspEditor.withOursAndSetup]).
     */
    fun applyCorrectionWithConditions(playerId: String, ours: OurEq, hp: HighPass?, otherEq: OtherEqMode, label: String = "apply fit", remove: List<SwitchedOffFilter> = emptyList()): ApplyResult {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        val (base, gone) = editor.withoutFilters(playerId, live, remove)
        return write(playerId, live, withRemoved(editor.withOursAndSetup(playerId, base, ours, hp, otherEq), live, gone), label)
    }

    /**
     * What [applyCorrection] / [applyCorrectionWithConditions] (with [conditions]: hp and other-EQ mode, else null) would do to the speaker's DSP switch now:
     * [ApplyPlan.dspWasOff] when it is off (the write turns it on) and [ApplyPlan.othersSwitchedOn] the other filters that then start running.
     * Read-only; the same edit the write would make.
     */
    fun planApply(playerId: String, ours: OurEq, conditions: Pair<HighPass?, OtherEqMode>? = null, remove: List<SwitchedOffFilter> = emptyList()): ApplyPlan {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        val (base, _) = editor.withoutFilters(playerId, live, remove)
        val edit = if (conditions == null) editor.withOurs(playerId, base, ours) else editor.withOursAndSetup(playerId, base, ours, conditions.first, conditions.second)
        return ApplyPlan(edit.dspWasDisabled, editor.othersSwitchedOn(playerId, edit), editor.chainAfter(playerId, edit.updated, edit.hpFingerprint?.filterIndex, markOtherEq = true))
    }

    /** What Apply would delete from the speaker now: the filters of [wanted] that are still there and still switched off. Read-only. */
    fun plannedRemoval(playerId: String, wanted: List<SwitchedOffFilter>): List<SwitchedOffFilter> =
        editor.withoutFilters(playerId, conn.getDsp(playerId), wanted).second

    /** The preset named "<speaker> - req - <curve>" if there is one (config/dsp_presets/get). Read-only. */
    fun findPreset(speaker: String, curve: String): MaDspPreset? {
        val name = DspEditor.presetName(speaker, curve)
        return conn.getPresets().firstOrNull { it.name == name }
    }

    /**
     * The chain for a measurement in ONE write (one undo entry): the app's high-pass [hp] (null: none; an old one is removed), with
     * [switchOursOff] the 10-band filter off, with [otherEq] OFF the speaker's other EQ switched off, and with [adoptIndex] (see [adoptableHighPass])
     * the user's high-pass taken over in place. No write when the chain already is that. The caller shows [planSetup] first.
     */
    fun setup(playerId: String, hp: HighPass?, switchOursOff: Boolean, label: String, otherEq: OtherEqMode = OtherEqMode.KEEP, adoptIndex: Int? = null): ApplyResult {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        val edit = editor.withSetup(playerId, live, hp, switchOursOff, otherEq, adoptIndex)
        if (!edit.changed) {
            // an adoption alone changes no byte of the config: only the record of which filter is the app's is made (nothing to send, nothing to undo)
            if (edit.adopted) { editor.commit(edit); onEvent("DSP: the user's high-pass on $playerId is now this app's (taken over in place, nothing written)") }
            return ApplyResult(edit, live, null)
        }
        return write(playerId, live, edit, label)
    }

    /** What [setup] would do, read-only (same parameters). */
    fun planSetup(playerId: String, hp: HighPass?, switchOursOff: Boolean, otherEq: OtherEqMode = OtherEqMode.KEEP, adoptIndex: Int? = null): SetupPlan {
        val live = conn.getDsp(playerId)
        val edit = editor.withSetup(playerId, live, hp, switchOursOff, otherEq, adoptIndex)
        val adoptable = editor.adoptableHighPass(playerId, live)
        val users = editor.userHighPasses(playerId, live, resolve = false)
        val notes = ArrayList<String>()
        if (hp != null && !edit.adopted && adoptable != null) {
            notes += "Your own high-pass (${adoptable.second.text().replace('\u00A0', ' ')}) is not taken over, so it counts as other EQ and is " +
                (if (otherEq == OtherEqMode.OFF) "switched off" else "kept running") + "; this app adds its own high-pass."
        }
        if (users.size > 1) notes += "There are ${users.size} high-passes of yours in the chain (${users.joinToString("; ") { it.description }}): none is taken over; " +
            (if (otherEq == OtherEqMode.OFF && hp != null) "they are other EQ and are switched off." else if (hp != null) "they are other EQ and stay on." else "they are other EQ.")
        val adoptedText = if (edit.adopted) adoptable?.second?.let { "your high-pass ${it.text().replace('\u00A0', ' ')} (filter ${(edit.hpFingerprint?.filterIndex ?: 0) + 1})" } else null
        return SetupPlan(
            edit.changed || edit.adopted, edit.dspWasDisabled, editor.chainAfter(playerId, edit.updated, edit.hpFingerprint?.filterIndex, markOtherEq = true), editor.othersSwitchedOn(playerId, edit),
            switchedOff = edit.switchedOff.map { it.description }, keptOther = edit.keptOther, gainsReported = OtherEq.gainsReported(live),
            adopted = adoptedText, userHighPasses = if (users.size > 1) users.map { it.description } else emptyList(), notes = notes,
            switchedOffFilters = edit.switchedOff,
        )
    }

    /** The user's high-pass the app could take over (position and values), read from the speaker now; null when there is none, several, or an odd one. */
    fun adoptableHighPass(playerId: String): Pair<Int, HighPass>? = editor.adoptableHighPass(playerId, conn.getDsp(playerId))

    /** Every other-EQ filter in the speaker's chain now (on or off). Read-only. */
    fun otherEqNow(playerId: String): List<OtherEqFilter> = editor.otherEqFilters(playerId, conn.getDsp(playerId))

    /**
     * Switch the chosen filters of [filters] (positions [chosen] in that list) back on in ONE write with an undo entry (label "switch other EQ back on").
     * Only those filters change (enabled=true): the app's high-pass and correction filter and everything else stay as they are. A filter is found by type and
     * the hash of its whole JSON ignoring `enabled`; one that is not found is reported ([ReenableResult.notFound]), never guessed. The config's global DSP
     * switch is NOT changed: [ReenableResult.dspOff] tells when the filters will not run because of it.
     */
    fun reenableOtherEq(playerId: String, filters: List<SwitchedOffFilter>, chosen: List<Int>): ReenableResult {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        val r = editor.withOtherEqBackOn(playerId, live, chosen.distinct().mapNotNull { filters.getOrNull(it) })
        val w = if (r.edit.changed) write(playerId, live, r.edit, "switch other EQ back on") else null
        return ReenableResult(r.reenabled, r.notFound, r.alreadyOn, r.dspOff, w)
    }

    /** Switch only our filter off, for a raw measurement. No write when it is absent or already off. */
    fun disableOurs(playerId: String): ApplyResult {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        val edit = editor.withoutOurs(playerId, live)
        if (!edit.changed) return ApplyResult(edit, live, null)
        return write(playerId, live, edit, "disable ours (raw measurement)")
    }

    /** The newest undo snapshot of [playerId] (what [undo] would restore), or null. */
    fun lastSnapshot(playerId: String): DspSnapshot? = snapshots.last(playerId)

    /**
     * Restore the config that was live before the last write of ours. Returns the restored config, or null with nothing to undo.
     * When the live config already is that config nothing is saved (a save restarts playback) and the snapshot is just dropped.
     */
    fun undo(playerId: String): JsonObject? = (undoChecked(playerId, force = true) as? UndoResult.Restored)?.config

    /**
     * [undo] that does not overwrite changes made after this app wrote: when the live config differs from the one the entry's write left
     * ([DspSnapshot.written]), or the entry has no such record, and [force] is false, nothing is saved and [UndoResult.LiveChanged] says so, for the caller to ask. [force] goes on.
     */
    fun undoChecked(playerId: String, force: Boolean = false): UndoResult {
        val snap = snapshots.last(playerId) ?: return UndoResult.NothingToUndo
        val before = conn.getDsp(playerId)
        // An entry saved by 0.3.7rc5 or earlier has no record of what the app wrote, so the app cannot tell its own write from someone
        // else's change: when the live config is not already the restored one, the caller asks first.
        if (!force && snap.written == null && !same(snap.config, before)) {
            val d = "this app has no record of what it wrote for this entry"
            onEvent("DSP: undo of \"${snap.label}\" not done: $d")
            return UndoResult.LiveChanged(d)
        }
        if (!force && snap.written != null && !same(snap.config, before) && !same(snap.written, before)) {
            val d = describeChange(snap.written, before)
            onEvent("DSP: undo of \"${snap.label}\" not done: the live config changed after this app wrote it ($d)")
            return UndoResult.LiveChanged(d)
        }
        return UndoResult.Restored(undoNow(playerId, snap, before))
    }

    /** The speaker as it is now, to be put back by [restoreSetup]. Read-only: no write, no undo entry. */
    fun currentSetup(playerId: String): DspSetup {
        val live = conn.getDsp(playerId)
        editor.resolvePending(playerId, live)   // an unconfirmed save is settled first, or this app's fit would not be recorded as its own
        val now = DspSnapshot(playerId, "before this session", clock(), live, editor.ownedIn(playerId, live), ownershipKnown = true, hpFingerprint = editor.ownedHpIn(playerId, live))
        return DspSetup(now, snapshots.last(playerId))
    }

    /** True when a write of this app since [setup] was read still has its undo entry (or an entry from before it was undone). */
    fun writtenSince(setup: DspSetup): Boolean = !sameEntry(snapshots.last(setup.snapshot.playerId), setup.undoTop)

    /**
     * True when this app's fit ran in [setup] and, by the record of this app's last write since, no longer does (switched off, or another
     * EQ of this app is in its place). Reads nothing from the speaker.
     */
    fun fitReplaced(setup: DspSetup): Boolean {
        val fit = setup.snapshot.fingerprint ?: return false
        if (!runs(setup.snapshot.config, fit.hash) || !writtenSince(setup)) return false
        val written = snapshots.last(setup.snapshot.playerId)?.written ?: return true
        return !runs(written, fit.hash)
    }

    /** DSP on in [config], with a filter of this app with [hash] switched on. */
    private fun runs(config: JsonObject, hash: String): Boolean =
        (config["enabled"] as? JsonPrimitive)?.booleanOrNull == true && editor.filters(config).any {
            it is JsonObject && (it["enabled"] as? JsonPrimitive)?.booleanOrNull != false && DspEditor.matchesAny(it, listOf(hash))
        }

    private fun sameEntry(a: DspSnapshot?, b: DspSnapshot?): Boolean =
        if (a == null || b == null) a == null && b == null else a.takenAtMillis == b.takenAtMillis && a.label == b.label && same(a.config, b.config)

    /**
     * Puts [setup] back as a whole: its config in one save (none when the speaker already holds it), read back, with the record of which
     * filters in it are this app's. The undo entries pushed since it was read are dropped. Whatever changed the speaker's DSP since, also
     * by hand in Music Assistant, is overwritten.
     */
    fun restoreSetup(setup: DspSetup): JsonObject {
        val snap = setup.snapshot
        val playerId = snap.playerId
        val live = conn.getDsp(playerId)
        val back = if (same(snap.config, live)) live else {
            saveChecked(playerId, snap.config, live, snap.label)
            conn.getDsp(playerId).also { verifySame(snap.config, it, snap.label) }
        }
        while (snapshots.last(playerId) != null && writtenSince(setup)) snapshots.pop(playerId)
        onEvent("DSP: the setup from before this session is back on $playerId")
        onEvent("DSP: " + editor.restoreOwnership(playerId, snap, back))
        editor.settleGainOwnership(playerId, back)
        return back
    }

    private fun describeChange(written: JsonObject, live: JsonObject): String {
        val parts = ArrayList<String>()
        val keys = (written.keys + live.keys).filter { it != "preset_id" && it != "filters" && !JsonCanon.equivalent(written[it], live[it]) }
        if (keys.isNotEmpty()) parts += "settings changed: ${keys.joinToString(", ")}"
        val wf = written["filters"] as? JsonArray; val lf = live["filters"] as? JsonArray
        if (!JsonCanon.equivalent(wf, lf)) {
            parts += if (wf != null && lf != null && wf.size != lf.size) "${lf.size} filters now, ${wf.size} when this app wrote" else "a filter was edited"
        }
        return parts.joinToString("; ").ifEmpty { "the config differs" }
    }

    /** Keeps the entry's record of the last write of this app current after a write that has no entry of its own (gain, comparison). */
    private fun noteWritten(playerId: String, config: JsonObject) {
        val last = snapshots.last(playerId) ?: return
        if (last.written == null) return
        snapshots.replaceLast(last.copy(written = config))
    }

    private fun undoNow(playerId: String, snap: DspSnapshot, before: JsonObject): JsonObject {
        if (same(snap.config, before)) {
            onEvent("DSP: the config already is the one from before \"${snap.label}\"; nothing to restore")
            snapshots.pop(playerId)
            onEvent("DSP: " + editor.restoreOwnership(playerId, snap, before))
            return before
        }
        onEvent("DSP: restoring the config from before \"${snap.label}\"")
        val saved = saveChecked(playerId, snap.config, before, "undo")
        val back = conn.getDsp(playerId)
        verifySame(snap.config, back, "undo")
        snapshots.pop(playerId)
        // the config is back: so is the record of which filter in it is ours (and a save left unconfirmed before is void now)
        onEvent("DSP: " + editor.restoreOwnership(playerId, snap, back))
        return saved
    }

    /**
     * Save the current full chain (our filter on) as preset "<speaker> - req - <curve>". An existing preset with that name is updated
     * in place (same id) so names do not pile up. Returns null when our filter is not in the chain.
     * The chain always carries the app's level-match gain, switched OFF, before the limiter: with the value the preset already
     * stores (0 dB for a new one). No prompt at this layer: an overwrite confirmation is the UI's.
     */
    fun savePreset(playerId: String, speaker: String, curve: String): MaDspPreset? {
        val live = conn.getDsp(playerId)
        val name = DspEditor.presetName(speaker, curve)
        val existing = conn.getPresets().firstOrNull { it.name == name }
        val cfg = editor.presetConfig(playerId, live, storedGainDb(existing)) ?: return null
        return savePresetChecked(name, cfg, existing)
    }

    /** The matched gain a preset stores (0 dB when it has none; a stored boost is read as 0 dB). */
    private fun storedGainDb(p: MaDspPreset?): Double = p?.let { LevelGain.stateIn(it.config)?.gainDb }?.let { LevelGain.clampDb(it) } ?: 0.0

    private fun savePresetChecked(name: String, cfg: JsonObject, existing: MaDspPreset?): MaDspPreset = try {
        conn.connected().savePreset(name, cfg, existing?.presetId)
    } catch (e: MaConnectionException) {
        if (!conn.canReconnect) throw e
        // Without an id a repeat would create a second preset of the same name: look first, then update that one.
        onEvent("DSP: saving preset \"$name\" failed (${e.message}); reconnecting and reading the presets before deciding")
        conn.reconnect("preset save failed: ${e.message}")
        val now = conn.getPresets().firstOrNull { it.name == name }
        if (now != null && same(now.config, cfg)) { onEvent("DSP: preset \"$name\" was saved; not repeating"); now }
        else conn.connected().savePreset(name, cfg, now?.presetId ?: existing?.presetId)
    }

    // ---------------------------------------------------------------- level-matched preset sets

    /**
     * The presets of the set of [speaker]: exactly "<speaker> - req - Uncorrected" and "<speaker> - req - <curve>" ([DspEditor.presetName]).
     * Uncorrected comes first, the others in the server's order. A name that does not start with the exact prefix ("<speaker> - req - ") is
     * not in the set, whatever else it says. Read-only.
     */
    fun listPresetSet(speaker: String): List<PresetSetEntry> {
        val prefix = DspEditor.presetName(speaker, "")
        val all = conn.getPresets().filter { it.name.startsWith(prefix) && it.name.length > prefix.length && it.presetId != null }
            .map { PresetSetEntry(it.name, it.presetId!!, LevelGain.stateIn(it.config)?.gainDb?.let { g -> LevelGain.clampDb(g) } ?: 0.0, it.name.removePrefix(prefix), it) }
        return all.filter { it.isUncorrected } + all.filterNot { it.isUncorrected }
    }

    /**
     * Save the "<speaker> - req - Uncorrected" preset from the live chain: the live chain minus the app's correction filter, the app's
     * high-pass and every other filter kept, the level-match gain present, switched off, before the limiter. An existing Uncorrected preset
     * is updated in place (same id) and keeps its stored gain value.
     */
    fun saveUncorrectedPreset(playerId: String, speaker: String): MaDspPreset {
        val live = conn.getDsp(playerId)
        val name = DspEditor.presetName(speaker, UNCORRECTED)
        val existing = conn.getPresets().firstOrNull { it.name == name }
        val curves = listPresetSet(speaker).filterNot { it.isUncorrected }.map { SetMember(it.curve, it.preset.config) }
        val known = editor.committedHashes(playerId)
        val corrections = PresetSetCheck.correctionHashes(curves, known)
        // the live chain IS a curve preset of the set (a comparison or Music Assistant left it there): start from that preset, whose gain
        // filter in the slot is this app's, so it is not kept as a second gain filter next to the new one
        val asCurve = curves.firstOrNull { PresetSetCheck.sameChain(live, it.config) }
        val cfg = if (asCurve != null) editor.uncorrectedFromPreset(playerId, asCurve.config, corrections, storedGainDb(existing))
            else editor.uncorrectedConfig(playerId, live, storedGainDb(existing), corrections)
        PresetSetCheck.problem(curves + SetMember(UNCORRECTED, cfg), known)?.let { p ->
            throw MaException("Uncorrected cannot be made from the current setup of $speaker: the app cannot tell which filter is the fit of " +
                "${p.curves.joinToString(" and ")}. Apply a curve with this app once, then run the level match again. Nothing was saved.")
        }
        return savePresetChecked(name, cfg, existing)
    }

    /** Why the set of [entries] cannot be level-matched as it is ([PresetSetCheck.problem]), or null. Read-only. */
    fun setProblem(playerId: String, entries: List<PresetSetEntry>): SetProblem? =
        PresetSetCheck.problem(entries.map { SetMember(it.curve, it.preset.config) }, editor.committedHashes(playerId))

    /**
     * Store the matched gain [gainDb] (0 dB or lower) in [preset], still switched off. Only that filter of the stored config changes (the
     * preset is read again by id first; one that is gone is an error). Returns the saved preset.
     */
    fun saveMatchedGain(preset: MaDspPreset, gainDb: Double): MaDspPreset {
        LevelGain.checked(gainDb)
        requireSetName(preset.name)
        val id = preset.presetId ?: throw MaException("The preset \"${preset.name}\" has no id.")
        val current = conn.getPresets().firstOrNull { it.presetId == id } ?: throw MaException("The preset \"${preset.name}\" is not on the server any more.")
        val cfg = LevelGain.place(current.config, enabled = false, gainDb = gainDb).first
        return savePresetChecked(current.name, cfg, current)
    }

    /** Delete a preset of a set (its name must be "<speaker> - req - <curve>"; any other preset is refused). Not repeated blindly. */
    fun deleteSetPreset(preset: MaDspPreset) {
        requireSetName(preset.name)
        val id = preset.presetId ?: throw MaException("The preset \"${preset.name}\" has no id.")
        val c = conn.connected()
        try {
            c.removePreset(id)
        } catch (e: MaConnectionException) {
            if (!conn.canReconnect) throw e
            onEvent("DSP: deleting preset \"${preset.name}\" failed (${e.message}); reconnecting and reading the presets before deciding")
            conn.reconnectAfterFailure(c, "preset delete failed: ${e.message}")
            if (conn.getPresets().any { it.presetId == id }) conn.connected().removePreset(id) else onEvent("DSP: preset \"${preset.name}\" was deleted; not repeating")
        }
    }

    private fun requireSetName(name: String) =
        require(name.contains(" - req - ") && !name.startsWith(" - req - ") && !name.endsWith(" - req - ")) { "\"$name\" is not a preset of this app." }

    // ---- comparisons

    /**
     * Start of a comparison: the live config as it is now, with the ownership records valid for it. Read-only (no write, no undo entry): keep
     * the result and hand it to [endComparison]. Not pushed to the undo store: a comparison writes dozens of times.
     */
    fun beginComparison(playerId: String): DspSnapshot {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        return DspSnapshot(playerId, "before comparison", clock(), live, editor.ownedIn(playerId, live), ownershipKnown = true, hpFingerprint = editor.ownedHpIn(playerId, live))
    }

    /**
     * ONE `config/players/dsp/save` of [preset]'s full config with the app's gain filter switched [gainOn] (and the value the preset stores),
     * then a read-back that must equal what was sent. The calls are the same every time, also when the target equals what is live
     * (players/get, dsp/get, dsp/save, dsp/get): the identical config is saved and read back. Save, not apply_preset: apply_preset would
     * leave the gain disabled and need a second save and a second stream restart. No undo entry. Never repeated blindly after a connection
     * failure ([saveChecked]). Returns the config read back.
     */
    fun switchComparison(playerId: String, preset: MaDspPreset, gainOn: Boolean): JsonObject {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        return writeGain(playerId, live, editor.withPresetGain(playerId, live, preset.config, gainOn), "comparison: switch")   // neutral on purpose: this label reaches the event log, which must not tell a blind listener which preset is live
    }

    /**
     * End of a comparison: the config of [before] (from [beginComparison]) is saved back exactly, with the app's level-match gain off, and
     * the ownership records of that moment are restored. When the live config already is that config nothing is saved.
     */
    fun endComparison(playerId: String, before: DspSnapshot): JsonObject {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        val target = editor.levelGainIn(playerId, before.config)?.takeIf { it.enabled }
            ?.let { LevelGain.place(before.config, enabled = false, gainDb = it.gainDb, at = it.index).first } ?: before.config
        val back = if (same(live, target)) live else saveChecked(playerId, target, live, "end of comparison").let {
            conn.getDsp(playerId).also { b -> verifySame(target, b, "end of comparison") }
        }
        onEvent("DSP: the comparison ended; ${if (same(live, target)) "the config already was the one from before it" else "the config from before it is restored"}")
        onEvent("DSP: " + editor.restoreOwnership(playerId, before, back))
        editor.settleGainOwnership(playerId, back)
        noteWritten(playerId, back)
        return back
    }

    /**
     * Flip ONLY the app's level-match gain in the live config: switched [enabled] at [gainDb] (0 dB or lower; inserted before the limiter when
     * the chain has none). For the level-matching passes: load a preset with the gain at 0 dB, then switch it on with the measured value.
     * One `config/players/dsp/save` and a read-back that must equal it, every time (also when nothing changes). No undo entry.
     */
    fun setLevelGain(playerId: String, enabled: Boolean, gainDb: Double): JsonObject {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        return writeGain(playerId, live, editor.withLevelGain(playerId, live, enabled, gainDb), "level match gain ${if (enabled) "on" else "off"} at $gainDb dB")
    }

    /**
     * Crash recovery: when the speaker's live DSP has the app's level-match gain switched ON (a comparison was cut short), switch it back off
     * with ONE save (only that filter changes), log it, and return true. Returns false, without any write, when it is not there or already off.
     * Needs only the persisted fingerprint store (see [DspEditor.locateGain]), so it works after the app was restarted.
     */
    fun recoverLevelGain(playerId: String): Boolean {
        val live = conn.getDsp(playerId)
        val state = editor.locateGain(playerId, live)?.let { LevelGain.stateOf(it, editor.filters(live)[it] as JsonObject) }
        if (state == null || !state.enabled) return false
        onEvent("DSP: the level match gain on $playerId was left switched on (${state.gainDb} dB); switching it off")
        writeGain(playerId, live, editor.withLevelGain(playerId, live, false, LevelGain.clampDb(state.gainDb)), "level match gain off (recovery)")
        return true
    }

    /** One save + read-back of a gain edit, without an undo entry. The record of the value is written (pending) before the save and committed after the read-back. */
    private fun writeGain(playerId: String, live: JsonObject, edit: DspEdit, label: String): JsonObject {
        editor.markPending(edit)
        saveChecked(playerId, edit.updated, live, label)
        val back = conn.getDsp(playerId)
        verifySame(edit.updated, back, label)
        editor.commit(edit)
        noteWritten(playerId, edit.updated)
        return back
    }

    private fun write(playerId: String, live: JsonObject, edit: DspEdit, label: String): ApplyResult {
        // What this save will store is recorded (persistently) BEFORE it is sent: if the read-back is lost the next read of this
        // speaker finds the record and can tell a save that landed from one that did not (DspEditor.resolvePending). It is done
        // before the undo entry is pushed: if it refuses (another save is unconfirmed), nothing has been changed.
        editor.markPending(edit)
        // [live] was just searched for our filter by withOurs/withoutOurs (which also settled an earlier unconfirmed save): what is
        // recorded with the undo entry is the ownership that is valid for exactly this config
        val snap = DspSnapshot(playerId, label, clock(), live, editor.ownedIn(playerId, live), ownershipKnown = true, hpFingerprint = editor.ownedHpIn(playerId, live), written = edit.updated)
        snapshots.push(snap)
        try {
            val saved = saveChecked(playerId, edit.updated, live, label)
            val back = conn.getDsp(playerId)
            verifySame(edit.updated, back, label)
            onEvent("DSP: \"$label\" saved and read back OK")
            editor.commit(edit)
            return ApplyResult(edit, saved, snap)
        } catch (e: Exception) {
            // The snapshot is an undo entry for a write that happened. If the speaker's config is verifiably still what we read, no
            // write happened: drop the entry, or a later undo would pop it instead of the right one. If it changed, or cannot be
            // read, keep it: it is how the change is taken back.
            // The unconfirmed record is NOT settled here: a frame that was sent before the connection broke can still reach Music
            // Assistant after this read. The next read of this speaker (DspEditor.locate) settles it, whichever way it went.
            val now = runCatching { conn.getDsp(playerId) }.getOrNull()
            if (now != null && same(now, live)) {
                snapshots.pop(playerId)
                onEvent("DSP: \"$label\" failed and the config on $playerId is unchanged; no undo entry kept")
            } else {
                onEvent("DSP: \"$label\" failed and the config on $playerId may have changed; the undo entry is kept (an unconfirmed save is settled on the next read)")
            }
            throw e
        }
    }

    /**
     * config/players/dsp/save without a blind repeat. On a connection failure the server may or may not have applied the
     * save, so: reconnect, read the live config, and compare with [intended] and with [before] (what was live when we
     * decided to save). Applied -> done, do not repeat. Still the old config -> nothing happened, save once more.
     * Anything else -> someone changed it meanwhile: stop, never overwrite.
     */
    private fun saveChecked(playerId: String, intended: JsonObject, before: JsonObject, label: String): JsonObject {
        onEvent("DSP: saving \"$label\" to $playerId")
        val c = conn.connected()
        try {
            return c.saveDsp(playerId, intended)
        } catch (e: MaConnectionException) {
            if (!conn.canReconnect) throw e
            onEvent("DSP: save \"$label\" failed (${e.message}); reconnecting and re-reading the config before deciding (no blind repeat)")
            conn.reconnectAfterFailure(c, "DSP save failed: ${e.message}")
            val live = conn.getDsp(playerId)
            return when {
                same(intended, live) -> { onEvent("DSP: the save had been applied; not repeating it"); live }
                same(before, live) -> {
                    onEvent("DSP: the save had not been applied (config unchanged); repeating it once")
                    conn.connected().saveDsp(playerId, intended)
                }
                else -> throw MaException(
                    "DSP save '$label' failed (${e.message}) and the live config on $playerId is now neither the old nor the new one " +
                        "(changed in Music Assistant meanwhile?). Not repeating the save. Read the speaker's chain again and decide.",
                    cause = e,
                )
            }
        }
    }

    /** Compare stored vs intended config; preset_id is ignored (the server clears it on save). */
    private fun verifySame(intended: JsonObject, stored: JsonObject, what: String) {
        if (!same(intended, stored)) {
            throw MaException("DSP read-back after '$what' differs from what was written; undo with the snapshot. stored=$stored")
        }
    }

    /**
     * Same config? Numbers compare as numbers (1e-9 relative, 1e-12 absolute: "1.0E-4" = "0.0001" = "1.0e-04", "30" = "30.0"),
     * strings and booleans exactly; `preset_id` is ignored because the server clears it on every save.
     */
    private fun same(a: JsonObject, b: JsonObject): Boolean = JsonCanon.equivalent(a, b, ignoreTopLevelKeys = setOf("preset_id"))

    companion object {
        /** The curve label of the reference preset of a set: "<speaker> - req - Uncorrected". */
        const val UNCORRECTED = "Uncorrected"
    }
}
