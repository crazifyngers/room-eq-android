package app.roomeq.android.ma

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * One parametric EQ band, shaped like ParametricEQBand (music_assistant_models/dsp.py:72-86).
 * [type] is one of peak, low_shelf, high_shelf, high_pass, low_pass, notch. Limits (dsp.py:100-118): frequency (0, 100000] Hz,
 * Q 0.01..100, gain -60..60 dB.
 */
data class EqBand(
    val frequency: Double,
    val q: Double,
    val gain: Double,
    val type: String = "peak",
    val enabled: Boolean = true,
    val channel: String = "ALL",
) {
    fun toJson(): JsonObject = buildJsonObject {
        // key order matches what MA returns (live read of 2.10.14)
        put("frequency", frequency); put("q", q); put("gain", gain)
        put("type", type); put("enabled", enabled); put("channel", channel)
    }
}

/**
 * The filter this app owns: one parametric_eq filter (ParametricEQFilter, dsp.py:90-118) with its bands and preamp.
 *
 * [perChannelPreamp] ("FL"/"FR" -> dB; empty for mono and Combined): Music Assistant 2.10.15 helpers/dsp.py:85-107 applies
 * `preamp` alone as one `volume` filter when every per-channel value is 0, and otherwise a `pan=stereo` filter whose gain per side is
 * `preamp + per_channel_preamp[side]` (dsp.py:96-98; a side that is not listed counts 0). So the total gain of a side is always
 * preamp + per_channel_preamp[side]. models 1.1.205 dsp.py:105-109 refuses ALL as a key and values outside -60..60 dB.
 */
data class OurEq(val bands: List<EqBand>, val preamp: Double = 0.0, val perChannelPreamp: Map<String, Double> = emptyMap()) {
    init {
        require(perChannelPreamp.keys.all { it == "FL" || it == "FR" }) { "per-channel preamp is for FL and FR only" }
    }

    /** The total gain of [channel] ("FL", "FR"; "ALL" = a mono filter): what Music Assistant applies to that side (see the class comment). */
    fun totalGainDb(channel: String): Double = preamp + (perChannelPreamp[channel] ?: 0.0)

    fun toFilterJson(enabled: Boolean = true): JsonObject = buildJsonObject {
        put("enabled", enabled)
        put("preamp", preamp)
        put("per_channel_preamp", buildJsonObject { perChannelPreamp.toSortedMap().forEach { (k, v) -> put(k, v) } })
        put("type", "parametric_eq")
        put("bands", JsonArray(bands.map { it.toJson() }))
    }
}

/** App-side record that identifies our filter inside a player's chain: where it was and what it contained. */
data class OurFingerprint(val playerId: String, val filterIndex: Int, val hash: String)

/**
 * Where the app remembers which filter is its own. Besides the confirmed fingerprint ([get]/[put]) it keeps at most one PENDING
 * record per player: the fingerprint of a save that was sent but not yet confirmed by a read-back. The pending record must be
 * persisted (it has to survive a killed app) and written before the save leaves the phone.
 */
interface FingerprintStore {
    fun get(playerId: String): OurFingerprint?
    /** Stores [fp] as the confirmed fingerprint and adds its hash to [history]. */
    fun put(fp: OurFingerprint)
    fun remove(playerId: String)
    fun getPending(playerId: String): OurFingerprint?
    fun putPending(fp: OurFingerprint)
    fun clearPending(playerId: String)

    /**
     * The hashes of the filters of ours that were committed for [playerId], oldest first, at most [FingerprintHistory.MAX]; the
     * current fingerprint is always in it. Only used to recognise our filter in a config restored from an undo entry that did not
     * record its ownership (saved by v0.2.1 or earlier).
     */
    fun history(playerId: String): List<String>
}

/** The list behind [FingerprintStore.history]: unique hashes, newest last, the last [MAX] kept. Pure, so the phone's store can share it. */
object FingerprintHistory {
    const val MAX = 20
    fun append(history: List<String>, hash: String): List<String> = (history.filterNot { it == hash } + hash).takeLast(MAX)
    fun encode(history: List<String>): String = history.joinToString(",")
    fun decode(text: String?): List<String> = text?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
}

class InMemoryFingerprintStore : FingerprintStore {
    private val m = ConcurrentHashMap<String, OurFingerprint>()
    private val pending = ConcurrentHashMap<String, OurFingerprint>()
    private val hist = ConcurrentHashMap<String, List<String>>()
    override fun get(playerId: String) = m[playerId]
    override fun put(fp: OurFingerprint) { m[fp.playerId] = fp; hist.merge(fp.playerId, listOf(fp.hash)) { old, _ -> FingerprintHistory.append(old, fp.hash) } }
    override fun history(playerId: String): List<String> =
        m[playerId]?.let { FingerprintHistory.append(hist[playerId].orEmpty(), it.hash) } ?: hist[playerId].orEmpty()
    override fun remove(playerId: String) { m.remove(playerId) }
    override fun getPending(playerId: String) = pending[playerId]
    override fun putPending(fp: OurFingerprint) { pending[fp.playerId] = fp }
    override fun clearPending(playerId: String) { pending.remove(playerId) }
}

/** What [DspEditor.resolvePending] decided about an unconfirmed save. */
enum class PendingOutcome {
    /** The filter was on the speaker: the save had landed, the fingerprint is stored. */
    COMMITTED,
    /** The filter was not there: the save had not landed (or the filter was edited since), the record is dropped. */
    DROPPED,
}

/** Result of building a new config. Nothing has been sent or remembered yet; call [DspEditor.commit] after a verified save. */
data class DspEdit(
    /** The full config to send to config/players/dsp/save. */
    val updated: JsonObject,
    /** The full live config this edit was built from: keep it for undo. */
    val previous: JsonObject,
    val filterIndex: Int?,
    val fingerprint: OurFingerprint?,
    /** True when our filter did not exist and was inserted. */
    val inserted: Boolean,
    /** True when the config's global `enabled` was false and had to be switched on for our EQ to run. */
    val dspWasDisabled: Boolean,
    /** False when the edit changes nothing (for example "disable ours" with no filter of ours present). */
    val changed: Boolean,
    /** Ownership of the app's high-pass filter after this edit (keyed [DspEditor.hpKey]); null when the edit leaves none. */
    val hpFingerprint: OurFingerprint? = null,
    /** The ownership key of the app's high-pass when this edit removed that filter (its record goes with it on commit), else null. */
    val hpRemovedKey: String? = null,
    /** The other-EQ filters this edit switches off (positions in [updated]). Empty with [OtherEqMode.KEEP] and when none was on. */
    val switchedOff: List<SwitchedOffFilter> = emptyList(),
    /** Other-EQ filters that are on in [updated] (left running), described. */
    val keptOther: List<String> = emptyList(),
    /** True when the app took over a high-pass of the user's in place (no filter inserted); [hpFingerprint] is its ownership. */
    val adopted: Boolean = false,
    /** The other-EQ filters this edit deletes from [updated] (switched off by this app for the sweeps, still off). Empty when none. */
    val removed: List<SwitchedOffFilter> = emptyList(),
    /** The ownership of the app's level-match gain after this edit (key [DspEditor.gainKey]); null when the edit leaves it alone. */
    val gainFingerprint: OurFingerprint? = null,
    /** True when [hpFingerprint] is a high-pass that was already there and this edit does not set it ([DspEditor.withOurs]). */
    val hpLeftAsIs: Boolean = false,
)

