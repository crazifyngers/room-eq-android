package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.MicDrift
import app.roomeq.android.core.analysis.SplCalibration
import app.roomeq.android.core.analysis.SplScale
import app.roomeq.android.core.target.BuiltInTargets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.sqrt
import kotlin.random.Random

/** v0.3.7: dB SPL from the Sens Factor or a meter calibration, the stores, the drift note, the session record and the export. */
class SplEngineTest {
    private val pid = "player-1"
    private val settings = SessionSettings(pid, "Speaker 1", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)

    // ---------------------------------------------------------------- the stores

    @Test fun `a meter calibration is stored per mic and cleared`() {
        val kv = InMemoryKeyValue(); val st = SplCalibrationStore(kv)
        assertNull(st.get("7001234"))
        val c = SplCalibration.of("7001234", 74.0, -38.5, 1_796_700_000_000L)
        st.put(c)
        val back = st.get("7001234")!!
        assertEquals(112.5, back.offsetDb, 1e-9); assertEquals(74.0, back.readingDb); assertEquals(-38.5, back.measuredDbfs); assertEquals(c.atMs, back.atMs)
        assertNull(st.get("other-mic"))
        assertTrue(SplScale.choose(-25.0, st.get("7001234"))!!.calibrated)
        st.clear("7001234")
        assertNull(st.get("7001234")); assertTrue(kv.keys.isEmpty())
        assertFalse(SplScale.choose(-25.0, st.get("7001234"))!!.calibrated)   // back to the estimate
        kv.put("spl_cal.bad", "{not json"); assertNull(st.get("bad"))
    }

    @Test fun `the drift store keeps sessions per mic, replaces a session's own entry and gives the note past 6 dB`() {
        val st = MicDriftStore(InMemoryKeyValue())
        fun e(k: String, n: Double, t: Long, mic: String = "7001234") = MicDrift.Entry(k, mic, "48000 Hz|usb", t, n)
        assertNull(st.recordAndCheck(e("s1", -62.0, 1)))
        assertNull(st.recordAndCheck(e("s2", -60.0, 2)))
        assertNull(st.recordAndCheck(e("s3", -64.0, 3)))
        assertEquals(MicDrift.NOTE, st.recordAndCheck(e("s4", -50.0, 4)))
        assertNull(st.recordAndCheck(e("s5", -50.0, 5, mic = "other")))   // another mic has no history
        // the same session checked again replaces its entry, and is not its own earlier session
        assertEquals(MicDrift.NOTE, st.recordAndCheck(e("s4", -49.0, 6)))
        assertEquals(4, st.entries("7001234").size)
        assertEquals(-49.0, st.entries("7001234").first { it.key == "s4" }.noiseDbfs)
        for (i in 10..50) st.record(e("x$i", -61.0, i.toLong()))
        assertEquals(MicDriftStore.KEEP, st.entries("7001234").size)
    }

    // ---------------------------------------------------------------- the session file and the export

    private fun session(spl: SplRecord?): SavedSession =
        SavedSession("20261207-100000-$pid-0001", 1_000L, 1_000L, "v0.3.7-test", 33, pid, "Speaker 1", "40", MeasureKind.RAW, SessionStatus.IN_PROGRESS, settings).also { it.spl = spl; it.levelCheck = LevelCheck(-62.0, -30.0, 0, 48_000, emptyList()) }

    @Test fun `the SPL method, offset and drift note survive the session file and are in the export`() {
        val est = SplRecord.of(SplScale.estimate(-25.014)!!, "7001234", MicDrift.NOTE)
        val back = SessionFile.decode(SessionFile.encode(session(est))).spl!!
        assertEquals("estimate_from_sens_factor", back.method); assertEquals(119.014, back.offsetDb, 1e-9)
        assertEquals(-25.014, back.sensFactorDb!!, 1e-9); assertEquals("7001234", back.micId); assertEquals(MicDrift.NOTE, back.driftNote)
        assertEquals(119.014, back.scale()!!.offsetDb, 1e-9)
        assertNull(SessionFile.decode(SessionFile.encode(session(null))).spl)    // no Sens Factor and no calibration: dBFS only

        val cal = SplRecord.of(SplScale.calibrated(SplCalibration.of("7001234", 74.0, -38.5, 1_796_700_000_000L)), "7001234")
        val s = session(cal)
        val round = SessionFile.decode(SessionFile.encode(s)).spl!!
        assertEquals("calibrated_with_spl_meter", round.method); assertEquals(112.5, round.offsetDb, 1e-9); assertEquals(1_796_700_000_000L, round.calibratedAtMs)
        assertTrue(round.scale()!!.calibrated)

        val ctx = SessionExport.Context("v0.3.7", "Test phone", "USB mic; 48 kHz", null, "Music Assistant", "u1", "u2")
        val o = Json.parseToJsonElement(SessionExport.build(ctx, s.settings, s.levelCheck, null, emptyList(), null, emptyList(), s)).jsonObject
        val spl = o["spl"]!!.jsonObject
        assertEquals("calibrated_with_spl_meter", (spl["method"] as JsonPrimitive).content); assertEquals(112.5, (spl["offset_db"] as JsonPrimitive).content.toDouble(), 1e-9)
        assertTrue((spl["dbfs_convention"] as JsonPrimitive).content.contains("-3.01"))
        assertEquals(50.5, (o["level_check"]!!.jsonObject["noise_rms_spl_db"] as JsonPrimitive).content.toDouble(), 0.05)
        val estExport = Json.parseToJsonElement(SessionExport.build(ctx, s.settings, s.levelCheck, null, emptyList(), null, emptyList(), session(est))).jsonObject["spl"]!!.jsonObject
        assertEquals("estimate_from_sens_factor", (estExport["method"] as JsonPrimitive).content); assertEquals(-25.014, (estExport["sens_factor_db"] as JsonPrimitive).content.toDouble(), 1e-9)
        assertNull(Json.parseToJsonElement(SessionExport.build(ctx, s.settings, s.levelCheck, null, emptyList(), null, emptyList(), session(null))).jsonObject["spl"])
    }

