package app.roomeq.android.ma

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

class DspEditorTest {
    private val ours1 = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(125.0, 2.0, 1.5, "peak"), EqBand(8000.0, 0.7, -2.0, "high_shelf")), preamp = -1.0)
    private val ours2 = OurEq(listOf(EqBand(60.0, 3.0, -5.0), EqBand(130.0, 2.0, 1.0)), preamp = -1.0)

    private fun exampleRoom() = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
    private fun others(c: JsonObject, skip: Int?) = c["filters"]!!.jsonArray.filterIndexed { i, _ -> i != skip }.map { it.toString() }

    @Test fun insertsBeforeLimiterAndKeepsEverythingElseByteForByte() {
        val ed = DspEditor()
        val live = exampleRoom()
        val e = ed.withOurs("up4e", live, ours1)
        assertTrue(e.inserted); assertEquals(1, e.filterIndex)
        val fl = e.updated["filters"]!!.jsonArray
        assertEquals(3, fl.size)
        assertEquals("parametric_eq", fl[0].jsonObject["type"]!!.jsonPrimitive.content) // the speaker's own EQ untouched
        assertEquals("safety_limiter", fl[2].jsonObject["type"]!!.jsonPrimitive.content)
        // byte-for-byte: original filters serialise identically, in the same order
        assertEquals(live["filters"]!!.jsonArray[0].toString(), fl[0].toString())
        assertEquals(live["filters"]!!.jsonArray[1].toString(), fl[2].toString())
        assertEquals(others(live, null), others(e.updated, 1))
        // untouched top-level keys
        for (k in listOf("input_gain", "output_gain", "preset_id")) assertEquals(live[k], e.updated[k])
        assertEquals(live, e.previous)
        assertFalse(e.dspWasDisabled)
        // the speaker's 2 x 30 Hz HP and shelves are still exactly there
        assertTrue(fl[0].toString().contains("\"frequency\":30.0,\"q\":0.7,\"gain\":0.0,\"type\":\"high_pass\""))
    }

    @Test fun replacesOnlyOursWhenAlreadyPresent() {
        val ed = DspEditor()
        val e1 = ed.withOurs("p", exampleRoom(), ours1); ed.commit(e1)
        val e2 = ed.withOurs("p", e1.updated, ours2)
        assertFalse(e2.inserted); assertEquals(1, e2.filterIndex)
        assertEquals(others(e1.updated, 1), others(e2.updated, 1))
        assertEquals(2, e2.updated["filters"]!!.jsonArray[1].jsonObject["bands"]!!.jsonArray.size)
    }

    @Test fun findsOursByHashWhenIndexMoved() {
        val ed = DspEditor()
        val e1 = ed.withOurs("p", exampleRoom(), ours1); ed.commit(e1)
        // user prepends a gain filter in the MA UI: ours moves from index 1 to 2
        val gain = FakeMaServer.obj("""{"enabled":true,"type":"gain","gain":-1.0}""")
        val moved = JsonObject(e1.updated.toMutableMap().apply { put("filters", JsonArray(listOf(gain) + e1.updated["filters"]!!.jsonArray)) })
        assertEquals(2, ed.locate("p", moved))
        val e2 = ed.withOurs("p", moved, ours2)
        assertFalse(e2.inserted); assertEquals(2, e2.filterIndex)
        assertEquals(gain.toString(), e2.updated["filters"]!!.jsonArray[0].toString())
    }

    @Test fun userEditedOursCountsAsAbsentAndIsLeftAlone() {
        val ed = DspEditor()
        val e1 = ed.withOurs("p", exampleRoom(), ours1); ed.commit(e1)
        // user nudges a gain of our filter in the MA UI
        val fl = e1.updated["filters"]!!.jsonArray.toMutableList()
        val f = fl[1].jsonObject
        val bands = f["bands"]!!.jsonArray.toMutableList()
        bands[0] = JsonObject(bands[0].jsonObject.toMutableMap().apply { put("gain", JsonPrimitive(-9.0)) })
        fl[1] = JsonObject(f.toMutableMap().apply { put("bands", JsonArray(bands)) })
        val edited = JsonObject(e1.updated.toMutableMap().apply { put("filters", JsonArray(fl)) })
        assertNull(ed.locate("p", edited))
        val e2 = ed.withOurs("p", edited, ours2)
        assertTrue(e2.inserted)
        assertEquals(4, e2.updated["filters"]!!.jsonArray.size)
        assertEquals(fl[1].toString(), e2.updated["filters"]!!.jsonArray[1].toString()) // the edited one untouched
    }

    @Test fun appendsLastWhenNoLimiter_andSwitchesDspOnWhenOff() {
        val ed = DspEditor()
        val k = ed.withOurs("k", FakeMaServer.obj(FakeMaServer.SPEAKER_1_DSP), ours1)
        assertEquals(1, k.filterIndex); assertEquals(2, k.updated["filters"]!!.jsonArray.size)
        val o = ed.withOurs("o", FakeMaServer.obj(FakeMaServer.EMPTY_DSP), ours1)
        assertEquals(0, o.filterIndex)
        assertTrue(o.dspWasDisabled)
        assertEquals(true, o.updated["enabled"]!!.jsonPrimitive.booleanOrNull)
    }

    @Test fun disableOursLeavesAllElseAndNeverTouchesGlobalEnabled() {
        val ed = DspEditor()
        val e1 = ed.withOurs("p", exampleRoom(), ours1); ed.commit(e1)
        val raw = ed.withoutOurs("p", e1.updated)
        assertTrue(raw.changed)
        assertEquals(false, raw.updated["filters"]!!.jsonArray[1].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(true, raw.updated["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertEquals(others(e1.updated, 1), others(raw.updated, 1))
        // bands stay so the same fingerprint still finds it, and applying again switches it back on
        assertEquals(1, ed.locate("p", raw.updated))
        val back = ed.withOurs("p", raw.updated, ours1)
        assertEquals(true, back.updated["filters"]!!.jsonArray[1].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull)
        // absent or already off -> no change
        assertFalse(ed.withoutOurs("p", raw.updated).changed)
        assertFalse(DspEditor().withoutOurs("p", exampleRoom()).changed)
    }

    @Test fun presetConfigCarriesWholeChainWithOursOn() {
        val ed = DspEditor()
        val e1 = ed.withOurs("p", exampleRoom(), ours1); ed.commit(e1)
        val raw = ed.withoutOurs("p", e1.updated)
        val cfg = ed.presetConfig("p", raw.updated)!!
        // v0.4: the app's level-match gain (off, 0 dB) sits between our filter and the limiter
        assertEquals(4, cfg["filters"]!!.jsonArray.size)
        assertEquals(true, cfg["filters"]!!.jsonArray[1].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("""{"enabled":false,"type":"gain","gain":0.0}""", cfg["filters"]!!.jsonArray[2].toString())
        assertEquals(others(e1.updated, 1), others(cfg, 1).filterIndexed { i, _ -> i != 1 }) // HP x2, shelves, limiter intact
        assertEquals("Living Room - req - Harman", DspEditor.presetName("Living Room", "Harman"))
        assertNull(DspEditor().presetConfig("p", exampleRoom()))
    }
}

class DspServiceTest {
    private lateinit var fake: FakeMaServer
    private lateinit var client: MaClient
    private val ours = OurEq(listOf(EqBand(63.0, 4.0, -4.5), EqBand(8000.0, 0.7, -2.0, "high_shelf")), preamp = -1.0)

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players["up4e"] = FakeMaServer.player("up4e", "Living Room")
        fake.players["upk"] = FakeMaServer.player("upk", "Speaker 1", syncedTo = "up4e")
        fake.dsp["up4e"] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.dsp["upk"] = FakeMaServer.obj(FakeMaServer.SPEAKER_1_DSP)
        client = MaClient(fake.url, fake.adminToken, fake.httpClient, 5_000); client.connect()
    }

    @AfterEach fun down() { client.close(); fake.stop() }

    @Test fun applyThenUndoRestoresTheOriginalConfigExactly() {
        val before = fake.dsp.getValue("up4e")
        val svc = DspService(client)
        val r = svc.applyCorrection("up4e", ours)
        val stored = fake.dsp.getValue("up4e")
        assertEquals(3, stored["filters"]!!.jsonArray.size)
        // the save carried the full chain, and the speaker's own filters are byte-identical
        val sent = fake.commandsReceived("config/players/dsp/save").single()["args"]!!.jsonObject["config"]!!.jsonObject
        assertEquals(before["filters"]!!.jsonArray[0].toString(), sent["filters"]!!.jsonArray[0].toString())
        assertEquals(before["filters"]!!.jsonArray[1].toString(), sent["filters"]!!.jsonArray[2].toString())
        assertNotNull(r.snapshot)
        svc.undo("up4e")
        assertEquals(before.toString(), fake.dsp.getValue("up4e").toString())
        assertNull(svc.undo("up4e")) // nothing left to undo
    }

    @Test fun rawThenReapplyThenPreset() {
        val svc = DspService(client)
        svc.applyCorrection("up4e", ours)
        val raw = svc.disableOurs("up4e")
        assertTrue(raw.edit.changed)
        assertEquals(false, fake.dsp.getValue("up4e")["filters"]!!.jsonArray[1].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull)
        svc.applyCorrection("up4e", ours)
        val p1 = svc.savePreset("up4e", "Living Room", "Harman")!!
        assertEquals("Living Room - req - Harman", p1.name)
        val saved = fake.presets.getValue(p1.presetId!!)["config"]!!.jsonObject
        assertEquals(4, saved["filters"]!!.jsonArray.size)      // v0.4: plus the level-match gain filter, off
        // same name again updates the same preset rather than adding a second
        val p2 = svc.savePreset("up4e", "Living Room", "Harman")!!
        assertEquals(p1.presetId, p2.presetId); assertEquals(1, fake.presets.size)
        // apply_preset round trip returns the whole chain with preset_id set
        val applied = client.applyPreset("up4e", p1.presetId!!)
        assertEquals(p1.presetId, applied["preset_id"]!!.jsonPrimitive.content)
        assertEquals(4, applied["filters"]!!.jsonArray.size)
    }

    @Test fun groupedPlayerIsRefusedAndNothingIsWritten() {
        val svc = DspService(client)
        assertThrows(MaGroupedPlayerException::class.java) { svc.applyCorrection("upk", ours) }
        assertTrue(fake.commandsReceived("config/players/dsp/save").isEmpty())
    }

    @Test fun savePresetWithoutOursReturnsNull() {
        assertNull(DspService(client).savePreset("up4e", "Living Room", "Flat"))
        assertTrue(fake.commandsReceived("config/dsp_presets/save").isEmpty())
    }
}