/** What [DspEditor.withOtherEqBackOn] found. */
data class OtherEqBackOn(val edit: DspEdit, val reenabled: List<SwitchedOffFilter>, val notFound: List<SwitchedOffFilter>, val alreadyOn: List<SwitchedOffFilter>, val dspOff: Boolean)

/**
 * Edits only OUR parametric_eq filter inside a player's DSPConfig and leaves every other filter, gain and key as the
 * server returned it (the other filters are copied as the same parsed JSON objects, so they serialise identically).
 *
 * Numbers are hashed as numbers ([JsonCanon]), so the filter is found again when Music Assistant returns the same values in a
 * different text form. A save of our filter is first recorded as PENDING ([markPending]) and promoted by [commit] after a
 * read-back; whatever was left pending (read-back lost, app killed) is resolved against the next config read of that speaker,
 * before any lookup ([resolvePending], called by [locate]), so a save that did land is never mistaken for "no filter yet" and
 * answered with a second filter.
 *
 * Why: config/players/dsp/save replaces the WHOLE config (server 2.10.8 controllers/config/dsp.py:74-83), so a write that
 * carried only our filter would delete the speaker's protection high-pass, shelves and limiter.
 *
 * Identification (no marker field exists in MA's model): the app stores player_id -> (filter index, hash of our bands+preamp).
 * [locate] first checks the stored index, then searches every parametric_eq filter for the hash. If the user edited our
 * filter in the MA UI the hash no longer matches and it counts as absent; we then insert a new one (the edited one stays,
 * untouched, as the user's own).
 */
class DspEditor(private val store: FingerprintStore = InMemoryFingerprintStore()) {

    fun filters(config: JsonObject): List<JsonElement> = (config["filters"] as? JsonArray)?.toList() ?: emptyList()

    /**
     * Index of our filter in [config], or null if the chain has none that matches the stored fingerprint.
     * [config] must be a config just read from the speaker: an unconfirmed save is resolved against it first. Pass `resolve = false` when
     * [config] may be older than a save in flight (a config read before a capture, say): then nothing pending is settled or dropped.
     */
    fun locate(playerId: String, config: JsonObject, resolve: Boolean = true): Int? {
        if (resolve) resolvePending(playerId, config)
        val fp = store.get(playerId) ?: return null
        val fl = filters(config)
        fl.getOrNull(fp.filterIndex)?.let { if (isParametric(it) && hashMatches(it as JsonObject, fp.hash)) return fp.filterIndex }
        return fl.indexOfFirst { isParametric(it) && hashMatches(it as JsonObject, fp.hash) }.takeIf { it >= 0 }
    }

    /** True when a fingerprint of a filter of ours is stored for [playerId], found in the chain or not. */
    fun hasFingerprint(playerId: String): Boolean = store.get(playerId) != null

    /**
     * The ownership that is valid for [config] as it is: where our filter sits in it and its hash, or null when it has none of ours.
     * Read-only: nothing pending is settled (the caller has just done that, or [config] may be older than a save in flight).
     */
    fun ownedIn(playerId: String, config: JsonObject): OurFingerprint? {
        val idx = locate(playerId, config, resolve = false) ?: return null
        return OurFingerprint(playerId, idx, hashOf(filters(config)[idx] as JsonObject))
    }

    /**
     * After an undo restored [restored] (a config read back from the speaker that equals [snap]'s config): put the record of which
     * filter is ours back to what it was for that config, so the restored filter is found again. An earlier unconfirmed save is
     * void now and its pending record is cleared. Returns a line for the event log.
     *  - [snap] recorded its ownership: that fingerprint is restored, or removed when that config had no filter of ours;
     *  - [snap] is from v0.2.1 or earlier (nothing recorded): the filter of the restored config that is a parametric_eq whose hash
     *    this app has committed for this speaker (newest first, [FingerprintStore.history]) is adopted; none matching leaves the
     *    stored fingerprint as it is.
     */
    fun restoreOwnership(playerId: String, snap: DspSnapshot, restored: JsonObject): String {
        store.clearPending(playerId)
        store.clearPending(hpKey(playerId))
        // the app's high-pass: back to what that config had; a config without a record of it (v0.2.7 and earlier) had none
        val hpFp = if (snap.ownershipKnown) snap.hpFingerprint else null
        if (hpFp == null) store.remove(hpKey(playerId)) else store.put(hpFp)
        if (snap.ownershipKnown) {
            val fp = snap.fingerprint
            if (fp == null) { store.remove(playerId); return "the restored config has no fit of this app" }
            store.put(fp)
            return "this app's fit is filter ${fp.filterIndex + 1} of the restored config again"
        }
        val fl = filters(restored)
        for (h in store.history(playerId).asReversed()) {
            val i = fl.indexOfFirst { isParametric(it) && hashMatches(it as JsonObject, h) }
            if (i >= 0) {
                store.put(OurFingerprint(playerId, i, hashOf(fl[i] as JsonObject)))
                return "this app's fit was recognized as filter ${i + 1} of the restored config (older undo entry without a record of it)"
            }
        }
        return "an undo entry from an older version has no record of which filter is this app's: none of the restored config's filters is one this app wrote"
    }

    /**
     * Decide what an unconfirmed save did, from a config just read from the speaker: our filter is there -> the save landed,
     * store its fingerprint (with its real index); it is not -> drop the record. Null when nothing was pending.
     */
    fun resolvePending(playerId: String, live: JsonObject): PendingOutcome? {
        resolveHpPending(playerId, live)
        resolveGainPending(playerId, live)
        val p = store.getPending(playerId) ?: return null
        val idx = filters(live).indexOfFirst { isParametric(it) && hashMatches(it as JsonObject, p.hash) }
        // commit before clearing: a kill in between leaves both records, and the next resolve just commits again
        if (idx >= 0) store.put(OurFingerprint(playerId, idx, p.hash))
        store.clearPending(playerId)
        return if (idx >= 0) PendingOutcome.COMMITTED else PendingOutcome.DROPPED
    }