    // ---------------------------------------------------------------- the meter calibration run

    /** A mic that hears room noise at [floorDbfs], and white noise at [levelDbfs] from the moment the speaker is told to play. */
    private class Room(val levelDbfs: Double, val floorDbfs: Double = -75.0, val rate: Int = 48_000) : AudioInput, Clock, StimulusPlayer {
        override val sampleRate get() = rate
        private var now = 0L; private var sink: ((FloatArray, Int) -> Unit)? = null; private var playing = false
        private val rnd = Random(3); private var carry = 0.0
        var plays = 0; var stops = 0; var onPlay: () -> Unit = {}; var wobbleDb = 0.0
        override fun start(sink: (FloatArray, Int) -> Unit) { this.sink = sink }
        override fun stop() { sink = null }
        override fun nowMs() = now
        override fun blockTimeNanos() = now * 1_000_000L
        override fun sleep(ms: Long) {
            now += ms
            carry += rate * ms / 1000.0
            val n = carry.toInt(); carry -= n
            val s = sink ?: return
            val seconds = now / 1000
            val level = if (playing) levelDbfs + (if (seconds % 2 == 0L) wobbleDb / 2 else -wobbleDb / 2) else floorDbfs
            val amp = Math.pow(10.0, level / 20.0)
            val b = FloatArray(n) { (rnd.nextDouble(-1.0, 1.0) * amp * sqrt(3.0)).toFloat() }   // uniform: RMS = amp
            s(b, n)
        }
        override fun play(url: String) { plays++; playing = true; onPlay() }
        override fun stopAndClear() { stops++; playing = false }
    }

    private val noise = LevelNoiseSource { "https://192.0.2.7:1/s/t/${it.fileName()}?v=abc" }
    private fun flow(r: Room, vol: () -> VolumeReading = { VolumeReading(40.0, false) }) = MeterCalFlow(r, r, noise, r, VolumeReader { vol() })
    private val req = MeterCalRequest(pid, "Speaker 1", 40.0, 48_000)

    @Test fun `the run records the level of the noise and stops the speaker`() {
        val r = Room(-41.0); val m = flow(r).run(req)
        assertEquals(-41.0, m.dbfs, 0.3); assertEquals(-75.0, m.noiseDbfs, 0.5)
        assertEquals(1, r.plays); assertEquals(1, r.stops)
        // the user then types 73 on the meter: the offset is the reading minus what the mic recorded
        val c = SplCalibration.of("7001234", 73.0, m.dbfs, 1L)
        assertEquals(114.0, c.offsetDb, 0.3)
    }

    @Test fun `a muted or moved volume, a faint noise and an unsteady level end the run with the speaker stopped`() {
        val r1 = Room(-41.0); var vol = VolumeReading(40.0, false)
        r1.onPlay = { vol = VolumeReading(55.0, false) }
        val moved = assertThrows(LevelMatchVolumeMovedException::class.java) { flow(r1) { vol }.run(req) }
        assertTrue(moved.message!!.contains("changed from 40"), moved.message); assertEquals(1, r1.stops)
        assertThrows(LevelMatchVolumeMovedException::class.java) { flow(Room(-41.0)) { VolumeReading(40.0, true) }.run(req) }
        val r2 = Room(-70.0)
        assertTrue(assertThrows(NoSignalException::class.java) { flow(r2).run(req) }.message!!.contains("not loud enough")); assertEquals(1, r2.stops)
        val r3 = Room(-41.0); r3.wobbleDb = 6.0
        assertTrue(assertThrows(NoSignalException::class.java) { flow(r3).run(req) }.message!!.contains("not steady")); assertEquals(1, r3.stops)
    }

    @Test fun `stopping ends the run, stops the speaker and stores nothing`() {
        val r = Room(-41.0); val f = flow(r)
        r.onPlay = { f.cancel() }
        assertThrows(MeterCalCancelled::class.java) { f.run(req) }
        assertEquals(1, r.stops)
    }

    @Test fun `the noise band is where C-weighting is flat`() {
        assertEquals(100.0, MeterCalRequest.BAND_LOW_HZ); assertEquals(5_000.0, MeterCalRequest.BAND_HIGH_HZ)
    }
}
