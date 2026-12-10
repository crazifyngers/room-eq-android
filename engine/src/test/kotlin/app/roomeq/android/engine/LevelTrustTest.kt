package app.roomeq.android.engine

import app.roomeq.android.core.analysis.SplScale
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** The guards of the level match: the session's USB mic, a confirmed preset, the predicted level change and the signal check. */
class LevelTrustTest {
    private val fix = LevelMatchFixture()
    private lateinit var room: LevelRoom
    private val log = ArrayList<String>()

    @BeforeEach fun up() { fix.up(); room = LevelRoom(fix) }
    @AfterEach fun down() = fix.down()

    private fun flow(r: LevelRoom = room) = LevelMatchFlow(fix.dsp, r, r, { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }, r, { VolumeReading(50.0, false) }, ComparisonMarker(InMemoryKeyValue()), progress = { log += it })
    private fun req(mic: InputDeviceId? = LevelRoom.USB_MIC, spl: SplScale? = null) =
        LevelMatchRequest(fix.pid, fix.speaker, 50.0, rate = 48_000, loHz = 40.0, hiHz = 16_000.0, mic = mic, micCalName = "umm6.txt", spl = spl)

    // ---- the mic

    @Test fun `the level match records from the session's USB mic and logs its name and id`() {
        val r = flow().run(req())
        assertEquals("USB Mic (USB_DEVICE, id 12)", r.inputDevice)
        assertTrue(log.any { it.contains("input USB Mic (USB_DEVICE, id 12)") && it.contains("calibration umm6.txt") }, log.toString())
        assertEquals(LevelRoom.USB_MIC.key, "USB Mic|USB_DEVICE")
        assertTrue(r.toRecord().inputDevice.contains("id 12")); assertEquals("umm6.txt", r.toRecord().micCalName)
    }

    @Test fun `the phone's own microphone is refused before anything is changed or played`() {
        room.routedInput = LevelRoom.BUILTIN_MIC
        val saves0 = fix.fake.dspSaveCount(fix.pid)
        val ex = assertThrows(LevelMatchMicException::class.java) { flow().run(req()) }
        assertTrue(ex.message!!.contains("not the USB measurement microphone"), ex.message)
        assertEquals(0, room.plays); assertEquals(saves0, fix.fake.dspSaveCount(fix.pid))
    }

    @Test fun `a different USB input than the session's, an unknown input and no session mic are all refused`() {
        room.routedInput = LevelRoom.USB_MIC.copy(id = 99)
        assertTrue(assertThrows(LevelMatchMicException::class.java) { flow().run(req()) }.message!!.contains("not from the session's microphone"))
        room.routedInput = null
        assertTrue(assertThrows(LevelMatchMicException::class.java) { flow().run(req()) }.message!!.contains("did not say which input"))
        room.routedInput = LevelRoom.USB_MIC
        assertTrue(assertThrows(LevelMatchMicException::class.java) { flow().run(req(mic = null)) }.message!!.contains("No USB measurement microphone is selected"))
        assertEquals(0, room.plays)
    }

    @Test fun `a mic pulled out between two measurements stops the run`() {
        room.onPlay = { n -> if (n == 2) room.routedInput = LevelRoom.BUILTIN_MIC }
        assertThrows(LevelMatchMicException::class.java) { flow().run(req()) }
        assertEquals(2, room.plays)
        assertTrue(fix.liveEquals(fix.before))
    }

    @Test fun `the mic choice takes the session's input, else the only USB input, and never the built-in one`() {
        val usb = LevelRoom.USB_MIC; val bi = LevelRoom.BUILTIN_MIC
        assertEquals(usb, LevelGuards.chooseMic(listOf(bi, usb), usb.key))
        assertEquals(usb, LevelGuards.chooseMic(listOf(bi, usb), null))
        assertTrue(assertThrows(LevelMatchMicException::class.java) { LevelGuards.chooseMic(listOf(bi), null) }.message!!.contains("No USB measurement microphone is connected"))
        assertTrue(assertThrows(LevelMatchMicException::class.java) { LevelGuards.chooseMic(listOf(bi), usb.key) }.message!!.contains("is not connected"))
        assertTrue(assertThrows(LevelMatchMicException::class.java) { LevelGuards.chooseMic(listOf(bi, usb), bi.key) }.message!!.contains("not a USB microphone"))
    }

    // ---- the preset on the speaker

    @Test fun `every measurement follows a read-back that confirmed its preset`() {
        val r = flow().run(req())
        assertTrue(r.rows.all { it.confirmedPreset == it.name }, r.rows.joinToString { it.confirmedPreset })
        assertEquals(r.rows.map { it.name }, r.toRecord().presets.map { it.confirmedPreset })
    }