    private fun resolveHpPending(playerId: String, live: JsonObject) {
        val key = hpKey(playerId)
        val p = store.getPending(key) ?: return
        val idx = filters(live).indexOfFirst { isHighPass(it) && hpHashMatches(it as JsonObject, p.hash) }
        if (idx >= 0) store.put(OurFingerprint(key, idx, p.hash))
        // a pending "removed" record (empty hash) is settled by the filter being gone
        store.clearPending(key)
    }

    /**
     * Record, before the save is sent, what the save will store. Skipped when it stores nothing new (switching our filter off
     * keeps the same bands). Refuses while another save of ours is still unconfirmed.
     */
    fun markPending(edit: DspEdit) {
        edit.hpFingerprint?.let { hp ->
            if (store.get(hp.playerId)?.hash != hp.hash) {
                store.getPending(hp.playerId)?.let {
                    check(it.hash == hp.hash) { "An earlier save of this app's high-pass on ${hp.playerId.removeSuffix(HP_SUFFIX)} is not confirmed yet: read the speaker's DSP again first." }
                }
                store.putPending(hp)
            }
        }
        edit.gainFingerprint?.let { g -> if (store.get(g.playerId)?.hash != g.hash) store.putPending(g) }
        val fp = edit.fingerprint ?: return
        // the index is not part of the identity (the filter is found again by its hash): a move alone needs no pending record
        if (fp.hash == store.get(fp.playerId)?.hash) return
        store.getPending(fp.playerId)?.let {
            check(it == fp) { "An earlier save of this app's fit on ${fp.playerId} is not confirmed yet: read the speaker's DSP again first." }
        }
        store.putPending(fp)
    }

    /** Config with our filter inserted (just before the first safety_limiter, else last) or replaced in place. */
    fun withOurs(playerId: String, live: JsonObject, ours: OurEq): DspEdit {
        val fl = filters(live).toMutableList()
        val existing = locate(playerId, live)
        val newFilter = ours.toFilterJson(enabled = true)
        val index: Int
        val inserted: Boolean
        if (existing != null) {
            fl[existing] = newFilter; index = existing; inserted = false
        } else {
            // the correction filter goes before the app's level-match gain (when there is one), else before the first safety_limiter
            val limiter = tailIndex(playerId, fl)
            // our high-pass, when there is one, sits directly before the correction filter
            val hpAt = locateHp(playerId, live, resolve = false)
            index = if (hpAt != null) hpAt + 1 else if (limiter >= 0) limiter else fl.size
            fl.add(index, newFilter); inserted = true
        }
        val wasEnabled = (live["enabled"] as? JsonPrimitive)?.booleanOrNull ?: false
        val updated = JsonObject(live.toMutableMap().apply {
            put("filters", JsonArray(fl))
            put("enabled", JsonPrimitive(true))
        })
        val hpKept = ownedHpIn(playerId, JsonObject(live.toMutableMap().apply { put("filters", JsonArray(fl)) }))
        return DspEdit(updated, live, index, OurFingerprint(playerId, index, hashOf(newFilter)), inserted, !wasEnabled, true,
            hpFingerprint = hpKept, hpLeftAsIs = hpKept != null)
    }

    /**
     * Apply with the session's conditions in ONE write (one undo entry): the app's high-pass set to [hp] and the speaker's other EQ
     * set to [otherEq] exactly as [withSetup] does it, then this app's filter written as [withOurs] does it. Used when the applied state
     * ([app.roomeq.android.ma.DspEditor.hashOf] of the filter, high-pass, other EQ) differs from the curve the user picked in more than
     * the bands, so after the Apply the speaker is what the Apply sheet listed.
     */
    fun withOursAndSetup(playerId: String, live: JsonObject, ours: OurEq, hp: HighPass?, otherEq: OtherEqMode): DspEdit {
        val setup = withSetup(playerId, live, hp, switchOursOff = false, otherEq = otherEq, adoptIndex = null)
        val fl = filters(setup.updated).toMutableList()
        val existing = locateIn(playerId, fl)
        val newFilter = ours.toFilterJson(enabled = true)
        var hpIdx = setup.hpFingerprint?.filterIndex
        val index: Int
        if (existing != null) { fl[existing] = newFilter; index = existing } else {
            val limiter = tailIndex(playerId, fl)
            index = if (hpIdx != null) hpIdx + 1 else if (limiter >= 0) limiter else fl.size
            fl.add(index, newFilter)
            if (hpIdx != null && hpIdx >= index) hpIdx += 1
        }
        val wasEnabled = (live["enabled"] as? JsonPrimitive)?.booleanOrNull ?: false
        val updated = JsonObject(setup.updated.toMutableMap().apply { put("filters", JsonArray(fl)); put("enabled", JsonPrimitive(true)) })
        val hpFp = hpIdx?.let { OurFingerprint(hpKey(playerId), it, hpHashOf(fl[it] as JsonObject)) }
        return DspEdit(updated, live, index, OurFingerprint(playerId, index, hashOf(newFilter)), existing == null, !wasEnabled,
            changed = !JsonCanon.equivalent(updated, live, ignoreTopLevelKeys = emptySet()), hpFingerprint = hpFp, hpRemovedKey = setup.hpRemovedKey,
            switchedOff = setup.switchedOff, keptOther = setup.keptOther)
    }

    // ---------------------------------------------------------------- high-pass

    /** The key the ownership record of the app's high-pass is stored under (the same stores as the EQ's, another key). */
    fun hpKey(playerId: String) = playerId + HP_SUFFIX

    /** Index of the app's high-pass filter in [config], or null: found by the stored index, else by the hash of its values. */
    fun locateHp(playerId: String, config: JsonObject, resolve: Boolean = true): Int? {
        if (resolve) resolvePending(playerId, config)
        return locateHpIn(playerId, filters(config))
    }

    private fun locateHpIn(playerId: String, fl: List<JsonElement>): Int? {
        val fp = store.get(hpKey(playerId)) ?: return null
        fl.getOrNull(fp.filterIndex)?.let { if (isHighPass(it) && hpHashMatches(it as JsonObject, fp.hash)) return fp.filterIndex }
        return fl.indexOfFirst { isHighPass(it) && hpHashMatches(it as JsonObject, fp.hash) }.takeIf { it >= 0 }
    }

    /** The high-pass of this app that is in [config] (what it holds now), or null. Read-only. */
    fun ourHighPass(playerId: String, config: JsonObject): HighPass? =
        locateHp(playerId, config, resolve = false)?.let { HighPass.fromFilterJson(filters(config)[it]) }

    /** Is the app's high-pass in [config] switched on (its own flag; the config's `enabled` is separate)? Null when there is none. */
    fun ourHighPassEnabled(playerId: String, config: JsonObject): Boolean? =
        locateHp(playerId, config, resolve = false)?.let { (filters(config)[it] as JsonObject)["enabled"].let { e -> (e as? JsonPrimitive)?.booleanOrNull != false } }

