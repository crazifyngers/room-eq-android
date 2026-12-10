package app.roomeq.android.engine

import app.roomeq.android.core.loudness.LevelPrediction
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.MaDspPreset
import app.roomeq.android.ma.MaException
import app.roomeq.android.ma.OurFingerprint
import app.roomeq.android.ma.PresetSetCheck
import app.roomeq.android.ma.SetMember
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * "Every preset comes out at the same level": the saved Uncorrected preset held a curve's correction, so the set was one curve twice and a
 * curve that differs from it by a fifth of a dB. The fake Music Assistant applies the live DSP to every new stream as the real one does
 * ([LevelRoom]), so these runs measure exactly what the presets hold.
 */
class UncorrectedSetTest {
    // two corrections of one room: Harman and B&K, 0.2 dB apart on the test noise, like the real set
    private val fix = LevelMatchFixture(setPreamps = mapOf("Harman" to -3.5, "B&K" to -3.3))
    private lateinit var room: LevelRoom
    private val log = ArrayList<String>()

    @BeforeEach fun up() { fix.up(); room = LevelRoom(fix) }
    @AfterEach fun down() = fix.down()

    private fun flow() = LevelMatchFlow(fix.dsp, room, room, { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }, room, { VolumeReading(50.0, false) }, ComparisonMarker(InMemoryKeyValue()), progress = { log += it })
    private fun req() = LevelMatchRequest(fix.pid, fix.speaker, 50.0, rate = 48_000, loHz = 40.0, hiHz = 16_000.0, mic = LevelRoom.USB_MIC)

    private fun presetJson(curve: String): JsonObject = fix.fake.presets.values.map { it.jsonObject }.first { it["name"]!!.jsonPrimitive.content == "${fix.speaker} - req - $curve" }
    private fun configOf(curve: String): JsonObject = presetJson(curve)["config"]!!.jsonObject
    private fun gainsIn(cfg: JsonObject) = cfg["filters"]!!.jsonArray.count { it.jsonObject["type"]!!.jsonPrimitive.content == "gain" }

    /** What rc4 left on the speaker: Uncorrected = the Harman chain plus a second (switched-off) gain filter, and Harman live (a comparison left it). */
    private fun rc4State() {
        val h = configOf("Harman")
        val fl = h["filters"]!!.jsonArray.toMutableList()
        fl.add(fl.size - 1, Json.parseToJsonElement("""{"enabled":false,"type":"gain","gain":0.0}"""))
        val bad = JsonObject(h.toMutableMap().apply { put("filters", JsonArray(fl)) })
        fix.fake.presets["rc4uncorr"] = Json.parseToJsonElement("""{"name":"${fix.speaker} - req - Uncorrected","preset_id":"rc4uncorr","config":$bad}""").jsonObject
        fix.fake.dsp[fix.pid] = h
    }

    @Test fun `the rc4 set, whose Uncorrected holds the Harman correction, is refused before anything is changed or played`() {
        rc4State()
        val saves0 = fix.fake.dspSaveCount(fix.pid)
        val f = flow()
        val e = assertThrows(LevelMatchSetException::class.java) { f.run(req()) }
        assertTrue(e.message!!.contains("The preset Uncorrected holds the correction of Harman"), e.message)
        assertTrue(e.message!!.contains("Nothing was played or saved"), e.message)
        assertEquals(0, room.plays); assertEquals(saves0, fix.fake.dspSaveCount(fix.pid))
        assertEquals(LevelMatchOutcome.REFUSED, f.attempt!!.outcome)
        val p = fix.dsp.setProblem(fix.pid, fix.set())!!
        assertTrue(p.uncorrectedHoldsCorrection); assertEquals(listOf("Harman"), p.curves)
    }

    @Test fun `saving Uncorrected again from the live Harman chain leaves the correction and the second gain out`() {
        rc4State()
        val id = fix.entry("Uncorrected").presetId
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
        val u = configOf("Uncorrected")
        assertEquals(id, presetJson("Uncorrected")["preset_id"]!!.jsonPrimitive.content, "updated in place")
        assertEquals(listOf("gain", "safety_limiter"), u.filterTypes(), u.toString())
        assertEquals(1, gainsIn(u))
        assertNull(fix.dsp.setProblem(fix.pid, fix.set()))
    }