    @Test fun `a preset the speaker did not take is not measured`() {
        // Music Assistant keeps answering with the Uncorrected chain whatever is saved for Harman
        val uncorrected = fix.entry("Uncorrected").preset.config
        fix.fake.transformOnSave = { cfg -> if (cfg.toString().contains("-2.5")) uncorrected else cfg }
        assertThrows(Exception::class.java) { flow().run(req()) }
        // Uncorrected is first in the set: its two plays happened, the second preset never played
        assertTrue(room.plays <= 2, "plays ${room.plays}")
    }

    @Test fun `confirmLoaded refuses a read-back of another preset or with the gain in the wrong state`() {
        val f = flow()
        val harman = fix.entry("Harman"); val warm = fix.entry("Warm")
        f.confirmLoaded(harman, harman.preset.config, null)   // the preset itself: fine
        assertThrows(PresetNotConfirmedException::class.java) { f.confirmLoaded(harman, warm.preset.config, null) }
        val withGainOn = fix.presetConfig(-2.5, gain = -1.0, gainOn = true)
        assertThrows(PresetNotConfirmedException::class.java) { f.confirmLoaded(harman, withGainOn, null) }   // gain should be off
        f.confirmLoaded(harman, withGainOn, -1.0)
        assertThrows(PresetNotConfirmedException::class.java) { f.confirmLoaded(harman, withGainOn, -2.0) }   // wrong gain
    }

    // ---- a room where presets really differ

    @Test fun `presets that really differ give matching gains and the predicted and measured changes agree`() {
        val r = flow().run(req(spl = SplScale.estimate(-10.0)))
        assertTrue(r.matched)
        assertEquals("Uncorrected", r.trustReferenceName)
        for (row in r.rows) {
            assertEquals(row.predictedChangeDb, row.measuredChangeDb, 0.3, row.curve)
            assertTrue(row.signalDbfs.isFinite() && row.signalDbfs < -20, "signal ${row.signalDbfs}")
            assertEquals(row.signalDbfs + 104.0, row.splDb!!, 1e-6)   // 94 - (-10) = 104 dB offset
            assertTrue(row.minSnrDb >= LevelMatchFlow.MIN_SNR_DB)
        }
        assertEquals(-2.5, r.rows.first { it.curve == "Harman" }.predictedChangeDb, 1e-6)
        assertEquals(1.2, r.rows.first { it.curve == "Warm" }.predictedChangeDb, 1e-6)
        assertEquals(-2.5, r.rows.first { it.curve == "Uncorrected" }.gainDb, 0.2)
    }

    @Test fun `the per-preset record carries the new fields through the session file`() {
        val r = flow().run(req(spl = SplScale.estimate(-10.0)))
        val rec = r.toRecord(saved = true, savedAtMs = 5L)
        val json = ComparisonJson.levelMatch(rec)
        val back = mutableListOf<LevelMatchRecord>()
        ComparisonJson.read(kotlinx.serialization.json.buildJsonObject { put("level_matches", kotlinx.serialization.json.JsonArray(listOf(json))) }, back, mutableListOf())
        val p = back.single().presets.first { it.name.endsWith("Harman") }
        assertEquals(-2.5, p.predictedChangeDb, 1e-6); assertTrue(p.confirmedPreset.endsWith("Harman")); assertNotNull(p.splDb)
        assertTrue(back.single().inputDevice.contains("USB Mic"))
    }

    // ---- a room that returns the same level for all presets

    @Test fun `the same level for every preset is refused, nothing is saved, and the speaker is put back`() {
        room.flatChain = true
        val presetsBefore = fix.fake.presets.toMap()
        val ex = assertThrows(LevelMatchUntrustworthyException::class.java) { flow().run(req()) }
        assertTrue(ex.message!!.contains("Levels did not change between presets, so the measurement is not trustworthy"), ex.message)
        assertEquals("Uncorrected", ex.referenceCurve)
        val harman = ex.rows.first { it.curve == "Harman" }
        assertEquals(-2.5, harman.predictedDb, 1e-6); assertEquals(0.0, harman.measuredDb, 0.2)
        assertTrue(ex.message!!.contains("predicted -2.5") && ex.message!!.contains("measured"), ex.message)
        assertEquals(6, room.plays, "only the 0 dB passes ran, no gain step")
        assertEquals(presetsBefore, fix.fake.presets.toMap())
        assertTrue(fix.liveEquals(fix.before)); assertFalse(fix.liveGainOn())
    }

    // ---- the signal

    @Test fun `a noise less than 20 dB above the room noise is refused`() {
        // 17 dB over the floor: enough for the old 15 dB limit, not for 20
        val weak = LevelRoom(fix, baseDbfs = -58.0)
        val ex = assertThrows(NoSignalException::class.java) { flow(weak).run(req()) }
        assertTrue(ex.message!!.contains("not loud enough") && ex.message!!.contains("20"), ex.message)
        assertTrue(fix.liveEquals(fix.before))
    }

    @Test fun `a clipped capture is refused`() {
        val hot = LevelRoom(fix, baseDbfs = -3.0)
        val ex = assertThrows(NoSignalException::class.java) { flow(hot).run(req()) }
        assertTrue(ex.message!!.contains("clipped"), ex.message)
    }
}