    /** Where the app's high-pass is in [config] and what it holds, or null when it has none there. Read-only (see [ownedIn]). */
    fun ownedHpIn(playerId: String, config: JsonObject): OurFingerprint? {
        val idx = locateHp(playerId, config, resolve = false) ?: return null
        return OurFingerprint(hpKey(playerId), idx, hpHashOf(filters(config)[idx] as JsonObject))
    }

    /**
     * The config for a measurement: the app's high-pass [hp] written (inserted directly before our correction filter, else before the first
     * safety_limiter, else last; replaced in place when it is there; removed when [hp] is null) and, with [switchOursOff], our 10-band
     * filter switched off. Every other filter and key stays as the server returned it; our correction filter is NEVER changed otherwise
     * (its JSON stays the same object). Writing a high-pass switches the config's global DSP on (it is needed for the filter to run):
     * [DspEdit.dspWasDisabled] says it was off, and what else that switches on is for the caller to show ([chainAfter]).
     */
    fun withHighPass(playerId: String, live: JsonObject, hp: HighPass?, switchOursOff: Boolean = false): DspEdit =
        withSetup(playerId, live, hp, switchOursOff, OtherEqMode.KEEP, null)

    /**
     * [withHighPass] plus the speaker's other EQ and the adoption of a high-pass of the user's, all in the same config (one write):
     *  - [otherEq] OFF: every ENABLED other-EQ filter ([OtherEq.EQ_TYPES], not the app's two) gets enabled=false, nothing else about it changes, nothing is
     *    deleted or moved; a filter that was off stays untouched and is not listed. The global `enabled` flag is NOT touched for this (only a written high-pass
     *    switches it on). KEEP: other EQ is not touched.
     *  - [adoptIndex] (from [adoptableHighPass]) with [hp] equal to that filter's slope and cutoff: that filter becomes the app's high-pass in place (no second
     *    one is inserted; ownership is recorded under the high-pass key on [commit]). With another [hp] (the prefill was edited) nothing is adopted: a new
     *    high-pass is inserted and the user's one is other EQ.
     */
    fun withSetup(playerId: String, live: JsonObject, hp: HighPass?, switchOursOff: Boolean, otherEq: OtherEqMode, adoptIndex: Int?): DspEdit {
        resolvePending(playerId, live)
        val fl = filters(live).toMutableList()
        var changed = false
        var hpRemoved = false
        var adopted = false
        var hpIdx: Int? = null
        val existing = locateHpIn(playerId, fl)
        if (hp != null) {
            val newF = hp.toFilterJson(enabled = true)
            if (existing != null) {
                hpIdx = existing
                if (!JsonCanon.equivalent(fl[existing] as JsonObject, newF, ignoreTopLevelKeys = emptySet())) { fl[existing] = newF; changed = true }
            } else if (adoptIndex != null && adoptableHighPass(playerId, live, resolve = false).let { it != null && it.first == adoptIndex && it.second == hp }) {
                adopted = true; hpIdx = adoptIndex
                // the user's filter becomes ours as it is; only a filter whose content is not the plain high-pass is normalised to it
                if (!JsonCanon.equivalent(fl[adoptIndex] as JsonObject, newF, ignoreTopLevelKeys = emptySet())) { fl[adoptIndex] = newF; changed = true }
            } else {
                val oursAt = locateIn(playerId, fl)
                val limiter = tailIndex(playerId, fl)
                val at = if (oursAt != null) oursAt else if (limiter >= 0) limiter else fl.size
                fl.add(at, newF); changed = true; hpIdx = at
            }
        } else if (existing != null) {
            fl.removeAt(existing); changed = true; hpRemoved = true
        }
        val wasEnabled = (live["enabled"] as? JsonPrimitive)?.booleanOrNull ?: false
        val forceOn = hp != null && !wasEnabled
        if (forceOn) changed = true
        var oursIdx = locateIn(playerId, fl)
        if (switchOursOff && oursIdx != null) {
            val o = fl[oursIdx] as JsonObject
            if ((o["enabled"] as? JsonPrimitive)?.booleanOrNull != false) { fl[oursIdx] = JsonObject(o.toMutableMap().apply { put("enabled", JsonPrimitive(false)) }); changed = true }
        }
        // other EQ: judged on the final list, with the app's two filters (where they ended up) left out
        val switched = ArrayList<SwitchedOffFilter>()
        val kept = ArrayList<String>()
        fl.forEachIndexed { i, e ->
            val o = e as? JsonObject ?: return@forEachIndexed
            if (!OtherEq.isOtherEqType(OtherEq.typeOf(o)) || i == oursIdx || i == hpIdx || !OtherEq.isEnabled(o)) return@forEachIndexed
            if (otherEq == OtherEqMode.OFF) {
                switched += SwitchedOffFilter(i, OtherEq.typeOf(o)!!, OtherEq.hashOf(o), describeFilter(o, mine = false))
                fl[i] = OtherEq.withEnabled(o, false); changed = true
            } else kept += describeFilter(o, mine = false)
        }
        val updated = if (!changed) live else JsonObject(live.toMutableMap().apply {
            put("filters", JsonArray(fl)); if (hp != null) put("enabled", JsonPrimitive(true))
        })
        val hpFp = hpIdx?.let { OurFingerprint(hpKey(playerId), it, hpHashOf(fl[it] as JsonObject)) }
        oursIdx = locateIn(playerId, fl)
        val oursFp = oursIdx?.let { OurFingerprint(playerId, it, hashOf(fl[it] as JsonObject)) } ?: store.get(playerId)
        return DspEdit(updated, live, oursIdx, oursFp, false, forceOn, changed, hpFp, if (hpRemoved) hpKey(playerId) else null, switched, kept, adopted)
    }

    // ---------------------------------------------------------------- other EQ

    /** Every other-EQ filter of [config] (on or off), in chain order: not the app's correction filter, not the app's high-pass. Read-only. */
    fun otherEqFilters(playerId: String, config: JsonObject): List<OtherEqFilter> {
        val fl = filters(config)
        val oursAt = locateIn(playerId, fl); val hpAt = locateHpIn(playerId, fl)
        return fl.mapIndexedNotNull { i, e ->
            val o = e as? JsonObject ?: return@mapIndexedNotNull null
            val t = OtherEq.typeOf(o)
            if (!OtherEq.isOtherEqType(t) || i == oursAt || i == hpAt) null
            else OtherEqFilter(i, t!!, OtherEq.hashOf(o), OtherEq.isEnabled(o), describeFilter(o, mine = false))
        }
    }