    @Test fun `a new Uncorrected made while a curve preset is live holds no correction (the app's record pointed at the other curve)`() {
        // the app last applied B&K (its record), then a comparison left Harman live: the old code kept Harman's EQ in Uncorrected
        val bk = DspEditor.hashOf(PresetSetCheck.peqs(configOf("B&K")).single())
        fix.store.put(OurFingerprint(fix.pid, 0, bk))
        fix.fake.dsp[fix.pid] = configOf("Harman")
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
        assertEquals(listOf("gain", "safety_limiter"), configOf("Uncorrected").filterTypes())
    }

    @Test fun `after the repair the level match hears what the filters predict and Uncorrected is the loudest`() {
        rc4State()
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
        val r = flow().run(req())
        val lv = r.rows.associate { it.curve to it.levelAt0Db }
        assertEquals(3.5, lv.getValue("Uncorrected") - lv.getValue("Harman"), 0.15, lv.toString())
        assertEquals(0.2, lv.getValue("B&K") - lv.getValue("Harman"), 0.15, lv.toString())
        assertEquals("Harman", r.referenceName)
        assertEquals(-3.5, r.rows.first { it.curve == "Uncorrected" }.gainDb, 0.2)
        assertTrue(r.matched)
        // measured against predicted, both relative to Uncorrected
        r.rows.forEach { assertEquals(it.predictedChangeDb, it.measuredChangeDb, 0.15, it.curve) }
        assertEquals(LevelPrediction.Verdict.TRUSTWORTHY, LevelPrediction.judge(r.rows.map { it.predictedChangeDb }, r.rows.map { it.measuredChangeDb }))
        assertTrue(r.rows.all { it.confirmedPreset == it.name })
        assertTrue(fix.liveEquals(configOf("Harman")), "the speaker is put back as it was")
    }

    @Test fun `presets whose filters barely change the level are matched and the summary says nearly equal levels are expected`() {
        fix.fake.dsp[fix.pid] = fix.before
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
        assertFalse(flow().run(req()).notes.any { it.contains("nearly equal levels are expected") }, "3.5 dB apart: no note")
        val small = LevelMatchFixture(setPreamps = mapOf("Harman" to -0.2, "B&K" to -0.1))
        small.up()
        try {
            small.dsp.saveUncorrectedPreset(small.pid, small.speaker)
            val r2 = LevelRoom(small)
            val res = LevelMatchFlow(small.dsp, r2, r2, { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }, r2, { VolumeReading(50.0, false) }, ComparisonMarker(InMemoryKeyValue()))
                .run(LevelMatchRequest(small.pid, small.speaker, 50.0, rate = 48_000, loHz = 40.0, hiHz = 16_000.0, mic = LevelRoom.USB_MIC))
            assertTrue(res.notes.any { it.contains("change the level of the test noise by at most 0.2") && it.contains("nearly equal levels are expected") }, res.notes.toString())
        } finally { small.down() }
    }

