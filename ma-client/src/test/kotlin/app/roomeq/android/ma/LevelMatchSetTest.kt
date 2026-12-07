package app.roomeq.android.ma

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** v0.4: the level-match gain filter, the preset set "<speaker> - req - ...", comparisons by one save, and crash recovery. */
class LevelMatchSetTest {
    private lateinit var fake: FakeMaServer
    private lateinit var conn: MaConnection
    private var store = InMemoryFingerprintStore()
    private val snapshots = InMemorySnapshotStore()
    private val pid = "up4e"
    private val eq = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")))
    private val eq2 = OurEq(listOf(EqBand(100.0, 2.0, -3.0)))
    private val hp = HighPass(24, 30.0)

    private val userPeq = """{"enabled":true,"preamp":-1.5,"per_channel_preamp":{},"type":"parametric_eq","bands":[{"frequency":100.0,"q":1.0,"gain":2.0,"type":"peak","enabled":true,"channel":"ALL"}]}"""
    private val userTone = """{"enabled":true,"type":"tone_control","bass_level":2.0,"mid_level":0.0,"treble_level":-1.0}"""
    private val limiter = """{"enabled":true,"type":"safety_limiter","ceiling":-1.0}"""
    private fun userGain(db: Double, on: Boolean = true) = """{"enabled":$on,"type":"gain","gain":$db}"""
    private fun cfg(vararg f: String): JsonObject =
        Json.parseToJsonElement("""{"enabled":true,"filters":[${f.joinToString(",")}],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""").jsonObject

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50)
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000)
        conn.connected()
    }
    @AfterEach fun down() { conn.close(); fake.stop() }

    private fun svc(events: MutableList<String>? = null) = DspService(conn, DspEditor(store), snapshots, System::currentTimeMillis) { events?.add(it) }
    private fun filters(c: JsonObject = fake.dsp.getValue(pid)) = c["filters"]!!.jsonArray.map { it.jsonObject }
    private fun type(f: JsonObject) = f["type"]!!.jsonPrimitive.content
    private fun types(c: JsonObject) = filters(c).map { type(it) }
    private fun on(f: JsonObject) = f["enabled"]!!.jsonPrimitive.booleanOrNull
    private fun gainOf(f: JsonObject) = f["gain"]!!.jsonPrimitive.doubleOrNull

    /** A chain with the app's high-pass and correction EQ, a user's tone control, and a limiter, as the app leaves it after Apply. */
    private fun applied(s: DspService = svc()) {
        fake.dsp[pid] = cfg(userTone, limiter)
        s.setup(pid, hp, false, "setup")
        s.applyCorrection(pid, eq)
    }

    private fun gainFilters(c: JsonObject) = filters(c).filter { type(it) == "gain" }

    // ---------------------------------------------------------------- chain order and defaults

    @Test fun savedPresetCarriesDisabledGainBetweenEqAndLimiterAfterHighPass() {
        val s = svc(); applied(s)
        val p = s.savePreset(pid, "Living Room", "Harman")!!
        // the app's high-pass goes before its EQ; the user's tone control stays where it was
        assertEquals(listOf("tone_control", "high_low_pass", "parametric_eq", "gain", "safety_limiter"), types(p.config))
        val g = filters(p.config)[3]
        assertEquals(false, on(g)); assertEquals(0.0, gainOf(g))
        assertEquals(JsonPrimitive(0.0), g["gain"])
        // another preset of the set: the same
        val u = s.saveUncorrectedPreset(pid, "Living Room")
        assertEquals(listOf("tone_control", "high_low_pass", "gain", "safety_limiter"), types(u.config))
    }

    @Test fun gainIsLastWhenTheChainHasNoLimiter() {
        fake.dsp[pid] = cfg(userTone)
        val s = svc(); s.setup(pid, hp, false, "setup"); s.applyCorrection(pid, eq)
        assertEquals(listOf("tone_control", "high_low_pass", "parametric_eq", "gain"), types(s.savePreset(pid, "Living Room", "Harman")!!.config))
    }

    @Test fun otherFiltersOfAPresetStayByteForByte() {
        val s = svc(); applied(s)
        val live = fake.dsp.getValue(pid)
        val p = s.savePreset(pid, "Living Room", "Harman")!!
        val without = filters(p.config).filter { type(it) != "gain" }
        assertEquals(filters(live), without)
    }

    @Test fun savingAgainKeepsTheStoredMatchedGain() {
        val s = svc(); applied(s)
        val p = s.savePreset(pid, "Living Room", "Harman")!!
        val m = s.saveMatchedGain(p, -2.5)
        assertEquals(p.presetId, m.presetId)
        val again = s.savePreset(pid, "Living Room", "Harman")!!
        val g = gainFilters(again.config).single()
        assertEquals(-2.5, gainOf(g)); assertEquals(false, on(g))
        assertEquals(1, fake.presets.size)
    }

    @Test fun applyingACorrectionLandsBeforeTheGainFilter() {
        val s = svc()
        fake.dsp[pid] = cfg(userTone, limiter)
        s.setup(pid, hp, false, "setup")
        val u = s.saveUncorrectedPreset(pid, "Living Room")
        s.switchComparison(pid, u, gainOn = false)
        assertEquals(listOf("tone_control", "high_low_pass", "gain", "safety_limiter"), types(fake.dsp.getValue(pid)))
        s.applyCorrection(pid, eq)
        assertEquals(listOf("tone_control", "high_low_pass", "parametric_eq", "gain", "safety_limiter"), types(fake.dsp.getValue(pid)))
        // and a high-pass written later goes before the EQ, still before the gain
        s.applyCorrectionWithConditions(pid, eq2, HighPass(12, 40.0), OtherEqMode.KEEP)
        val t = types(fake.dsp.getValue(pid))
        assertEquals(t.indexOf("gain") - 1, t.indexOf("parametric_eq"))
        assertEquals(t.indexOf("parametric_eq") - 1, t.indexOf("high_low_pass"))
        assertEquals("safety_limiter", t.last())
    }

    // ---------------------------------------------------------------- value rules

    @Test fun gainIsACutNeverABoost() {
        assertThrows(IllegalArgumentException::class.java) { LevelGain.checked(0.5) }
        assertThrows(IllegalArgumentException::class.java) { LevelGain.checked(-61.0) }
        assertThrows(IllegalArgumentException::class.java) { LevelGain.checked(Double.NaN) }
        assertEquals(0.0, LevelGain.checked(-0.0)); assertEquals(0.0, LevelGain.clampDb(3.0)); assertEquals(-60.0, LevelGain.clampDb(-80.0)); assertEquals(0.0, LevelGain.clampDb(Double.NaN))
        applied()
        val s = svc()
        fake.resetCounters()
        assertThrows(IllegalArgumentException::class.java) { s.setLevelGain(pid, true, 1.0) }
        val p = s.savePreset(pid, "Living Room", "Harman")!!
        assertThrows(IllegalArgumentException::class.java) { s.saveMatchedGain(p, 0.1) }
        assertEquals(0, fake.dspSaveCount(pid))
        assertEquals(0.0, gainOf(gainFilters(fake.presets.getValue(p.presetId!!)["config"]!!.jsonObject).single()))
    }

    // ---------------------------------------------------------------- uncorrected + listing + delete

    @Test fun uncorrectedPresetHasNoCorrectionFilterButKeepsTheRest() {
        val s = svc(); fake.dsp[pid] = cfg(userPeq, userTone, limiter)
        s.setup(pid, hp, false, "setup"); s.applyCorrection(pid, eq)
        val live = fake.dsp.getValue(pid)
        val u = s.saveUncorrectedPreset(pid, "Living Room")
        assertEquals("Living Room - req - Uncorrected", u.name)
        // the user's own parametric EQ, the tone control, the app's high-pass and the limiter stay; only the app's EQ is gone
        assertEquals(listOf("parametric_eq", "tone_control", "high_low_pass", "gain", "safety_limiter"), types(u.config))
        assertEquals(filters(live).filter { it != filters(live)[3] && type(it) != "gain" }, filters(u.config).filter { type(it) != "gain" })
        assertEquals(1, filters(u.config).count { type(it) == "parametric_eq" })
        assertFalse(u.config.toString().contains("8000.0"))
        val g = gainFilters(u.config).single()
        assertEquals(false, on(g)); assertEquals(0.0, gainOf(g))
        // saving again updates the same preset
        assertEquals(u.presetId, s.saveUncorrectedPreset(pid, "Living Room").presetId)
    }

    @Test fun setListingIgnoresOtherNames() {
        val s = svc(); applied(s)
        s.saveUncorrectedPreset(pid, "Living Room")
        s.savePreset(pid, "Living Room", "Harman")
        val h = s.savePreset(pid, "Living Room", "Flat")!!
        s.saveMatchedGain(h, -1.5)
        val any = svc(); val c = fake.presets.values.first()["config"]!!.jsonObject
        for (n in listOf("Living Room - Harman", "Speaker 1 - req - Harman", "Living Room - req - ", "Living Room - req -Harman", "My Living Room - req - Harman", "Living Room - request - Harman", "Living Room")) {
            conn.connected().savePreset(n, c)
        }
        val set = any.listPresetSet("Living Room")
        assertEquals("Uncorrected", set[0].curve); assertEquals(setOf("Harman", "Flat"), set.drop(1).map { it.curve }.toSet())
        assertEquals(3, set.size)
        assertTrue(set[0].isUncorrected)
        assertEquals(-1.5, set.single { it.curve == "Flat" }.gainDb)
        assertEquals(0.0, set.single { it.curve == "Harman" }.gainDb)
        assertEquals(setOf("Living Room - req - Uncorrected", "Living Room - req - Harman", "Living Room - req - Flat"), set.map { it.name }.toSet())
        assertTrue(set.all { it.presetId.isNotEmpty() })
        assertEquals(listOf("Speaker 1 - req - Harman"), svc().listPresetSet("Speaker 1").map { it.name })
    }

    @Test fun deleteSetPresetRemovesItAndRefusesOtherPresets() {
        val s = svc(); applied(s)
        val h = s.savePreset(pid, "Living Room", "Harman")!!
        val foreign = conn.connected().savePreset("Living Room - Mine", h.config)
        assertThrows(IllegalArgumentException::class.java) { s.deleteSetPreset(foreign) }
        assertEquals(2, fake.presets.size)
        s.deleteSetPreset(h)
        assertEquals(listOf("Living Room - Mine"), fake.presets.values.map { it["name"]!!.jsonPrimitive.content })
    }

    @Test fun matchedGainChangesNothingElseInThePreset() {
        val s = svc(); applied(s)
        val p = s.savePreset(pid, "Living Room", "Harman")!!
        val m = s.saveMatchedGain(p, -3.25)
        assertEquals(p.config.keys, m.config.keys)
        val other = { c: JsonObject -> filters(c).filter { type(it) != "gain" } }
        assertEquals(other(p.config), other(m.config))
        assertEquals(p.config.filterKeys { it != "filters" }, m.config.filterKeys { it != "filters" })
        val g = gainFilters(m.config).single()
        assertEquals(false, on(g)); assertEquals(-3.25, gainOf(g))
        assertEquals(types(p.config), types(m.config))
    }

    // ---------------------------------------------------------------- comparisons

    private fun commandsOf(from: Int) = fake.received.drop(from).map { it["command"]!!.jsonPrimitive.content }

    @Test fun everySwitchIssuesTheSameRequestsForSameAndDifferentTargets() {
        val s = svc(); applied(s)
        val a = s.savePreset(pid, "Living Room", "Harman")!!.let { s.saveMatchedGain(it, -2.0) }
        val b = s.saveUncorrectedPreset(pid, "Living Room")
        fake.players[pid] = FakeMaServer.player(pid, "Living Room", volume = 50, state = "playing")
        fake.resetCounters()

        fun seq(f: () -> Unit): List<String> { val n = fake.received.size; f(); return commandsOf(n) }
        val first = seq { s.switchComparison(pid, a, true) }
        val same = seq { s.switchComparison(pid, a, true) }          // equals what is live
        val other = seq { s.switchComparison(pid, b, false) }
        val back = seq { s.switchComparison(pid, a, false) }
        val expected = listOf("players/get", "config/players/dsp/get", "config/players/dsp/save", "config/players/dsp/get")
        assertEquals(expected, first); assertEquals(expected, same); assertEquals(expected, other); assertEquals(expected, back)
        assertEquals(4, fake.dspSaveCount(pid))
        assertEquals(4, fake.streamRestartCount(pid))
        assertTrue(fake.commandsReceived("config/players/dsp/apply_preset").isEmpty())
        // the saves carry the preset's full config; the gain follows gainOn and the stored value
        val saves = fake.commandsReceived("config/players/dsp/save").map { it["args"]!!.jsonObject["config"]!!.jsonObject }
        assertEquals(listOf(true, true, false, false), saves.map { on(gainFilters(it).single()) })
        assertEquals(listOf(-2.0, -2.0, 0.0, -2.0), saves.map { gainOf(gainFilters(it).single()) })
        assertEquals(saves[0], saves[1])
        // no undo snapshot per switch
        assertEquals(snapshots.last(pid)?.label, "apply correction")
    }

    @Test fun switchEventsNeverNameThePresetOrTheGain() {
        val events = ArrayList<String>()
        val s = svc(events); applied(s)
        val a = s.savePreset(pid, "Living Room", "Harman")!!.let { s.saveMatchedGain(it, -2.0) }
        val b = s.saveUncorrectedPreset(pid, "Living Room")
        events.clear()
        s.switchComparison(pid, a, true); s.switchComparison(pid, b, true); s.switchComparison(pid, b, false)
        assertTrue(events.any { it.contains("comparison: switch") })
        for (e in events) {
            assertFalse(e.contains("Harman", ignoreCase = true), e)
            assertFalse(e.contains("Uncorrected", ignoreCase = true), e)
            assertFalse(e.contains("gain on", ignoreCase = true) || e.contains("gain off", ignoreCase = true), e)
            assertFalse(e.contains("-2.0"), e)
        }
    }

    @Test fun anIdenticalConfigIsStillSavedAndReadBack() {
        val s = svc(); applied(s)
        val a = s.savePreset(pid, "Living Room", "Harman")!!
        s.switchComparison(pid, a, false)
        fake.resetCounters()
        val before = fake.dsp.getValue(pid)
        s.switchComparison(pid, a, false)
        assertEquals(1, fake.dspSaveCount(pid))
        assertEquals(before, fake.dsp.getValue(pid))
    }

    @Test fun endComparisonRestoresTheExactConfigWithGainOff() {
        val s = svc(); applied(s)
        val a = s.savePreset(pid, "Living Room", "Harman")!!.let { s.saveMatchedGain(it, -4.0) }
        val b = s.saveUncorrectedPreset(pid, "Living Room")
        val liveBefore = fake.dsp.getValue(pid)
        val snap = s.beginComparison(pid)
        assertEquals(liveBefore, snap.config)
        s.switchComparison(pid, a, true); s.switchComparison(pid, b, true); s.switchComparison(pid, a, false)
        assertNotEquals(liveBefore, fake.dsp.getValue(pid))
        s.endComparison(pid, snap)
        assertEquals(liveBefore, fake.dsp.getValue(pid))
        assertTrue(gainFilters(fake.dsp.getValue(pid)).isEmpty())
        // the app still finds its own EQ and high-pass afterwards
        val ed = DspEditor(store)
        assertNotNull(ed.locate(pid, fake.dsp.getValue(pid))); assertNotNull(ed.locateHp(pid, fake.dsp.getValue(pid)))
        assertNull(ed.levelGainIn(pid, fake.dsp.getValue(pid)))
        // nothing to restore: nothing is saved
        fake.resetCounters()
        s.endComparison(pid, snap)
        assertEquals(0, fake.dspSaveCount(pid))
    }

    @Test fun endComparisonSwitchesALeftOverGainOffInTheRestoredConfig() {
        val s = svc(); applied(s)
        val a = s.savePreset(pid, "Living Room", "Harman")!!
        s.switchComparison(pid, a, false)                       // the chain now has the app's gain (off)
        val snap = s.beginComparison(pid)
        s.setLevelGain(pid, true, -2.0)
        s.switchComparison(pid, a, true)
        s.endComparison(pid, snap)
        assertEquals(snap.config, fake.dsp.getValue(pid))
        assertEquals(false, on(gainFilters(fake.dsp.getValue(pid)).single()))
    }

    // ---------------------------------------------------------------- setLevelGain

    @Test fun setLevelGainChangesOnlyTheGainFilter() {
        val s = svc(); applied(s)
        val a = s.savePreset(pid, "Living Room", "Harman")!!
        s.switchComparison(pid, a, false)
        val before = fake.dsp.getValue(pid)
        fake.resetCounters()
        s.setLevelGain(pid, true, -3.5)
        val after = fake.dsp.getValue(pid)
        assertEquals(1, fake.dspSaveCount(pid))
        assertEquals(before.filterKeys { it != "filters" }, after.filterKeys { it != "filters" })
        assertEquals(filters(before).filter { type(it) != "gain" }, filters(after).filter { type(it) != "gain" })
        assertEquals(types(before), types(after))
        val g = gainFilters(after).single()
        assertEquals(true, on(g)); assertEquals(-3.5, gainOf(g))
        assertEquals(listOf("players/get", "config/players/dsp/get", "config/players/dsp/save", "config/players/dsp/get"), commandsOf(0))
        s.setLevelGain(pid, false, -3.5)
        assertEquals(false, on(gainFilters(fake.dsp.getValue(pid)).single()))
    }

    @Test fun setLevelGainInsertsOursBeforeTheLimiterWhenAbsent() {
        val s = svc(); applied(s)
        s.setLevelGain(pid, true, -1.0)
        assertEquals(listOf("tone_control", "high_low_pass", "parametric_eq", "gain", "safety_limiter"), types(fake.dsp.getValue(pid)))
    }

    // ---------------------------------------------------------------- recovery

    @Test fun recoverSwitchesAnEnabledGainOffAfterARestart() {
        val s = svc(); applied(s)
        val a = s.savePreset(pid, "Living Room", "Harman")!!.let { s.saveMatchedGain(it, -2.0) }
        s.switchComparison(pid, a, true)
        s.setLevelGain(pid, true, -2.75)
        val live = fake.dsp.getValue(pid)
        assertEquals(true, on(gainFilters(live).single()))
        // "app restart": a new editor and service over the same persisted store
        val events = ArrayList<String>()
        val s2 = DspService(conn, DspEditor(store), InMemorySnapshotStore(), System::currentTimeMillis) { events += it }
        fake.resetCounters()
        assertTrue(s2.recoverLevelGain(pid))
        assertEquals(1, fake.dspSaveCount(pid))
        val after = fake.dsp.getValue(pid)
        assertEquals(false, on(gainFilters(after).single())); assertEquals(-2.75, gainOf(gainFilters(after).single()))
        assertEquals(filters(live).filter { type(it) != "gain" }, filters(after).filter { type(it) != "gain" })
        assertEquals(live.filterKeys { it != "filters" }, after.filterKeys { it != "filters" })
        assertTrue(events.any { it.contains("level-match gain") })
        // already off: nothing is written, not even a save request
        fake.resetCounters()
        assertFalse(s2.recoverLevelGain(pid))
        assertEquals(0, fake.dspSaveCount(pid))
        assertEquals(listOf("config/players/dsp/get"), commandsOf(0))
    }

    @Test fun recoverWorksWhenTheKillCameBetweenTheSaveAndItsConfirmation() {
        val s = svc(); applied(s)
        val a = s.savePreset(pid, "Living Room", "Harman")!!
        s.switchComparison(pid, a, false)
        // a save of "on at -1.25" that landed, whose read-back never happened: only the pending record exists
        val ed = DspEditor(store)
        val edit = ed.withLevelGain(pid, fake.dsp.getValue(pid), true, -1.25)
        ed.markPending(edit)
        fake.dsp[pid] = edit.updated
        assertNull(store.get(ed.gainKey(pid))?.takeIf { it.hash == DspEditor.gainHashOf(LevelGain.filterJson(true, -1.25)) })
        assertTrue(svc().recoverLevelGain(pid))
        assertEquals(false, on(gainFilters(fake.dsp.getValue(pid)).single()))
        assertNull(store.getPending(ed.gainKey(pid)))
    }

    @Test fun recoverWithoutAnyRecordLeavesAGainFilterAlone() {
        fake.dsp[pid] = cfg(userGain(-3.0), userTone, limiter)
        fake.resetCounters()
        assertFalse(svc().recoverLevelGain(pid))
        assertEquals(0, fake.dspSaveCount(pid))
        // a fresh store (another phone): the app's own enabled gain cannot be told from the user's, so it is not touched
        applied()
        svc().setLevelGain(pid, true, -2.0)
        store = InMemoryFingerprintStore()
        fake.resetCounters()
        assertFalse(svc().recoverLevelGain(pid))
        assertEquals(0, fake.dspSaveCount(pid))
    }

    // ---------------------------------------------------------------- the user's own gain filters

    @Test fun aUsersOwnGainFilterIsNeverTouched() {
        // the user's gain filters: one first in the chain, one with the same value as ours placed elsewhere, one disabled
        fake.dsp[pid] = cfg(userGain(-2.0), userTone, userGain(-2.0, on = false), limiter)
        val s = svc()
        s.setup(pid, hp, false, "setup"); s.applyCorrection(pid, eq)
        val live = fake.dsp.getValue(pid)
        val userOnes = filters(live).filter { type(it) == "gain" }
        assertEquals(2, userOnes.size)

        // the user's gain filter that is next to the limiter is not ours: ours is inserted after it, right before the limiter
        val p = s.savePreset(pid, "Living Room", "Harman")!!
        assertEquals(3, gainFilters(p.config).size)
        val t = types(p.config)
        assertEquals("gain", t[t.size - 2]); assertEquals("safety_limiter", t.last())
        assertEquals(false, on(filters(p.config)[t.size - 2]))
        assertTrue(userOnes.all { it in filters(p.config) })

        s.switchComparison(pid, p, true)
        s.setLevelGain(pid, true, -2.0)                         // same value as the user's two
        s.setLevelGain(pid, false, -2.0)
        s.recoverLevelGain(pid)
        val after = filters(fake.dsp.getValue(pid))
        assertEquals(3, after.count { type(it) == "gain" })
        for (u in userOnes) assertTrue(u in after, "user's gain filter changed: $u")
        assertEquals(filters(live), after.filterIndexed { i, _ -> i != after.size - 2 })

        // and when only a user's gain filter is enabled, with ours switched off, nothing is recovered
        fake.resetCounters()
        assertFalse(svc().recoverLevelGain(pid))
        assertEquals(0, fake.dspSaveCount(pid))
    }

    @Test fun aUsersGainFilterWithAnotherValueInOurSlotIsNotOurs() {
        val s = svc(); applied(s)
        s.setLevelGain(pid, false, -1.0)
        // the user replaces our gain by his own at the same place, another value, enabled
        val c = fake.dsp.getValue(pid)
        fake.dsp[pid] = JsonObject(c + ("filters" to JsonArray(filters(c).map { f -> if (type(f) == "gain") Json.parseToJsonElement(userGain(-7.0)).jsonObject else f })))
        fake.resetCounters()
        assertFalse(svc().recoverLevelGain(pid))
        assertEquals(0, fake.dspSaveCount(pid))
        assertNull(DspEditor(store).levelGainIn(pid, fake.dsp.getValue(pid)))
        // setLevelGain adds our own one next to the limiter and leaves the user's
        svc().setLevelGain(pid, true, -1.0)
        assertEquals(listOf(-7.0, -1.0), gainFilters(fake.dsp.getValue(pid)).map { gainOf(it) })
    }

    // ---------------------------------------------------------------- the fingerprint

    @Test fun identitySurvivesValueChangesAndRestart() {
        val s = svc(); applied(s)
        for (v in listOf(-0.5, -2.0, -6.25, 0.0)) {
            s.setLevelGain(pid, true, v)
            val ed = DspEditor(store)                           // a new editor over the persisted store = a restart
            val st = ed.levelGainIn(pid, fake.dsp.getValue(pid))!!
            assertEquals(v, st.gainDb); assertTrue(st.enabled)
            assertEquals("gain", type(filters()[st.index]))
        }
        assertEquals(DspEditor.gainHashOf(LevelGain.filterJson(true, -2.0)), DspEditor.gainHashOf(LevelGain.filterJson(false, -2.0)))
        assertEquals("${pid}#levelgain", DspEditor(store).gainKey(pid))
        assertNull(DspEditor(InMemoryFingerprintStore()).levelGainIn(pid, fake.dsp.getValue(pid)))
        // the other filters' fingerprints are not disturbed
        assertNotNull(DspEditor(store).locate(pid, fake.dsp.getValue(pid))); assertNotNull(DspEditor(store).locateHp(pid, fake.dsp.getValue(pid)))
    }

    private fun <K, V> Map<K, V>.filterKeys(p: (K) -> Boolean) = filter { p(it.key) }
}