    /** All ENABLED high-pass filters (high_low_pass, mode high_pass) of the chain that are not the app's. */
    fun userHighPasses(playerId: String, config: JsonObject, resolve: Boolean = true): List<UserHighPass> {
        if (resolve) resolvePending(playerId, config)
        val fl = filters(config)
        val hpAt = locateHpIn(playerId, fl)
        return fl.mapIndexedNotNull { i, e ->
            val o = e as? JsonObject ?: return@mapIndexedNotNull null
            if (i == hpAt || !isHighPass(o) || !OtherEq.isEnabled(o)) null else UserHighPass(i, HighPass.fromFilterJson(o), describeFilter(o, mine = false))
        }
    }

    /**
     * The high-pass of the user's that the app could take over: the chain has exactly one enabled high-pass that is not the app's, no high-pass of the
     * app is in the chain already, and the app can represent its slope (12/24) and cutoff (20-20000 Hz). Null otherwise (none, several, or one that is odd).
     */
    fun adoptableHighPass(playerId: String, config: JsonObject, resolve: Boolean = true): Pair<Int, HighPass>? {
        if (resolve) resolvePending(playerId, config)
        if (locateHpIn(playerId, filters(config)) != null) return null
        val one = userHighPasses(playerId, config, resolve = false).singleOrNull() ?: return null
        return one.highPass?.let { one.index to it }
    }

    /**
     * The config with the chosen filters of [wanted] switched back on (enabled=true, nothing else touched). A filter is found by type + hash of its whole
     * JSON ignoring `enabled`: at its stored position first, else anywhere in the chain; never one of the app's two. Nothing is guessed: what is not found is
     * in [OtherEqBackOn.notFound].
     */
    fun withOtherEqBackOn(playerId: String, live: JsonObject, wanted: List<SwitchedOffFilter>): OtherEqBackOn {
        resolvePending(playerId, live)
        val fl = filters(live).toMutableList()
        val oursAt = locateIn(playerId, fl); val hpAt = locateHpIn(playerId, fl)
        val used = HashSet<Int>()
        val on = ArrayList<SwitchedOffFilter>(); val already = ArrayList<SwitchedOffFilter>(); val missing = ArrayList<SwitchedOffFilter>()
        fun matches(i: Int, w: SwitchedOffFilter): Boolean {
            val o = fl.getOrNull(i) as? JsonObject ?: return false
            return i != oursAt && i != hpAt && i !in used && OtherEq.typeOf(o) == w.type && OtherEq.hashOf(o) == w.hash
        }
        for (w in wanted) {
            val i = if (matches(w.index, w)) w.index else fl.indices.firstOrNull { matches(it, w) }
            if (i == null) { missing += w; continue }
            used += i
            val o = fl[i] as JsonObject
            if (OtherEq.isEnabled(o)) already += w else { fl[i] = OtherEq.withEnabled(o, true); on += w }
        }
        val changed = on.isNotEmpty()
        val updated = if (!changed) live else JsonObject(live.toMutableMap().apply { put("filters", JsonArray(fl)) })
        val edit = DspEdit(updated, live, null, null, false, false, changed)
        return OtherEqBackOn(edit, on, missing, already, (live["enabled"] as? JsonPrimitive)?.booleanOrNull != true)
    }

    /**
     * [live] without the filters of [wanted] that this app switched off for the sweeps: each is found like [withOtherEqBackOn] finds it (type + hash
     * of the whole filter ignoring `enabled`, stored position first), and is deleted ONLY while it is still switched off here. One that is on
     * (the user switched it back on), changed, or gone is left alone and not listed. Never the app's two filters. Nothing is written.
     * Returns the config and the filters that were removed (positions are the old ones).
     */
    fun withoutFilters(playerId: String, live: JsonObject, wanted: List<SwitchedOffFilter>): Pair<JsonObject, List<SwitchedOffFilter>> {
        if (wanted.isEmpty()) return live to emptyList()
        resolvePending(playerId, live)
        val fl = filters(live)
        val oursAt = locateIn(playerId, fl); val hpAt = locateHpIn(playerId, fl)
        val used = HashSet<Int>(); val gone = ArrayList<SwitchedOffFilter>()
        fun matches(i: Int, w: SwitchedOffFilter): Boolean {
            val o = fl.getOrNull(i) as? JsonObject ?: return false
            return i != oursAt && i != hpAt && i !in used && !OtherEq.isEnabled(o) && OtherEq.typeOf(o) == w.type && OtherEq.hashOf(o) == w.hash
        }
        for (w in wanted) {
            val i = if (matches(w.index, w)) w.index else fl.indices.firstOrNull { matches(it, w) } ?: continue
            used += i; gone += w
        }
        if (used.isEmpty()) return live to emptyList()
        val kept = fl.filterIndexed { i, _ -> i !in used }
        return JsonObject(live.toMutableMap().apply { put("filters", JsonArray(kept)) }) to gone
    }

    /** Our 10-band filter's index in [fl] by the stored fingerprint (index, then hash), without settling anything pending. */
    private fun locateIn(playerId: String, fl: List<JsonElement>): Int? {
        val fp = store.get(playerId) ?: return null
        fl.getOrNull(fp.filterIndex)?.let { if (isParametric(it) && hashMatches(it as JsonObject, fp.hash)) return fp.filterIndex }
        return fl.indexOfFirst { isParametric(it) && hashMatches(it as JsonObject, fp.hash) }.takeIf { it >= 0 }
    }

    /**
     * The filters of [config] that will run, in order, as lines: "high-pass 12 dB/oct Butterworth at 60 Hz (this app)". Empty when DSP is off.
     * For a planned write pass [DspEdit.filterIndex] as [eqIndex]: the filter it writes is not in the stored record yet.
     */
    fun chainAfter(playerId: String, config: JsonObject, hpIndex: Int? = null, markOtherEq: Boolean = false, eqIndex: Int? = null): List<String> {
        if ((config["enabled"] as? JsonPrimitive)?.booleanOrNull != true) return emptyList()
        val hpAt = hpIndex ?: locateHp(playerId, config, resolve = false)
        val eqAt = eqIndex ?: locate(playerId, config, resolve = false)
        val known = committedHashes(playerId)
        return filters(config).mapIndexedNotNull { i, e ->
            val o = e as? JsonObject ?: return@mapIndexedNotNull null
            if ((o["enabled"] as? JsonPrimitive)?.booleanOrNull == false) return@mapIndexedNotNull null
            val mine = i == hpAt || i == eqAt
            when {
                !mine && matchesAny(o, known) -> describeFilter(o, mine = false) + FROM_EARLIER
                markOtherEq && !mine && OtherEq.isOtherEqType(OtherEq.typeOf(o)) -> describeFilter(o, mine = false) + " (other EQ, kept)"
                else -> describeFilter(o, mine = mine)
            }
        }
    }