    @Test fun `one curve whose correction the app cannot identify is refused when Uncorrected is made, and nothing is saved`() {
        fix.fake.presets.remove(fix.fake.presets.keys.first { presetJson("B&K")["preset_id"]!!.jsonPrimitive.content == it })
        fix.fake.dsp[fix.pid] = configOf("Harman")
        val before = fix.fake.presets.toMap()
        val e = assertThrows(MaException::class.java) { fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker) }
        assertTrue(e.message!!.contains("cannot tell which filter is the correction of Harman"), e.message)
        assertEquals(before, fix.fake.presets.toMap())
    }

    @Test fun `one curve whose correction the app committed is left out of Uncorrected`() {
        fix.fake.presets.remove(fix.fake.presets.keys.first { presetJson("B&K")["preset_id"]!!.jsonPrimitive.content == it })
        fix.store.put(OurFingerprint(fix.pid, 0, DspEditor.hashOf(PresetSetCheck.peqs(configOf("Harman")).single())))
        fix.fake.dsp[fix.pid] = configOf("Harman")
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
        assertEquals(listOf("gain", "safety_limiter"), configOf("Uncorrected").filterTypes())
        assertNull(fix.dsp.setProblem(fix.pid, fix.set()))
    }

    @Test fun `two curves holding the same filters are refused before anything plays`() {
        fix.fake.dsp[fix.pid] = fix.before
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
        val bkId = presetJson("B&K")["preset_id"]!!.jsonPrimitive.content
        fix.fake.presets[bkId] = JsonObject(presetJson("B&K").toMutableMap().apply { put("config", configOf("Harman")) })
        val e = assertThrows(LevelMatchSetException::class.java) { flow().run(req()) }
        assertTrue(e.message!!.contains("hold the same filters"), e.message)
        assertEquals(0, room.plays)
    }

    // ---- offline: the real rc4 set and the levels its run recorded

    /** The three presets of the real run (names replaced), as Music Assistant stored them, and the levels at 0 dB the export recorded. */
    private val real: List<MaDspPreset> by lazy {
        val txt = javaClass.getResource("/levelmatch/rc4-set.json")!!.readText()
        Json.parseToJsonElement(txt).jsonArray.map { MaDspPreset.fromJson(it.jsonObject) }
    }
    /** The run's band and rate, as its record stored them (band_hz, rate_hz). */
    private val runRateHz = 48_000
    private val runBand = 40.0 to 19_152.066
    private val recorded = mapOf("Uncorrected" to -57.04807867556636, "Harman" to -57.0426422827081, "B&K" to -56.96850965783914)
    private fun curveOf(p: MaDspPreset) = p.name.substringAfter(" - req - ")

    @Test fun `offline - the real Uncorrected is the Harman chain, and the recorded levels are what those filters predict`() {
        val members = real.map { SetMember(curveOf(it), it.config) }
        val p = PresetSetCheck.problem(members)!!
        assertTrue(p.uncorrectedHoldsCorrection); assertEquals(listOf("Harman"), p.curves)
        // the K-weighted change of band-limited pink noise (40 Hz to 19.15 kHz, the run's band) each filter set causes
        val pred = real.associate { curveOf(it) to LevelGuards.predictedChangeDb(it.config, runRateHz, runBand.first, runBand.second, null) }
        assertEquals(0.0, pred.getValue("Uncorrected") - pred.getValue("Harman"), 1e-9)
        val predictedSpread = pred.values.max() - pred.values.min()
        assertTrue(predictedSpread in 0.1..0.3, "predicted spread $predictedSpread")
        // the run measured what the presets hold: every recorded change is within 0.2 dB of the predicted one (no mic calibration here)
        for (c in recorded.keys) assertEquals(pred.getValue(c) - pred.getValue("Uncorrected"), recorded.getValue(c) - recorded.getValue("Uncorrected"), 0.2, c)
        // why "Levels did not change" did not fire: the filters predict under 1 dB of difference, so equal levels are not a contradiction
        val order = recorded.keys.toList()
        assertEquals(LevelPrediction.Verdict.TRUSTWORTHY, LevelPrediction.judge(order.map { pred.getValue(it) - pred.getValue("Uncorrected") }, order.map { recorded.getValue(it) - recorded.getValue("Uncorrected") }))
        // a real Uncorrected (the high-pass and the limiter only) would have been about 3.5 dB louder than Harman
        val trueUncorrected = JsonObject(real.first { curveOf(it) == "Harman" }.config.toMutableMap().apply {
            put("filters", JsonArray(this["filters"]!!.jsonArray.filter { it.jsonObject["type"]!!.jsonPrimitive.content != "parametric_eq" }))
        })
        val diff = LevelGuards.predictedChangeDb(trueUncorrected, runRateHz, runBand.first, runBand.second, null) - pred.getValue("Harman")
        assertTrue(abs(diff - 3.5) < 0.3, "true Uncorrected against Harman: $diff dB")
    }

    @Test fun `offline - the real set repaired from the live Harman chain holds no correction and one gain`() {
        val byCurve = real.associateBy { curveOf(it) }
        fix.fake.presets.clear()
        for ((c, p) in byCurve) if (c != "Uncorrected") fix.fake.presets[p.presetId!!] = Json.parseToJsonElement(
            """{"name":"${fix.speaker} - req - $c","preset_id":"${p.presetId}","config":${p.config}}""").jsonObject
        fix.fake.presets["u"] = Json.parseToJsonElement("""{"name":"${fix.speaker} - req - Uncorrected","preset_id":"u","config":${byCurve.getValue("Uncorrected").config}}""").jsonObject
        fix.fake.dsp[fix.pid] = byCurve.getValue("Harman").config
        assertNotNull(fix.dsp.setProblem(fix.pid, fix.set()))
        fix.dsp.saveUncorrectedPreset(fix.pid, fix.speaker)
        val u = configOf("Uncorrected")
        assertEquals(listOf("high_low_pass", "gain", "safety_limiter"), u.filterTypes(), u.toString())
        assertNull(fix.dsp.setProblem(fix.pid, fix.set()))
    }
}
