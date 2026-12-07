package app.roomeq.android.ma

import kotlinx.serialization.json.JsonObject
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
    /** v0.2.8: where this app's high-pass sat in [config] (key [DspEditor.hpKey]) and what it held; null: the config had none. */
    val hpFingerprint: OurFingerprint? = null,
)

interface SnapshotStore {
    fun push(s: DspSnapshot)
    fun last(playerId: String): DspSnapshot?
    fun pop(playerId: String): DspSnapshot?
}

class InMemorySnapshotStore : SnapshotStore {
    private val m = ConcurrentHashMap<String, ArrayDeque<DspSnapshot>>()
    @Synchronized override fun push(s: DspSnapshot) { m.getOrPut(s.playerId) { ArrayDeque() }.addLast(s) }
    @Synchronized override fun last(playerId: String) = m[playerId]?.lastOrNull()
    @Synchronized override fun pop(playerId: String) = m[playerId]?.removeLastOrNull()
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
    /** v0.2.8: other EQ this setup switches off (they stay in the list, switched off). */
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

data class ApplyResult(val edit: DspEdit, val saved: JsonObject, val snapshot: DspSnapshot?)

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
    fun applyCorrection(playerId: String, ours: OurEq, label: String = "apply correction", remove: List<SwitchedOffFilter> = emptyList()): ApplyResult {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        val (base, gone) = editor.withoutFilters(playerId, live, remove)
        return write(playerId, live, withRemoved(editor.withOurs(playerId, base, ours), live, gone), label)
    }

    /** [edit] was built on [base] (= [live] minus [gone]): it now reads as an edit of [live], with the removal counted as a change. */
    private fun withRemoved(edit: DspEdit, live: JsonObject, gone: List<SwitchedOffFilter>) =
        if (gone.isEmpty()) edit else edit.copy(previous = live, changed = true, removed = gone)

    /**
     * v0.3.1: [applyCorrection] that also sets the app's high-pass to [hp] and the speaker's other EQ to [otherEq] (the session's
     * conditions), in ONE write with one undo entry ([DspEditor.withOursAndSetup]).
     */
    fun applyCorrectionWithConditions(playerId: String, ours: OurEq, hp: HighPass?, otherEq: OtherEqMode, label: String = "apply correction", remove: List<SwitchedOffFilter> = emptyList()): ApplyResult {
        conn.player(playerId).requireUngrouped()
        val live = conn.getDsp(playerId)
        val (base, gone) = editor.withoutFilters(playerId, live, remove)
        return write(playerId, live, withRemoved(editor.withOursAndSetup(playerId, base, ours, hp, otherEq), live, gone), label)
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
     * v0.2.8: the chain for a measurement in ONE write (one undo entry): the app's high-pass [hp] (null: none; an old one is removed), with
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

    /** v0.2.8: every other-EQ filter in the speaker's chain now (on or off). Read-only. */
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
    fun undo(playerId: String): JsonObject? {
        val snap = snapshots.last(playerId) ?: return null
        val before = conn.getDsp(playerId)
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
     */
    fun savePreset(playerId: String, speaker: String, curve: String): MaDspPreset? {
        val live = conn.getDsp(playerId)
        val cfg = editor.presetConfig(playerId, live) ?: return null
        val name = DspEditor.presetName(speaker, curve)
        val existing = conn.getPresets().firstOrNull { it.name == name }
        return try {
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
    }

    private fun write(playerId: String, live: JsonObject, edit: DspEdit, label: String): ApplyResult {
        // What this save will store is recorded (persistently) BEFORE it is sent: if the read-back is lost the next read of this
        // speaker finds the record and can tell a save that landed from one that did not (DspEditor.resolvePending). It is done
        // before the undo entry is pushed: if it refuses (another save is unconfirmed), nothing has been changed.
        editor.markPending(edit)
        // [live] was just searched for our filter by withOurs/withoutOurs (which also settled an earlier unconfirmed save): what is
        // recorded with the undo entry is the ownership that is valid for exactly this config
        val snap = DspSnapshot(playerId, label, clock(), live, editor.ownedIn(playerId, live), ownershipKnown = true, hpFingerprint = editor.ownedHpIn(playerId, live))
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
}