    /** One filter in words (type and its main values), "(this app)" when it is one of the app's two. */
    fun describeFilter(o: JsonObject, mine: Boolean): String {
        val type = o["type"].str() ?: "unknown filter"
        val what = when (type) {
            "high_low_pass" -> HighPass.fromFilterJson(o)?.let { "high-pass ${it.text()}" } ?: "high/low-pass (${o["mode"].str()}, ${o["frequency"].str()} Hz, ${o["slope"].str()} dB/oct)"
            "parametric_eq" -> "parametric EQ with ${(o["bands"] as? JsonArray)?.count { ((it as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull != false } ?: 0} bands"
            "safety_limiter" -> "safety limiter"
            else -> type.replace('_', ' ')
        }
        return what + if (mine) " (this app)" else ""
    }

    /**
     * The enabled filters that start running because [edit] switches a DSP on that was off, other than the ones the edit itself writes.
     * Which those are is taken from the edit: at plan time they are not in the stored record yet. A filter of this app that the edit only
     * leaves where it is (the high-pass of an earlier set-up, an earlier fit) starts too, so it is listed, as this app's ([FROM_EARLIER]).
     */
    fun othersSwitchedOn(playerId: String, edit: DspEdit): List<String> {
        if (!edit.dspWasDisabled) return emptyList()
        val fl = filters(edit.updated)
        val eqAt = edit.filterIndex ?: locateIn(playerId, fl)
        // an edit that removed the app's high-pass has none: an equal one still in the list is not this app's
        val hpAt = edit.hpFingerprint?.filterIndex ?: if (edit.hpRemovedKey == null) locateHpIn(playerId, fl) else null
        val known = committedHashes(playerId)
        return fl.mapIndexedNotNull { i, e ->
            val o = e as? JsonObject ?: return@mapIndexedNotNull null
            if (i == eqAt || (i == hpAt && !edit.hpLeftAsIs) || (o["enabled"] as? JsonPrimitive)?.booleanOrNull == false) return@mapIndexedNotNull null
            describeFilter(o, mine = false) + if (i == hpAt || matchesAny(o, known)) FROM_EARLIER else ""
        }
    }

    /**
     * "Raw measurement" config: our filter switched off (enabled=false, bands kept), every other filter untouched.
     * Never flips the global `enabled` flag: bypassing the whole DSP would also drop the speaker's protection high-pass.
     * Absent filter or already disabled -> changed=false.
     */
    fun withoutOurs(playerId: String, live: JsonObject): DspEdit {
        val idx = locate(playerId, live)
        val fp = store.get(playerId)
        if (idx == null) return DspEdit(live, live, null, fp, false, false, false)
        val ours = filters(live)[idx] as JsonObject
        if ((ours["enabled"] as? JsonPrimitive)?.booleanOrNull == false) return DspEdit(live, live, idx, fp, false, false, false)
        val fl = filters(live).toMutableList()
        fl[idx] = JsonObject(ours.toMutableMap().apply { put("enabled", JsonPrimitive(false)) })
        val updated = JsonObject(live.toMutableMap().apply { put("filters", JsonArray(fl)) })
        return DspEdit(updated, live, idx, fp, false, false, true)
    }

    /** Remember where our filter is, after the save has been read back successfully (also settles its pending record). */
    fun commit(edit: DspEdit) {
        edit.fingerprint?.let { store.put(it); store.clearPending(it.playerId) }
        edit.hpFingerprint?.let { store.put(it); store.clearPending(it.playerId) }
        edit.hpRemovedKey?.let { store.remove(it); store.clearPending(it) }
        edit.gainFingerprint?.let { store.put(it); store.clearPending(it.playerId) }
    }

    fun forget(playerId: String) {
        store.remove(playerId); store.clearPending(playerId); store.remove(hpKey(playerId)); store.clearPending(hpKey(playerId))
        store.remove(gainKey(playerId)); store.clearPending(gainKey(playerId))
    }

    /**
     * Full chain for a preset "<Speaker> - req - <Curve>": the live config with our filter present and enabled and DSP on.
     * apply_preset copies the whole config and forces DSP enabled (dsp.py:85-98), so the speaker's other filters must be in it.
     * The app's level-match gain is always in it, SWITCHED OFF, at [gainDb] (0 dB by default, or the matched value the preset already
     * stores), directly before the safety limiter (see [LevelGain]); a gain filter of ours found elsewhere in [live] is moved there.
     * Returns null when no filter of ours is in the chain.
     */
    fun presetConfig(playerId: String, live: JsonObject, gainDb: Double = 0.0): JsonObject? {
        val idx = locate(playerId, live) ?: return null
        val fl = filters(live).toMutableList()
        val f = fl[idx] as JsonObject
        fl[idx] = JsonObject(f.toMutableMap().apply { put("enabled", JsonPrimitive(true)) })
        return withGainOff(playerId, JsonObject(live.toMutableMap().apply {
            put("filters", JsonArray(fl)); put("enabled", JsonPrimitive(true)); put("preset_id", kotlinx.serialization.json.JsonNull)
        }), gainDb)
    }

    /**
     * The config of the preset "<Speaker> - req - Uncorrected": the live chain WITHOUT the app's correction filter (the speaker's other
     * filters and the app's high-pass stay as they are), the level-match gain switched off at [gainDb] before the limiter, DSP on.
     */
    fun uncorrectedConfig(playerId: String, live: JsonObject, gainDb: Double = 0.0, corrections: Set<String> = emptySet()): JsonObject {
        val idx = locate(playerId, live)
        // the located filter, and every parametric EQ that is a correction of the set or one this app committed for the speaker: the record of
        // which filter is ours points at ONE curve, while the live chain can hold another curve of the set (switched in by a comparison or by
        // Music Assistant). Keeping that one made Uncorrected a copy of the curve.
        val known = committedHashes(playerId)
        val fl = filters(live).filterIndexed { i, e -> i != idx && !isCorrection(e, corrections, known) }
        return withGainOff(playerId, JsonObject(live.toMutableMap().apply {
            put("filters", JsonArray(fl)); put("enabled", JsonPrimitive(true)); put("preset_id", kotlinx.serialization.json.JsonNull)
        }), gainDb)
    }

