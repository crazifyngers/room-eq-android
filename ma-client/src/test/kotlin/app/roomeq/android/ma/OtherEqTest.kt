package app.roomeq.android.ma

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * v0.2.8 "Other EQ on this speaker": Switch off / Keep, high-pass adoption and re-enable. The JSON is the shape Music Assistant 2.10.15 returns
 * (music_assistant_models 1.1.205 dsp.py): DSPConfig {enabled, filters, input_gain, output_gain, preset_id}; every filter {enabled, type, ...}.
 */
class OtherEqTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private val store = InMemoryFingerprintStore()
    private val snapshots = InMemorySnapshotStore()
    private val pid = "up4e"
    private val eqA = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")))
    private val hp24 = HighPass(24, 40.0)

    private val userPeq = """{"enabled":true,"preamp":-1.5,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":100.0,"q":1.0,"gain":2.0,"type":"peak","enabled":true,"channel":"ALL"},{"frequency":3000.0,"q":0.7,"gain":-1.5,"type":"high_shelf","enabled":true,"channel":"ALL"}]}"""
    private val tone = """{"enabled":true,"type":"tone_control","bass_level":2.0,"mid_level":0.0,"treble_level":-1.0}"""
    private val userLowPass = """{"enabled":true,"type":"high_low_pass","mode":"low_pass","frequency":16000.0,"slope":12}"""
    private val userHpOff = """{"enabled":false,"type":"high_low_pass","mode":"high_pass","frequency":30.0,"slope":24}"""
    private val conv = """{"enabled":true,"type":"convolution","ir_id":"room_ir_1","gain":-3.0}"""
    private val comp = """{"enabled":true,"type":"compressor","threshold":-18.0,"ratio":2.0,"attack":20.0,"release":250.0,"knee":9.0,"makeup":0.0}"""
    private val gainF = """{"enabled":true,"type":"gain","gain":-2.0}"""
    private val limiter = """{"enabled":true,"type":"safety_limiter","ceiling":-1.0}"""
    private fun userHp(slope: Int, f: Double) = """{"enabled":true,"type":"high_low_pass","mode":"high_pass","frequency":$f,"slope":$slope}"""

    private fun cfg(vararg f: String, enabled: Boolean = true, inGain: Double = 0.0, outGain: Double = 0.0): JsonObject =
        Json.parseToJsonElement("""{"enabled":$enabled,"filters":[${f.joinToString(",")}],"input_gain":$inGain,"output_gain":$outGain,"preset_id":null}""").jsonObject

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000)
        conn.connected()
    }

    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun editor() = DspEditor(store)
    private fun svc(ed: DspEditor = editor(), snaps: SnapshotStore = snapshots) = DspService(conn, ed, snaps)
    private fun live() = fake.dsp.getValue(pid)
    private fun filters(c: JsonObject = live()) = c["filters"]!!.jsonArray.map { it.jsonObject }
    private fun type(f: JsonObject) = f["type"]!!.jsonPrimitive.content
    private fun on(f: JsonObject) = f["enabled"]!!.jsonPrimitive.booleanOrNull
    private fun noEnabled(f: JsonObject) = JsonObject(f - "enabled")
    private fun set(c: JsonObject) { fake.dsp[pid] = c }
    private fun saves() = fake.commandsReceived("config/players/dsp/save").size

    /** The mixed chain: user peq, tone, user low-pass, a disabled user high-pass, convolution, compressor, gain, limiter. */
    private fun mixed(enabled: Boolean = true) = cfg(userPeq, tone, userLowPass, userHpOff, conv, comp, gainF, limiter, enabled = enabled)

    @Test fun classification() {
        for (t in listOf("parametric_eq", "tone_control", "high_low_pass", "convolution")) assertTrue(OtherEq.isOtherEqType(t), t)
        for (t in listOf("safety_limiter", "compressor", "gain", "balance", "stereo_width", "crossfeed", "transpose", "something_new")) assertFalse(OtherEq.isOtherEqType(t), t)
        assertFalse(OtherEq.isOtherEqType(null))
        // the hash ignores `enabled` only
        val a = Json.parseToJsonElement(userPeq).jsonObject
        assertEquals(OtherEq.hashOf(a), OtherEq.hashOf(OtherEq.withEnabled(a, false)))
        assertNotEquals(OtherEq.hashOf(a), OtherEq.hashOf(Json.parseToJsonElement(tone).jsonObject))
        assertEquals(listOf("input gain +3 dB", "output gain -1.5 dB"), OtherEq.gainsReported(cfg(inGain = 3.0, outGain = -1.5)))
        assertTrue(OtherEq.gainsReported(cfg()).isEmpty())
    }

    @Test fun defaultOffSwitchesOffEveryOtherEqAndLeavesTheRestByteIdentical() {
        set(mixed())
        val s = svc()
        s.applyCorrection(pid, eqA)                       // [peq, tone, lowpass, hpoff, conv, comp, gain, ours, limiter]
        val before = live()
        val bf = filters(before)
        val r = s.setup(pid, hp24, switchOursOff = false, label = "t", otherEq = OtherEqMode.OFF)
        val af = filters()
        // 4 enabled other-EQ filters switched off (the already disabled high-pass is not listed, not touched)
        assertEquals(listOf("parametric_eq", "tone_control", "high_low_pass", "convolution"), r.edit.switchedOff.map { it.type })
        val appHpIdx = af.indexOfFirst { it.toString() == hp24.toFilterJson().toString() }
        assertTrue(appHpIdx >= 0)
        val others = af.filterIndexed { i, f -> OtherEq.isOtherEqType(type(f)) && i != appHpIdx && DspEditor.hashOf(f).let { true } }
        // every other-EQ filter: same JSON except enabled=false, in the same relative order
        val orig = bf.filter { OtherEq.isOtherEqType(type(it)) && it.toString() != eqA.toFilterJson().toString() }
        val now = others.filter { it.toString() != eqA.toFilterJson().toString() }
        assertEquals(orig.size, now.size)
        orig.zip(now).forEach { (o, n) -> assertEquals(noEnabled(o).toString(), noEnabled(n).toString()); assertEquals(false, on(n)) }
        // the one that was already off stays off; nothing about it listed
        assertTrue(r.edit.switchedOff.none { it.description.contains("high-pass 24") })
        // app correction (ours, on), limiter, compressor, gain: byte identical; app high-pass is the plain model JSON
        assertEquals(eqA.toFilterJson().toString(), af.first { it.toString() == eqA.toFilterJson().toString() }.toString())
        for (t in listOf("safety_limiter", "compressor", "gain")) assertEquals(bf.first { type(it) == t }.toString(), af.first { type(it) == t }.toString())
        // the chain is not reordered nor shortened: the previous filters in order with the app's high-pass added right before ours
        assertEquals(bf.size + 1, af.size)
        assertEquals(editor().ourHighPass(pid, live()), hp24)
        // ownership of ours unchanged
        assertEquals(eqA.toFilterJson().toString(), filters()[editor().locate(pid, live())!!].toString())
        // one write
        assertEquals(2, saves())
        assertEquals(r.edit.switchedOff.map { it.index }, r.edit.switchedOff.map { i -> af.indexOfFirst { OtherEq.typeOf(it) == i.type && OtherEq.hashOf(it) == i.hash } })
    }

    @Test fun rawCaseSwitchesOursOffToo() {
        set(mixed())
        val s = svc(); s.applyCorrection(pid, eqA)
        s.setup(pid, hp24, switchOursOff = true, label = "raw", otherEq = OtherEqMode.OFF)
        val ours = filters()[editor().locate(pid, live())!!]
        assertEquals(false, on(ours))
        assertEquals(noEnabled(eqA.toFilterJson()).toString(), noEnabled(ours).toString())
        assertTrue(filters().filter { OtherEq.isOtherEqType(type(it)) }.all { on(it) == false || it.toString() == hp24.toFilterJson().toString() })
    }

    @Test fun keepChangesNothingAboutOtherEq() {
        set(mixed())
        val before = filters(live())
        val r = svc().setup(pid, hp24, switchOursOff = false, label = "t", otherEq = OtherEqMode.KEEP)
        assertTrue(r.edit.switchedOff.isEmpty())
        assertEquals(4, r.edit.keptOther.size)
        // all original filters are still there, byte-identical, in order; only the app's high-pass was added
        assertEquals(before.map { it.toString() }, filters().filter { it.toString() != hp24.toFilterJson().toString() }.map { it.toString() })
        // and a KEEP setup of an unchanged chain writes nothing
        val n = saves()
        assertFalse(svc().setup(pid, hp24, false, "again", OtherEqMode.KEEP).edit.changed)
        assertEquals(n, saves())
    }

    @Test fun dspGloballyOffWithOffModeSwitchesOthersOffButNotTheGlobalFlag() {
        set(mixed(enabled = false))
        val before = filters()
        val s = svc()
        val plan = s.planSetup(pid, null, false, OtherEqMode.OFF)
        assertEquals(4, plan.switchedOff.size)
        assertTrue(plan.needsConfirm)
        assertTrue(plan.chain.isEmpty())                  // DSP is off as a whole: nothing runs
        val r = s.setup(pid, null, false, "t", OtherEqMode.OFF)
        assertTrue(r.edit.changed)
        assertEquals(false, live()["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(4, filters().count { on(it) == false && OtherEq.isOtherEqType(type(it)) } - 1 /* the user's disabled high-pass */)
        assertEquals(before.size, filters().size)
        for (t in listOf("safety_limiter", "compressor", "gain")) assertEquals(before.first { type(it) == t }.toString(), filters().first { type(it) == t }.toString())
        // a later Apply forces DSP on: the other EQ stays off, ours runs, and the chain shows it
        s.applyCorrection(pid, eqA)
        assertEquals(true, live()["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertTrue(filters().filter { OtherEq.isOtherEqType(type(it)) && it.toString() != eqA.toFilterJson().toString() }.all { on(it) == false })
        // with a high-pass the flag is switched on (existing rule) and the others are off already
        set(mixed(enabled = false))
        val p2 = svc(DspEditor(InMemoryFingerprintStore())).planSetup(pid, hp24, false, OtherEqMode.OFF)
        assertTrue(p2.dspWasOff)
        assertEquals(listOf("compressor", "gain", "high-pass 24 dB/oct Butterworth at 40\u00A0Hz (this app)", "safety limiter"), p2.chain.sorted())
        assertEquals(listOf("compressor", "gain", "safety limiter"), p2.others)
    }

    @Test fun applyChainOrderBothModesAndUndoRestoresTheExactChain() {
        for (mode in OtherEqMode.entries) {
            val st = InMemoryFingerprintStore(); val snaps = InMemorySnapshotStore()
            val s = DspService(conn, DspEditor(st), snaps)
            set(cfg(userPeq, tone, limiter, enabled = false))     // DSP off, user EQ before where the app's filters go
            val start = live()
            s.setup(pid, hp24, switchOursOff = false, label = "hp", otherEq = mode)
            s.applyCorrection(pid, eqA)
            val t = filters().map { type(it) }
            // other EQ sits before the app's filters (nothing is reordered), then the app's high-pass, the app's correction, the limiter
            assertEquals(listOf("parametric_eq", "tone_control", "high_low_pass", "parametric_eq", "safety_limiter"), t, mode.name)
            val expectOn = mode == OtherEqMode.KEEP
            assertEquals(expectOn, on(filters()[0]) == true, mode.name); assertEquals(expectOn, on(filters()[1]) == true, mode.name)
            assertEquals(true, on(filters()[2])); assertEquals(true, on(filters()[3])); assertEquals(true, live()["enabled"]!!.jsonPrimitive.booleanOrNull)
            // the chain that runs: with OFF only the app's two and the limiter, with KEEP the others too (marked)
            val chain = DspEditor(st).chainAfter(pid, live(), markOtherEq = true)
            if (mode == OtherEqMode.OFF) assertEquals(3, chain.size) else {
                assertEquals(5, chain.size); assertEquals(2, chain.count { it.endsWith("(other EQ, kept)") })
            }
            // undo (through a codec round trip of the stored entries) brings back the exact start incl. every flag and the global flag
            val roundTripped = InMemorySnapshotStore()
            SnapshotCodec.decode(pid, SnapshotCodec.encode(listOf(snaps.pop(pid)!!, snaps.pop(pid)!!).reversed())).forEach { roundTripped.push(it) }
            val u = DspService(conn, DspEditor(st), roundTripped)
            u.undo(pid); u.undo(pid)
            assertEquals(start.toString(), live().toString(), mode.name)
            assertNull(DspEditor(st).ourHighPass(pid, live()))
            assertNull(DspEditor(st).locate(pid, live()))
        }
    }

    @Test fun undoThroughTheServiceRestoresOtherEqFlagsAndGlobalFlag() {
        set(mixed(enabled = false))
        val start = live()
        val s = svc()
        s.setup(pid, hp24, true, "raw", OtherEqMode.OFF)
        assertNotEquals(start.toString(), live().toString())
        s.undo(pid)
        assertEquals(start.toString(), live().toString())
    }

    @Test fun reenableRestoresEachFilterExactlyAndReportsWhatIsNotFound() {
        set(mixed())
        val orig = filters()
        val s = svc(); s.applyCorrection(pid, eqA)
        val r = s.setup(pid, hp24, false, "t", OtherEqMode.OFF)
        val list = r.edit.switchedOff
        assertEquals(4, list.size)
        // the user edits the tone control in MA afterwards: it no longer matches and is not found, not guessed
        val edited = live()["filters"]!!.jsonArray.map { f -> if (type(f.jsonObject) == "tone_control") JsonObject(f.jsonObject.toMutableMap().apply { put("bass_level", JsonPrimitive(5.0)) }) else f.jsonObject }
        set(JsonObject(live().toMutableMap().apply { put("filters", JsonArray(edited)) }))
        val hpBefore = filters().first { it.toString() == hp24.toFilterJson().toString() }.toString()
        val limBefore = filters().first { type(it) == "safety_limiter" }.toString()
        val n = saves()
        val res = s.reenableOtherEq(pid, list, chosen = listOf(0, 1, 2, 3))
        assertEquals(n + 1, saves())
        assertEquals(listOf("parametric_eq", "high_low_pass", "convolution"), res.reenabled.map { it.type })
        assertEquals(listOf("tone_control"), res.notFound.map { it.type })
        assertFalse(res.dspOff)
        // exact content of the restored ones: byte-for-byte the original objects (enabled=true)
        for (t in listOf("parametric_eq", "convolution")) assertEquals(orig.first { type(it) == t }.toString(), filters().first { type(it) == t && it.toString() != eqA.toFilterJson().toString() }.toString())
        assertEquals(orig[2].toString(), filters().first { type(it) == "high_low_pass" && it["mode"]!!.jsonPrimitive.content == "low_pass" }.toString())
        // app high-pass, app correction, limiter untouched; the edited tone control stays off
        assertEquals(hpBefore, filters().first { it.toString() == hp24.toFilterJson().toString() }.toString())
        assertEquals(limBefore, filters().first { type(it) == "safety_limiter" }.toString())
        assertEquals(false, on(filters().first { type(it) == "tone_control" }))
        // one undo entry: undo switches them off again
        s.undo(pid)
        assertEquals(false, on(filters().first { type(it) == "convolution" }))
        // only chosen positions are switched on
        val again = s.reenableOtherEq(pid, list, chosen = listOf(3))
        assertEquals(listOf("convolution"), again.reenabled.map { it.type })
        assertEquals(false, on(filters().first { type(it) == "parametric_eq" && it.toString() != eqA.toFilterJson().toString() }))
        // a repeat finds it already on and writes nothing
        val m = saves(); val rep = s.reenableOtherEq(pid, list, listOf(3))
        assertEquals(m, saves()); assertEquals(listOf("convolution"), rep.alreadyOn.map { it.type })
    }

    @Test fun reenableDoesNotFlipTheGlobalSwitchAndReportsIt() {
        set(mixed(enabled = false))
        val s = svc()
        val list = s.setup(pid, null, false, "t", OtherEqMode.OFF).edit.switchedOff
        val res = s.reenableOtherEq(pid, list, list.indices.toList())
        assertTrue(res.dspOff)
        assertEquals(false, live()["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertTrue(res.summary().contains("switched off as a whole"))
        assertEquals(mixed(enabled = false).toString(), live().toString())
    }

    // ------------------------------------------------------------------ high-pass adoption

    @Test fun oneUserHighPassIsAdoptedInPlaceNoSecondOneAndOwnershipIsRecorded() {
        set(cfg(userPeq, userHp(24, 40.0), limiter))
        val ed = editor(); val s = svc(ed)
        val (idx, found) = s.adoptableHighPass(pid)!!
        assertEquals(1, idx); assertEquals(HighPass(24, 40.0), found)
        val plan = s.planSetup(pid, hp24, false, OtherEqMode.OFF, adoptIndex = idx)
        assertNotNull(plan.adopted); assertTrue(plan.needsConfirm)
        assertEquals(1, plan.switchedOff.size)                        // only the peq; the adopted one is not other EQ
        val r = s.setup(pid, hp24, false, "adopt", OtherEqMode.OFF, adoptIndex = idx)
        assertTrue(r.edit.adopted)
        assertEquals(1, filters().count { type(it) == "high_low_pass" })
        assertEquals(listOf("parametric_eq", "high_low_pass", "safety_limiter"), filters().map { type(it) })
        assertEquals(true, on(filters()[1])); assertEquals(false, on(filters()[0]))
        assertEquals(hp24, ed.ourHighPass(pid, live()))
        assertEquals(1, ed.ownedHpIn(pid, live())!!.filterIndex)
        assertNotNull(store.get(ed.hpKey(pid)))
        // undo: the previous chain is back and the ownership record of the high-pass is gone again
        s.undo(pid)
        assertEquals(cfg(userPeq, userHp(24, 40.0), limiter).toString(), live().toString())
        assertNull(store.get(ed.hpKey(pid))); assertNull(ed.ourHighPass(pid, live()))
    }

    @Test fun adoptionWithNothingElseToChangeWritesNothingButRecordsOwnership() {
        set(cfg(userHp(24, 40.0), limiter))
        val ed = editor(); val s = svc(ed)
        val n = saves()
        val r = s.setup(pid, hp24, false, "adopt", OtherEqMode.OFF, adoptIndex = 0)
        assertTrue(r.edit.adopted); assertFalse(r.edit.changed)
        assertEquals(n, saves())
        assertEquals(hp24, ed.ourHighPass(pid, live()))
        // a second call finds it ours: nothing adoptable any more
        assertNull(s.adoptableHighPass(pid))
    }

    @Test fun noAdoptionWhenTheAppAlreadyHasAHighPass() {
        // adopting is only offered when the app has no high-pass of its own in the chain
        val ed = editor(); val s = svc(ed)
        set(cfg(limiter)); s.setup(pid, HighPass(12, 55.0), false, "hp")
        set(JsonObject(live().toMutableMap().apply { put("filters", JsonArray(filters().map { it } + Json.parseToJsonElement(userHp(24, 40.0)))) }))
        assertNull(s.adoptableHighPass(pid))                          // the app's own is in the chain
    }

    @Test fun declinedAdoptionTreatsTheUserHighPassAsOtherEqAndInsertsASecondOne() {
        for (mode in OtherEqMode.entries) {
            val st = InMemoryFingerprintStore(); val ed = DspEditor(st); val s = DspService(conn, ed, InMemorySnapshotStore())
            set(cfg(userHp(24, 40.0), limiter))
            val plan = s.planSetup(pid, hp24, false, mode, adoptIndex = null)
            assertTrue(plan.notes.any { it.contains("not taken over") }, mode.name)
            assertTrue(plan.needsConfirm)
            s.setup(pid, hp24, false, "t", mode, adoptIndex = null)
            assertEquals(2, filters().count { type(it) == "high_low_pass" }, mode.name)
            // the user's one (first) is off in OFF, on in KEEP; the app's is the inserted second-last filter
            assertEquals(mode == OtherEqMode.KEEP, on(filters()[0]) == true, mode.name)
            assertEquals(hp24.toFilterJson().toString(), filters()[ed.ownedHpIn(pid, live())!!.filterIndex].toString())
            assertEquals(1, ed.ownedHpIn(pid, live())!!.filterIndex)
        }
    }

    @Test fun twoUserHighPassesAreNotAdoptedAndAreListed() {
        set(cfg(userHp(12, 60.0), userHp(24, 40.0), limiter))
        val s = svc()
        assertNull(s.adoptableHighPass(pid))
        assertEquals(2, editor().userHighPasses(pid, live()).size)
        val plan = s.planSetup(pid, hp24, false, OtherEqMode.OFF, adoptIndex = 1)   // an index offered anyway is refused
        assertNull(plan.adopted)
        assertEquals(2, plan.userHighPasses.size)
        assertTrue(plan.notes.any { it.contains("2 high-passes") })
        assertEquals(2, plan.switchedOff.size)
        s.setup(pid, hp24, false, "t", OtherEqMode.OFF, adoptIndex = 1)
        assertEquals(3, filters().count { type(it) == "high_low_pass" })
    }

    @Test fun userHighPassWithEditedPrefillIsNotAdopted() {
        set(cfg(userHp(24, 40.0), limiter))
        val ed = editor(); val s = svc(ed)
        val idx = s.adoptableHighPass(pid)!!.first
        val r = s.setup(pid, HighPass(12, 55.0), false, "t", OtherEqMode.OFF, adoptIndex = idx)   // the user typed other values
        assertFalse(r.edit.adopted)
        assertEquals(2, filters().count { type(it) == "high_low_pass" })
        assertEquals(false, on(filters()[0]))                         // the user's one is other EQ, off
        assertEquals(HighPass(12, 55.0), ed.ourHighPass(pid, live()))
        assertEquals(1, r.edit.switchedOff.size)
    }

    @Test fun anUnrepresentableUserHighPassIsNotAdoptable() {
        set(cfg("""{"enabled":true,"type":"high_low_pass","mode":"high_pass","frequency":80.0,"slope":48}""", limiter))
        assertNull(svc().adoptableHighPass(pid))
        assertEquals(1, editor().userHighPasses(pid, live()).size)
        assertNull(editor().userHighPasses(pid, live()).single().highPass)
    }

    @Test fun planReportsGainsAndKeptFiltersAndMarksTheChain() {
        set(cfg(userPeq, limiter, inGain = 3.0))
        val ed = editor()
        val plan = svc(ed).planSetup(pid, hp24, false, OtherEqMode.KEEP)
        assertEquals(listOf("input gain +3 dB"), plan.gainsReported)
        assertEquals(listOf("parametric EQ with 2 bands"), plan.keptOther)
        assertTrue(plan.chain.contains("parametric EQ with 2 bands (other EQ, kept)"))
        assertTrue(plan.chain.any { it.endsWith("(this app)") })
        assertTrue(plan.needsConfirm)
        // gain stays as it was after the write
        svc(ed).setup(pid, hp24, false, "t", OtherEqMode.KEEP)
        assertEquals(3.0, live()["input_gain"]!!.jsonPrimitive.content.toDouble())
    }
}