    /**
     * Uncorrected made from a curve preset of the set ([preset], a config this app saved: its level-match gain is the gain filter in the slot):
     * every correction filter ([corrections], or one this app committed for [playerId]) and the slot's gain left out, a switched-off gain at
     * [gainDb] put back in the slot, DSP on. Used when the live chain is that curve preset.
     */
    fun uncorrectedFromPreset(playerId: String, preset: JsonObject, corrections: Set<String>, gainDb: Double = 0.0): JsonObject {
        val known = committedHashes(playerId)
        val all = filters(preset)
        val slotGain = LevelGain.indexIn(all)
        val fl = all.filterIndexed { i, e -> i != slotGain && !isCorrection(e, corrections, known) }
        val cfg = JsonObject(preset.toMutableMap().apply {
            put("filters", JsonArray(fl)); put("enabled", JsonPrimitive(true)); put("preset_id", kotlinx.serialization.json.JsonNull)
        })
        return LevelGain.place(cfg, enabled = false, gainDb = gainDb, replaceSlot = false).first
    }

    /** Every hash of this app's correction filter committed for [playerId] (newest last), the current one included. */
    fun committedHashes(playerId: String): List<String> = store.history(playerId)

    private fun isCorrection(e: JsonElement, corrections: Set<String>, known: Collection<String>): Boolean {
        val f = e as? JsonObject ?: return false
        if (!isParametric(f)) return false
        return hashOf(f) in corrections || matchesAny(f, known)
    }

    /** [config] with the app's gain filter (the one this app recorded, else the one in the slot) removed and a switched-off one at [gainDb] put in the slot. */
    private fun withGainOff(playerId: String, config: JsonObject, gainDb: Double): JsonObject {
        val at = locateGainIn(playerId, filters(config))
        val rest = if (at == null) config else JsonObject(config.toMutableMap().apply { put("filters", JsonArray(filters(config).filterIndexed { i, _ -> i != at })) })
        // a gain filter that is not the app's (a user's own, in the slot or anywhere) stays untouched: ours is inserted next to the limiter
        return LevelGain.place(rest, enabled = false, gainDb = gainDb, replaceSlot = false).first
    }

    // ---------------------------------------------------------------- level-match gain

    /** The key the ownership record of the app's level-match gain is stored under (the same stores as the EQ's, another key). */
    fun gainKey(playerId: String) = playerId + GAIN_SUFFIX

    /** Where the filter placed in the chain after the correction EQ goes: the app's gain when recorded, else the first safety_limiter, else the end. */
    private fun tailIndex(playerId: String, fl: List<JsonElement>): Int =
        locateGainIn(playerId, fl) ?: fl.indexOfFirst { (it as? JsonObject)?.get("type")?.str() == "safety_limiter" }.takeIf { it >= 0 } ?: fl.size

    /** The values (as [gainHashOf] hashes) the app's gain may hold now: every one it committed for this speaker, plus the one of an unconfirmed save. */
    private fun gainCandidates(playerId: String): Set<String> =
        (store.history(gainKey(playerId)) + listOfNotNull(store.getPending(gainKey(playerId))?.hash)).toSet()

    /**
     * Index of the app's level-match gain in [fl], or null. THE RULE (a gain filter has nothing but `enabled` and `gain`, so no content hash can
     * tell it from a user's own gain filter, and its value changes all the time): a filter is the app's only if ALL of these hold:
     *  1. its type is `gain`;
     *  2. its value (not its `enabled` flag) is one the app wrote for this speaker: the hash [gainHashOf] of it is in the persisted record under
     *     [gainKey] (the committed one and its history, [FingerprintStore.history], and the one of an unconfirmed save, [FingerprintStore.getPending],
     *     which is written before the save is sent) - so it is found again after the value changed and after the app was restarted or killed;
     *  3. it sits at the recorded index, or else directly before the first safety_limiter (at the end when there is none): the app's slot.
     * Any other gain filter (another place, another value) is the user's own and is never read, changed or removed. The stored index wins over the slot.
     * What the rule cannot tell apart: a user's gain filter of the very same value standing in the very same slot as the app's.
     */
    fun locateGain(playerId: String, config: JsonObject, resolve: Boolean = true): Int? {
        if (resolve) resolveGainPending(playerId, config)
        return locateGainIn(playerId, filters(config))
    }

    private fun locateGainIn(playerId: String, fl: List<JsonElement>): Int? {
        val ok = gainCandidates(playerId)
        if (ok.isEmpty()) return null
        fun mine(i: Int) = fl.getOrNull(i)?.let { LevelGain.isGain(it) && gainHashOf(it as JsonObject) in ok } == true
        store.get(gainKey(playerId))?.filterIndex?.let { if (mine(it)) return it }
        return (LevelGain.slot(fl) - 1).takeIf { it >= 0 && mine(it) }
    }

    /** An unconfirmed save of the gain was either applied (its value is in the chain: commit it) or not (drop the record). */
    private fun resolveGainPending(playerId: String, live: JsonObject) {
        val key = gainKey(playerId)
        val p = store.getPending(key) ?: return
        val fl = filters(live)
        fun at(i: Int) = fl.getOrNull(i)?.let { LevelGain.isGain(it) && gainHashOf(it as JsonObject) == p.hash } == true
        val idx = if (at(p.filterIndex)) p.filterIndex else (LevelGain.slot(fl) - 1).takeIf { it >= 0 && at(it) }
        // commit before clearing: a kill in between leaves both records, and the next resolve just commits again
        if (idx != null) store.put(OurFingerprint(key, idx, p.hash))
        store.clearPending(key)
    }

    /** The app's level-match gain in [config] (position, switched on, value), or null. Read-only: nothing pending is settled. */
    fun levelGainIn(playerId: String, config: JsonObject): LevelGainState? =
        locateGain(playerId, config, resolve = false)?.let { LevelGain.stateOf(it, filters(config)[it] as JsonObject) }

    /**
     * [live] with ONLY the app's level-match gain set to ([enabled], [gainDb]): found by [locateGain], else inserted directly before the limiter.
     * Every other filter and key is the same JSON as before. Nothing is sent or remembered; [markPending] / [commit] do that around the save.
     */
    fun withLevelGain(playerId: String, live: JsonObject, enabled: Boolean, gainDb: Double): DspEdit {
        LevelGain.checked(gainDb)
        resolveGainPending(playerId, live)
        val existing = locateGainIn(playerId, filters(live))
        val (updated, idx) = LevelGain.place(live, enabled, gainDb, at = existing, replaceSlot = false)
        return gainEdit(playerId, live, updated, idx, inserted = existing == null)
    }

    /**
     * [presetConfig] (the stored config of a preset of the set; its gain filter in the slot is taken to be the app's) as the live config for a comparison: its gain filter (the one in the slot,
     * inserted when the preset has none) set to [gainOn] with the value the preset stores; DSP on; everything else exactly as stored.
     */
    fun withPresetGain(playerId: String, live: JsonObject, presetConfig: JsonObject, gainOn: Boolean): DspEdit {
        resolveGainPending(playerId, live)
        val value = LevelGain.clampDb(LevelGain.stateIn(presetConfig)?.gainDb ?: 0.0)
        val hadSlot = LevelGain.indexIn(filters(presetConfig)) != null
        val (placed, idx) = LevelGain.place(presetConfig, gainOn, value)
        val updated = JsonObject(placed.toMutableMap().apply { put("enabled", JsonPrimitive(true)); put("preset_id", kotlinx.serialization.json.JsonNull) })
        return gainEdit(playerId, live, updated, idx, inserted = !hadSlot)
    }

    private fun gainEdit(playerId: String, live: JsonObject, updated: JsonObject, idx: Int, inserted: Boolean): DspEdit {
        val fp = OurFingerprint(gainKey(playerId), idx, gainHashOf(filters(updated)[idx] as JsonObject))
        val wasEnabled = (live["enabled"] as? JsonPrimitive)?.booleanOrNull ?: false
        return DspEdit(updated, live, null, null, inserted, !wasEnabled && (updated["enabled"] as? JsonPrimitive)?.booleanOrNull == true,
            changed = !JsonCanon.equivalent(updated, live, ignoreTopLevelKeys = emptySet()), gainFingerprint = fp)
    }

    /**
     * After a config was restored as it was (end of a comparison): record where the app's gain is in [config] now, or forget the current record
     * when it has none. The value history stays, so a gain left behind by a crash is still recognised.
     */
    fun settleGainOwnership(playerId: String, config: JsonObject) {
        store.clearPending(gainKey(playerId))
        val idx = locateGainIn(playerId, filters(config))
        if (idx == null) store.remove(gainKey(playerId)) else store.put(OurFingerprint(gainKey(playerId), idx, gainHashOf(filters(config)[idx] as JsonObject)))
    }

    companion object {
        /** The Music Assistant preset name: "<speaker> - req - <curve>" (the "req" marks a preset this app made). */
        fun presetName(speaker: String, curve: String) = "$speaker - req - $curve"

        private fun JsonElement?.str() = (this as? JsonPrimitive)?.contentOrNull
        private fun isParametric(e: JsonElement) = (e as? JsonObject)?.get("type")?.str() == "parametric_eq"
        private fun isHighPass(e: JsonElement) = (e as? JsonObject)?.let { it["type"].str() == "high_low_pass" && it["mode"].str() == "high_pass" } == true

        const val HP_SUFFIX = "#highpass"
        const val GAIN_SUFFIX = "#levelgain"

        /** Appended to a filter of this app that a write leaves as it is (not the one it writes). */
        const val FROM_EARLIER = " (this app, from earlier)"

        /**
         * SHA-256 over the VALUE of a level-match gain (type + canonical gain; `enabled` is not part of it). The identity of the filter is this
         * hash together with its place and the persisted record; see [locateGain].
         */
        fun gainHashOf(filter: JsonObject): String =
            sha256("levelgain;gain=${JsonCanon.formatNumber((filter["gain"] as? JsonPrimitive)?.doubleOrNull ?: 0.0)};")

        /** SHA-256 over the high-pass's mode, cutoff and slope (numbers canonical, like [hashOf]); `enabled` is not part of it. */
        fun hpHashOf(filter: JsonObject): String {
            fun num(e: JsonElement?): String = JsonCanon.formatNumber((e as? JsonPrimitive)?.doubleOrNull ?: 0.0)
            return sha256("highpass;mode=${filter["mode"].str()};f=${num(filter["frequency"])};slope=${num(filter["slope"])};")
        }
        private fun hpHashMatches(filter: JsonObject, hash: String) = hpHashOf(filter) == hash

        private fun hashMatches(filter: JsonObject, hash: String) = hashOf(filter) == hash || inOrderHashOf(filter) == hash || legacyHashOf(filter) == hash

        /** True when [filter] is a parametric EQ whose hash (current, in-order or v0.2.0 form) is one of [hashes]. */
        fun matchesAny(filter: JsonObject, hashes: Collection<String>): Boolean =
            hashes.isNotEmpty() && isParametric(filter) && hashes.any { hashMatches(filter, it) }

        /**
         * SHA-256 over preamp + band values in order. The `enabled` flag of the filter itself is not part of it. Every number
         * goes through [JsonCanon.formatNumber], so "1.0E-4", "0.0001" and "0.00010000000000000000" hash alike.
         */
        fun hashOf(filter: JsonObject): String = sha256(bandText(filter, sorted = true) { JsonCanon.formatNumber(it) })

        /** The v0.2.7 hash (canonical numbers, bands in stored order): accepted by [locate] so a chain an older build wrote in fitter order is still ours. */
        fun inOrderHashOf(filter: JsonObject): String = sha256(bandText(filter) { JsonCanon.formatNumber(it) })

        /** The v0.2.0 hash (numbers through Double.toString): still accepted by [locate] so an existing fingerprint is not orphaned. */
        fun legacyHashOf(filter: JsonObject): String = sha256(bandText(filter) { it.toString() })

        private fun bandText(filter: JsonObject, sorted: Boolean = false, fmt: (Double) -> String): String {
            fun num(e: JsonElement?): String = fmt((e as? JsonPrimitive)?.doubleOrNull ?: 0.0)
            val sb = StringBuilder()
            sb.append("preamp=").append(num(filter["preamp"])).append(';')
            // the per-side preamps of a stereo filter. Only written when one is not 0, so the text (and the hash) of every mono or
            // Combined filter is exactly what older versions stored: their fingerprints keep matching.
            val pcp = (filter["per_channel_preamp"] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.doubleOrNull?.let { k to it } }
                ?.filter { it.second != 0.0 }?.sortedBy { it.first }.orEmpty()
            if (pcp.isNotEmpty()) sb.append("pcp=").append(pcp.joinToString(",") { "${it.first}:${num(JsonPrimitive(it.second))}" }).append(';')
            // the channel only breaks ties (bands of a mono filter are all ALL), so the order of mono bands is unchanged
            val bandList = (filter["bands"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                ?.let { l -> if (sorted) l.sortedWith(compareBy<JsonObject>({ (it["frequency"] as? JsonPrimitive)?.doubleOrNull ?: 0.0 }, { (it["gain"] as? JsonPrimitive)?.doubleOrNull ?: 0.0 }, { (it["q"] as? JsonPrimitive)?.doubleOrNull ?: 0.0 }, { it["type"].str() ?: "" }, { it["channel"].str() ?: "" })) else l }
            bandList?.forEach { o ->
                sb.append(num(o["frequency"])).append(',').append(num(o["q"])).append(',').append(num(o["gain"])).append(',')
                    .append(o["type"].str()).append(',').append((o["enabled"] as? JsonPrimitive)?.booleanOrNull).append(',')
                    .append(o["channel"].str()).append(';')
            }
            return sb.toString()
        }

        private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
