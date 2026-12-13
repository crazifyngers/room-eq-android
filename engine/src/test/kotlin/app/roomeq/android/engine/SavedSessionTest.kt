package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.core.analysis.FrequencyResponse
import app.roomeq.android.core.analysis.LogGrid
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.analysis.SpotAverage
import app.roomeq.android.core.analysis.SweepResult
import app.roomeq.android.core.fit.ApoExport
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.EqCurve
import app.roomeq.android.core.fit.FitConfig
import app.roomeq.android.core.fit.PeqFitter
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.core.target.LegacyNames
import app.roomeq.android.core.target.TargetLevel
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.MaClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Saved sessions: save, reload, re-fit, stale guard, files, settings. No capture and no live Music Assistant. */
class SavedSessionTest {
    private val pid = "up_test1"
    private val grid = LogGrid.forSampleRate(48_000)

    private fun resonance(f: Double, f0: Double, db: Double, q: Double): Double {
        val x = q * (f / f0 - f0 / f)
        val g = 10.0.pow(db / 20.0)
        return 20 * log10(sqrt((g * g + x * x) / (1 + x * x)))
    }

    /** A room with a 48 Hz mode, a 120 Hz mode, a 2.4 kHz dip and a rolled-off bottom; [shift] moves the features a little per position. */
    private fun room(shift: Double, extra: (Double) -> Double = { 0.0 }): DoubleArray = DoubleArray(grid.size) { i ->
        val f = grid[i]
        -30.0 + resonance(f, 48.0 * (1 + 0.03 * shift), 9.0, 6.0) + resonance(f, 120.0, 5.0, 4.0) +
            resonance(f, 2400.0 * (1 - 0.02 * shift), -4.0, 3.0) - 10 * log10(1 + (30.0 / f).pow(4)) + extra(f) +
            0.25 * sin(7.3 * Math.log(f) + shift)
    }

    private fun spot(name: String, mlp: Boolean, shift: Double, extra: (Double) -> Double = { 0.0 }): PositionResult {
        val base = room(shift, extra)
        val sweeps = (0 until 3).map { k ->
            val l = DoubleArray(base.size) { base[it] + 0.15 * sin(3.1 * Math.log(grid[it]) + k + shift) }
            SweepResult(FrequencyResponse(grid, l, DoubleArray(grid.size) { 40.0 }), 48_000, 0, 0.3, 100)
        }
        val sp = SpotAverage.average(sweeps)
        return PositionResult(
            name, mlp, MeasureMode.SWEEP_SPOTS, sp.response, sweeps.map { it.response }, sp, sp.warnings,
            -12.0, 0, -70.0, -30.0, 42L,
        )
    }

    private fun positions(n: Int = 3) = (0 until n).map { spot("Spot ${it + 1}${if (it == 0) " (MLP)" else ""}", it == 0, it.toDouble()) }

    private val flat = SessionSettings(pid, "Living Room", BuiltInTargets.FLAT, combineMode = CombineMode.SEAT)
    private val harman = SessionSettings(pid, "Living Room", BuiltInTargets.harman2013(48_000.0), combineMode = CombineMode.ROOM)

    private fun newSession(kind: MeasureKind = MeasureKind.RAW, positions: List<PositionResult> = positions(), s: SessionSettings = flat) =
        SavedSession(
            "20261203-101500-$pid-0001", 1_000L, 1_000L, "v0.2.3-test", 5, pid, "Living Room", "35%", kind, SessionStatus.IN_PROGRESS, s,
            dspDuring = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP), ourIndexDuring = null,
        ).also { it.positions += positions }

    private fun same(a: FitOutcome, b: FitOutcome) {
        assertEquals(a.bands, b.bands)
        assertEquals(a.summedEqMaxDb, b.summedEqMaxDb)
        assertEquals(a.residualRmsDb, b.residualRmsDb)
        assertEquals(a.residualMaxDb, b.residualMaxDb)
        assertEquals(a.residualMinDb, b.residualMinDb)
        assertEquals(a.apo, b.apo)
        assertArrayEquals(a.targetDb, b.targetDb)
        assertArrayEquals(a.predictedDb, b.predictedDb)
        assertArrayEquals(a.smoothedDb, b.smoothedDb)
    }

    // ------------------------------------------------------------ load validation

    private fun sessionWithFit(dir: File): String {
        val pos = positions(); val s = newSession(positions = pos)
        val rec = SessionRecorder(FileSessionStore(dir), s)
        rec.addFit(FitParams(flat, listOf(0, 1, 2)), SessionMath.fit(SessionMath.combine(pos, flat), flat, null))
        return SessionFile.encode(s)
    }

    @Test fun `a session file with an unusable eq_rate_hz fails cleanly`() {
        val text = SessionFile.encode(newSession())
        val rx = Regex("\"eq_rate_hz\"\\s*:\\s*[^,}\\s]+")
        assertTrue(rx.containsMatchIn(text))
        for (bad in listOf("0", "-48000.0", "\"NaN\"", "1e9", "4000", "\"abc\"")) {
            val e = assertThrows(SessionFileException::class.java, { SessionFile.decode(text.replace(rx, "\"eq_rate_hz\":$bad")) }, bad)
            assertTrue(e.message!!.contains("eq_rate_hz"), "$bad: ${e.message}")
        }
        assertEquals(96_000.0, SessionFile.decode(text.replace(rx, "\"eq_rate_hz\":96000.0")).settings.eqRateHz)
    }

    @Test fun `a band that cannot be read fails cleanly with a message that names the band`(@TempDir dir: File) {
        val text = sessionWithFit(dir)
        assertTrue(Regex("\"gain\"\\s*:").containsMatchIn(text), "the fit has bands")
        fun bad(what: String, t: String) {
            val e = assertThrows(SessionFileException::class.java, { SessionFile.decode(t) }, what)
            assertTrue(e.message!!.contains("Band"), "$what: ${e.message}")
        }
        bad("null gain", text.replace(Regex("\"gain\"\\s*:\\s*[^,}\\s]+"), "\"gain\":null"))
        bad("unknown type", text.replace(Regex("\"type\"\\s*:\\s*\"(peak|low_shelf|high_shelf)\""), "\"type\":\"bogus\""))
        bad("missing q", text.replace(Regex("\"q\"\\s*:\\s*[^,}\\s]+,?"), ""))
        bad("above half the rate", text.replace(Regex("\"f\"\\s*:\\s*[0-9][^,}\\s]*"), "\"f\":30000.0"))
    }

    // ------------------------------------------------------------ save, reload, re-fit

    @Test fun `a reloaded session re-fits with another curve exactly like a fresh fit of the same data`(@TempDir dir: File) {
        val pos = positions()
        val s = newSession(positions = pos)
        val store = FileSessionStore(dir)
        val rec = SessionRecorder(store, s)
        val p1 = FitParams(flat, listOf(0, 1, 2))
        val first = SessionMath.fit(SessionMath.combine(pos, flat), flat, null)
        rec.addFit(p1, first)
        rec.end(listOf("12:00:00 test"))

        val back = store.load(s.id)!!
        assertEquals(3, back.positions.size)
        assertEquals(3, back.positions[0].sweeps.size)
        assertArrayEquals(pos[0].sweeps[1].levelDb, back.positions[0].sweeps[1].levelDb, "full-resolution sweep curve survives exactly")
        assertEquals(grid.size, back.positions[2].response.freqHz.size)

        val p2 = FitParams(harman, listOf(0, 1, 2))
        val retuned = Retune.fit(back, p2)
        val fresh = SessionMath.fit(SessionMath.combine(pos, harman), harman, null)
        same(fresh, retuned)
        assertTrue(retuned.bands != first.bands, "another curve gives another EQ")
        assertTrue(retuned.summedEqMaxDb <= 0.0)

        // the stored first fit shows again without fitting, and equals what was shown when it was made
        same(first, Retune.show(back, back.fits[0]))
    }

    @Test fun `v0_2_4 chosen and best options, the N table and the applied option survive the file`(@TempDir dir: File) {
        val pos = positions()
        val s = newSession(positions = pos)
        val store = FileSessionStore(dir)
        val rec = SessionRecorder(store, s)
        val o = SessionMath.fit(SessionMath.combine(pos, flat), flat, null)
        val stored = rec.addFit(FitParams(flat, listOf(0, 1, 2)), o)
        rec.event(SavedSession.EVENT_APPLY, stored.id, "applied", SessionMath.OPTION_ACCURATE)
        val back = store.load(s.id)!!
        val f = back.fits[0]
        assertEquals(SessionMath.OPTION_TIGHT, f.option)
        assertEquals(o.structureLabel, f.structureLabel)
        assertEquals(o.weightedRmsDb, f.weightedRmsDb)
        assertEquals(o.searchTable.map { it.n to it.weightedRmsDb }, f.table.map { it.n to it.weightedRmsDb })
        assertEquals(o.alternatives.map { it.bands }, f.alternatives.map { it.bands })
        assertEquals(3, o.alternatives.size + 1)
        assertEquals(SessionMath.OPTION_ACCURATE, back.events.last().option)
        // shown again without fitting: both options rebuild to what was shown
        val shown = Retune.show(back, f)
        same(o, shown)
        o.alternatives.forEachIndexed { i, a -> same(a, shown.alternatives[i]) }
        // re-fitting the reloaded session uses the v0.2.4 search
        same(o, Retune.fit(back, FitParams(flat, listOf(0, 1, 2))))
    }

    @Test fun `a v0_2_3 session without the new settings reads with the defaults`() {
        val s = newSession()
        val text = SessionFile.encode(s)
        val old = listOf("allow_low_shelf", "allow_high_shelf", "shelf_max_cut_db", "shelf_max_boost_db", "narrow_bass", "rms_tolerance_db")
            .fold(text) { t, k -> t.replace(Regex(",\"$k\":[^,}]+"), "") }
        assertTrue("narrow_bass" !in old)
        val back = SessionFile.decode(old).settings
        assertEquals(true, back.allowLowShelf); assertEquals(true, back.allowHighShelf); assertEquals(true, back.narrowBass)
        assertEquals(15.0, back.shelfMaxCutDb); assertEquals(3.0, back.shelfMaxBoostDb); assertEquals(0.3, back.rmsToleranceDb)
        // and the new settings round-trip
        val custom = flat.copy(allowLowShelf = false, narrowBass = false, rmsToleranceDb = 0.7, shelfMaxCutDb = 6.0, shelfMaxBoostDb = 1.0)
        val r = SessionFile.decode(SessionFile.encode(newSession(s = custom))).settings
        assertEquals(false, r.allowLowShelf); assertEquals(false, r.narrowBass); assertEquals(0.7, r.rmsToleranceDb); assertEquals(6.0, r.shelfMaxCutDb); assertEquals(1.0, r.shelfMaxBoostDb)
        assertThrows(IllegalArgumentException::class.java) { flat.copy(rmsToleranceDb = 1.1) }
    }

    @Test fun `positions can be left out and the weighting changed`(@TempDir dir: File) {
        val pos = positions(4)
        val s = newSession(positions = pos)
        val sub = FitParams(flat.copy(combineMode = CombineMode.ROOM), listOf(0, 2))
        val got = Retune.fit(s, sub)
        val fresh = SessionMath.fit(SessionMath.combine(listOf(pos[0], pos[2]), sub.settings), sub.settings, null)
        same(fresh, got)
        assertEquals(2, got.usedPositionCount)
        assertThrows(IllegalArgumentException::class.java) { Retune.fit(s, FitParams(flat, emptyList())) }
    }

    @Test fun `a refine session re-fits with the EQ that was on during the measurement`(@TempDir dir: File) {
        val raw = positions()
        val firstFit = SessionMath.fit(SessionMath.combine(raw, flat), flat, null)
        val eq = EqCurve.sumDb(firstFit.bands, grid, 48_000.0)
        // the refine measurement: the same room with our first EQ on
        val withEq = raw.map { p ->
            val l = DoubleArray(grid.size) { p.response.levelDb[it] + eq[it] }
            PositionResult(p.name, p.isMlp, p.mode, FrequencyResponse(grid, l), emptyList(), null, emptyList(), -12.0, 0, -70.0, -30.0, 40L)
        }
        val s = newSession(MeasureKind.REFINE, withEq)
        s.currentBands = firstFit.bands
        val store = FileSessionStore(dir)
        store.save(s)
        val back = store.load(s.id)!!
        assertEquals(firstFit.bands, back.currentBands)
        val p = FitParams(flat, listOf(0, 1, 2))
        val got = Retune.fit(back, p)
        val fresh = SessionMath.refine(SessionMath.combine(withEq, flat), flat, null, firstFit.bands)
        same(fresh, got)
        assertEquals(MeasureKind.REFINE, got.kind)
        assertEquals(firstFit.bands, got.previousBands)
        assertTrue(got.summedEqMaxDb <= 0.0)
        // a refine session without that record cannot be re-fitted (and says so)
        val broken = newSession(MeasureKind.REFINE, withEq)
        assertTrue(assertThrows(IllegalStateException::class.java) { Retune.fit(broken, p) }.message!!.contains("fit that was on"))
    }

    @Test fun `a session stops partway and is still saved, nothing is written before the first position`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        val s = newSession(positions = emptyList())
        val rec = SessionRecorder(store, s, now = { 5_000L })
        rec.update { it.volumeText = "40%" }
        assertTrue(store.list().isEmpty(), "no position yet: nothing saved")
        rec.addPosition(spot("Spot 1 (MLP)", true, 0.0))
        val l = store.list()
        assertEquals(1, l.size)
        assertEquals(SessionStatus.IN_PROGRESS, l[0].status)
        assertEquals(1, l[0].positions)
        assertEquals("Living Room", l[0].speakerName)
        assertEquals(5_000L, l[0].updatedAtMs)
        rec.event(SavedSession.EVENT_APPLY, "fit-1", "applied 5 bands")
        assertTrue(store.list()[0].applied)
        rec.event(SavedSession.EVENT_UNDO, null, "undo")
        assertFalse(store.list()[0].applied, "undone")
        rec.end(listOf("x"))
        assertEquals(SessionStatus.ENDED, store.list()[0].status)
        rec.removeLastPosition()
        assertTrue(store.list().isEmpty(), "a session with no position left is not kept")
    }

    @Test fun `the list is newest first`(@TempDir dir: File) {
        val store = FileSessionStore(dir)
        listOf(300L to "a", 100L to "b", 200L to "c").forEach { (t, n) ->
            store.save(SavedSession("s-$n", t, t, "v", 5, pid, n, "?", MeasureKind.RAW, SessionStatus.ENDED, flat).also { it.positions += spot("Spot 1", true, 0.0) })
        }
        assertEquals(listOf("a", "c", "b"), store.list().map { it.speakerName })
    }

    // ------------------------------------------------------------ files

    // ------------------------------------------------------------ v0.2.7 fit progress, logging, duration

    @Test fun `a fit writes fit started, progress lines and fit finished with its duration to the log`() {
        val pos = positions()
        val log = EventLog()
        val run = FitRun(log, flat, pos.size, logEveryMs = 0)
        run.started()
        val o = SessionMath.fit(SessionMath.combine(pos, flat), flat, null, run.control, run.onProgress)
        run.finished(o)
        val lines = log.lines
        assertTrue(lines.first().contains("fit started: 3 spots, up to 10 filters, no time limit"), lines.first())
        assertTrue(lines.any { it.contains("fit progress: Fitting: ") && it.contains(" of 10 filters") }, lines.joinToString("\n"))
        assertTrue(lines.any { it.contains("fit progress: Fitting: ") && it.contains("widening filter") }, "no widening line")
        val fin = lines.last { it.contains("fit finished") }
        // v0.3.1: the last line is the timing for comparing phone runs
        assertTrue(lines.last().contains("perf: fit ") && lines.last().contains("cores, search thread peq-fit (java priority 5"), lines.last())
        assertTrue(Regex("fit finished in \\d+:\\d\\d \\(\\d+\u00A0ms of search\\)").containsMatchIn(fin), fin)
        assertTrue(o.durationMs > 0)
        assertNull(o.stoppedEarly)
    }

    @Test fun `the time limit shows in the fit started line, and the buttons are logged`() {
        val log = EventLog()
        val run = FitRun(log, flat.copy(fitTimeLimitSec = 30), 3)
        run.started(); run.useBestSoFar(); run.useBestSoFar(); run.cancel()
        val t = log.lines.joinToString("\n")
        assertTrue(t.contains("time limit 30\u00A0s"), t)
        assertEquals(1, Regex("Use the fit so far pressed").findAll(t).count(), "pressing twice logs once")
        assertTrue(t.contains("fit stopped at 0:0") && t.contains("measurement is kept"), t)
        assertTrue(run.control.cancelled)
    }

    @Test fun `a fit ended early says so, and duration_ms and the note survive the file`(@TempDir dir: File) {
        val pos = positions()
        val s = newSession(positions = pos)
        val store = FileSessionStore(dir)
        val rec = SessionRecorder(store, s)
        val run = FitRun(EventLog(), flat, pos.size)
        run.control.finishNow()
        val o = SessionMath.fit(SessionMath.combine(pos, flat), flat, null, run.control, run.onProgress)
        assertNotNull(o.stoppedEarly)
        assertTrue(o.stoppedEarly!!.startsWith("Stopped early: searched up to "), o.stoppedEarly)
        assertTrue(o.alternatives.all { it.stoppedEarly == o.stoppedEarly })
        rec.addFit(FitParams(flat, listOf(0, 1, 2)), o)
        val text = store.text(s.id)!!
        val fits = V3Compat.asV3Object(text)["fits"]!!.jsonArray
        val f0 = fits[0].jsonObject
        assertEquals(o.durationMs, (f0["duration_ms"] as JsonPrimitive).content.toLong())
        assertTrue(o.durationMs >= 0)
        assertEquals(o.stoppedEarly, (f0["stopped_early"] as JsonPrimitive).content)
        val back = store.load(s.id)!!.fits[0]
        assertEquals(o.durationMs, back.durationMs)
        assertEquals(o.stoppedEarly, back.stoppedEarly)
        // shown again from the file, the note is still there
        assertEquals(o.stoppedEarly, Retune.show(store.load(s.id)!!, back).stoppedEarly)
    }

    @Test fun `every fit in the file carries duration_ms, and the time limit setting round-trips and defaults to off`(@TempDir dir: File) {
        val pos = positions()
        val s = newSession(positions = pos, s = flat.copy(fitTimeLimitSec = 45))
        val store = FileSessionStore(dir)
        val rec = SessionRecorder(store, s)
        val o = SessionMath.fit(SessionMath.combine(pos, s.settings), s.settings, null)
        rec.addFit(FitParams(s.settings, listOf(0, 1, 2)), o)
        rec.addFit(FitParams(s.settings, listOf(0, 1)), SessionMath.fit(SessionMath.combine(pos.take(2), s.settings), s.settings, null))
        val fits = V3Compat.asV3Object(store.text(s.id)!!)["fits"]!!.jsonArray
        assertEquals(2, fits.size)
        assertTrue(fits.all { (it.jsonObject["duration_ms"] as JsonPrimitive).content.toLong() > 0 })
        assertEquals(45, store.load(s.id)!!.settings.fitTimeLimitSec)
        assertNull(SessionFile.decode(SessionFile.encode(newSession())).settings.fitTimeLimitSec)
    }

    @Test fun `export then import round-trips, on another phone and twice`(@TempDir d1: File, @TempDir d2: File) {
        val pos = positions()
        val s = newSession(positions = pos, s = harman.copy(flatnessDb = 2.0, levelOffsetDb = 1.5, alignLowHz = 200.0, alignHighHz = 2000.0, smoothingScale = 2.0, maxFilters = 7))
        s.cal = SavedCal("UMM-6_0000000_90deg.txt", listOf("Sens Factor =-19.975dB, SERNO: 0000000"), doubleArrayOf(20.0, 1000.0, 20000.0), doubleArrayOf(-1.0, 0.0, 2.0), -19.975)
        s.levelCheck = LevelCheck(-70.5, -20.0, 0, 48_000, listOf("w"))
        s.volumeText = "35%"; s.phone = "Pixel"; s.captureInfo = "usb"; s.maServer = "ma"
        s.stimuliSha256 = mapOf(StimulusSpec.SWEEP_FILE to "aa".repeat(32), StimulusSpec.PINK_FILE to "bb".repeat(32))
        val fit = Retune.fit(s, FitParams(s.settings, listOf(0, 1, 2)))
        val s1 = FileSessionStore(d1)
        val rec = SessionRecorder(s1, s)
        rec.addFit(FitParams(s.settings, listOf(0, 1, 2)), fit)
        rec.event(SavedSession.EVENT_APPLY, "fit-1", "applied")
        rec.event(SavedSession.EVENT_STALE, "fit-1", "applied anyway")
        rec.end(listOf("a", "b"))

        val text = s1.text(s.id)!!
        val s2 = FileSessionStore(d2)
        val (imp, had) = s2.import(text)
        assertFalse(had)
        assertTrue(imp.imported)
        val again = s2.load(s.id)!!
        assertEquals("UMM-6_0000000_90deg.txt", again.cal!!.name)
        assertArrayEquals(s.cal!!.db, again.cal!!.db)
        assertEquals(s.stimuliSha256, again.stimuliSha256)   // v0.3.0: which exact files were played
        assertEquals(1.5, again.settings.levelOffsetDb)
        assertEquals(2.0, again.settings.flatnessDb)
        assertEquals(2.0, again.settings.smoothingScale)
        assertEquals(listOf("a", "b"), again.log)
        assertEquals(2, again.events.size)
        assertEquals(SavedSession.EVENT_STALE, again.events[1].type)
        assertEquals(s.dspDuring, again.dspDuring)
        assertEquals(s.levelCheck!!.warnings, again.levelCheck!!.warnings)
        assertEquals("35%", again.volumeText)
        for (i in pos.indices) {
            assertArrayEquals(pos[i].response.levelDb, again.positions[i].response.levelDb)
            assertArrayEquals(pos[i].response.snrDb, again.positions[i].response.snrDb)
            assertEquals(pos[i].spot!!.usedIndices, again.positions[i].spot!!.usedIndices)
            assertEquals(pos[i].spot!!.flags, again.positions[i].spot!!.flags)
        }
        // a fit of the imported copy equals a fit of the original
        same(Retune.fit(s, FitParams(s.settings, listOf(0, 1, 2))), Retune.fit(again, FitParams(again.settings, listOf(0, 1, 2))))
        // encoding what was decoded gives the same text
        assertEquals(SessionFile.encode(imp), SessionFile.encode(SessionFile.decode(SessionFile.encode(imp))))
        // importing again does not store a second copy
        val (_, had2) = s2.import(text)
        assertTrue(had2)
        assertEquals(1, s2.list().size)
    }

    @Test fun `NaN and sentinel values survive the file`() {
        val s = newSession()
        s.fits += StoredFit("fit-1", 1, MeasureKind.RAW, FitParams(flat, listOf(0)), emptyList(), emptyList(), -0.0, Double.NaN, Double.NaN, 0.0, 0.0, 0.0, emptyList(), emptyList(), "", false)
        val back = SessionFile.decode(SessionFile.encode(s))
        assertTrue(back.fits[0].fitLowHz.isNaN())
    }

    @Test fun `the old room-eq-session-1 export is refused with the low-resolution message`() {
        val p = positions()
        val fit = SessionMath.fit(SessionMath.combine(p, flat), flat, null)
        val made = SessionExport.build(
            SessionExport.Context("v0.2.2", "phone", "usb", null, "ma", "https://x/sweep", "https://x/pink"), flat, null, null, p, fit, emptyList(),
        )
        // an export of today with no saved session says so; the old export is the same file without that marker
        assertEquals(SessionFile.NO_SESSION_MESSAGE, assertThrows(SessionFileException::class.java) { SessionFile.decode(made) }.message)
        val old = kotlinx.serialization.json.JsonObject(kotlinx.serialization.json.Json.parseToJsonElement(made).let { it as kotlinx.serialization.json.JsonObject } - SessionFile.EXPORT_NO_SESSION_KEY).toString()
        assertTrue(old.contains("room-eq-session-1"))
        val e = assertThrows(SessionFileException::class.java) { SessionFile.decode(old) }
        assertTrue(e.message!!.contains("low-resolution (1/12-oct)"), e.message)
        assertTrue(e.message!!.contains("Measure again to fit"))
        assertThrows(SessionFileException::class.java) { SessionFile.decode("not json at all") }
        assertThrows(SessionFileException::class.java) { SessionFile.decode("{\"format\":\"room-eq-session-9\"}") }
        assertThrows(SessionFileException::class.java) { SessionFile.decode("{}") }
        // an old export is not listed or imported by the store either
        val dir = createTempDirectory()
        assertThrows(SessionFileException::class.java) { FileSessionStore(dir).import(old) }
        assertTrue(FileSessionStore(dir).list().isEmpty())
    }

    @Test fun `a file whose id would leave the sessions folder is refused`(@TempDir dir: File) {
        val s = newSession()
        val evil = SessionFile.encode(s).replace("\"id\":\"${s.id}\"", "\"id\":\"../../evil\"")
        assertTrue(evil.contains("../../evil"))
        assertThrows(SessionFileException::class.java) { FileSessionStore(dir).import(evil) }
    }

    private fun createTempDirectory() = java.nio.file.Files.createTempDirectory("rq").toFile()

    // ------------------------------------------------------------ fit settings

    @Test fun `default settings give exactly the core search result of v0_2_4`() {
        // v0.2.4 changed the fitter on purpose (user request: REW shelf rule + fewest filters), so the reference is now the core
        // search with default settings; v0.2.2's greedy PeqFitter.fit is kept in core but no longer used by the app.
        val pos = positions()
        val c = SessionMath.combine(pos, flat)
        val now = SessionMath.fit(c, flat, null)
        val f = c.freqHz
        val sm = SessionMath.smoother.smooth(f, c.levelDb)
        val target = TargetLevel.alignedTargetDb(f, sm, flat.target)
        val ref = PeqFitter(FitConfig(sampleRate = 48_000.0, maxFilters = flat.maxFilters), SessionMath.smoother).search(f, c.levelDb, target, SessionMath.effectiveRange(null, flat.highPass, f, c.levelDb))
        assertEquals(ref.chosen.bands, now.bands)
        assertEquals(ref.chosen.result.residualRmsDb, now.residualRmsDb)
        assertEquals(SessionMath.OPTION_TIGHT, now.option)
        assertEquals(ref.best.bands, now.choice(SessionMath.OPTION_ACCURATE)!!.bands)
        assertEquals(ref.chosenGoal.bands, now.choice(SessionMath.OPTION_GOAL)!!.bands)
        assertTrue(now.searchTable.isNotEmpty())
        assertArrayEquals(target, now.targetDb)
        assertEquals(1.5, now.flatnessDb)
        assertEquals(0.0, now.manualOffsetDb)
        assertEquals(300.0, now.alignLowHz); assertEquals(3000.0, now.alignHighHz)
    }

    @Test fun `flatness target changes the fit and the summed EQ stays at or below 0 dB`() {
        val c = SessionMath.combine(positions(), flat)
        val tight = SessionMath.fit(c, flat.copy(flatnessDb = 0.5), null)
        val dflt = SessionMath.fit(c, flat, null)
        val loose = SessionMath.fit(c, flat.copy(flatnessDb = 3.0), null)
        println("flatness 0.5: ${tight.bands.size} filters rms %.2f | 1.5: ${dflt.bands.size} rms %.2f | 3.0: ${loose.bands.size} rms %.2f".format(tight.residualRmsDb, dflt.residualRmsDb, loose.residualRmsDb))
        // v0.2.4: the goal only limits where filters may be added; the search then picks the fewest within tolerance.
        assertTrue(tight.searchTable.size >= dflt.searchTable.size && dflt.searchTable.size >= loose.searchTable.size, "a tighter goal tries at least as many filters")
        assertTrue(tight.bands.size >= loose.bands.size, "a tighter goal never uses fewer filters")
        listOf(tight, dflt, loose).forEach { assertTrue(it.summedEqMaxDb <= 0.0); assertTrue(EqCurve.maxSummedDb(it.bands, 48_000.0) <= 0.0) }
        assertEquals(0.5, tight.flatnessDb); assertEquals(3.0, loose.flatnessDb)
        assertThrows(IllegalArgumentException::class.java) { flat.copy(flatnessDb = 0.4) }
        assertThrows(IllegalArgumentException::class.java) { flat.copy(flatnessDb = 3.1) }
    }

    @Test fun `max filters is still an upper limit`() {
        val c = SessionMath.combine(positions(), flat)
        val r = SessionMath.fit(c, flat.copy(maxFilters = 3, flatnessDb = 0.5), null)
        assertTrue(r.bands.size <= 3)
        assertTrue(r.summedEqMaxDb <= 0.0)
    }

    @Test fun `level offset and alignment range move the 0 dB line`() {
        val c = SessionMath.combine(positions(), flat)
        val base = SessionMath.fit(c, flat, null)
        val up = SessionMath.fit(c, flat.copy(levelOffsetDb = 3.0), null)
        assertEquals(base.targetLevelDb + 3.0, up.targetLevelDb, 1e-9)
        for (i in base.targetDb.indices) assertEquals(base.targetDb[i] + 3.0, up.targetDb[i], 1e-9)
        assertEquals(base.alignShiftDb, up.alignShiftDb, 0.0)
        assertEquals(3.0, up.manualOffsetDb)
        assertTrue(up.summedEqMaxDb <= 0.0)
        val wide = SessionMath.fit(c, flat.copy(alignLowHz = 100.0, alignHighHz = 8000.0), null)
        assertTrue(Math.abs(wide.alignShiftDb - base.alignShiftDb) > 0.05, "another range sets another level")
        assertEquals(100.0, wide.alignLowHz)
        // the shown level is the mean of the aligned target over the range, and the text says how it was set
        val mean = TargetLevel.meanDb(base.freqHz, base.targetDb, 300.0, 3000.0)
        assertEquals(mean, base.targetLevelDb, 1e-12)
        assertTrue(base.levelDescription().contains("300\u00A0Hz to 3\u00A0kHz"), base.levelDescription())
        assertTrue(up.levelDescription().contains("+3.0\u00A0dB manual offset"))
        assertThrows(IllegalArgumentException::class.java) { flat.copy(alignLowHz = 1000.0, alignHighHz = 1200.0) }
        assertThrows(IllegalArgumentException::class.java) { flat.copy(levelOffsetDb = 20.0) }
    }

    @Test fun `smoothing scale changes the smoothing and 1 is the standard one`() {
        val c = SessionMath.combine(positions(), flat)
        val a = SessionMath.fit(c, flat, null)
        val b = SessionMath.fit(c, flat.copy(smoothingScale = 1.0), null)
        same(a, b)
        val wide = SessionMath.fit(c, flat.copy(smoothingScale = 3.0), null)
        assertTrue(!wide.smoothedDb.contentEquals(a.smoothedDb))
        assertTrue(wide.summedEqMaxDb <= 0.0)
    }

    // ------------------------------------------------------------ small fixes

    @Test fun `a fit from one position warns, from several does not`() {
        val pos = positions()
        val one = SessionMath.fit(SessionMath.combine(listOf(pos[0]), flat), flat, null)
        assertEquals(listOf("This fit is from 1 spot only: measure 3 to 5 spots for a result that holds across the room."), one.warnings)
        assertEquals(1, one.usedPositionCount)
        val three = SessionMath.fit(SessionMath.combine(pos, flat), flat, null)
        assertTrue(three.warnings.isEmpty())
        val txt = SessionExport.build(
            SessionExport.Context("v0.2.3", "p", "c", null, "m", "u", "u"), flat, null, null, listOf(pos[0]), one, emptyList(),
        )
        assertTrue(txt.contains("This fit is from 1 spot only: measure 3 to 5 spots for a result that holds across the room."))
        assertTrue(txt.contains("\"target_level\""))
        assertTrue(txt.contains("\"flatness_db\""))
        // also through a saved session
        val s = newSession(positions = pos)
        assertEquals(1, Retune.fit(s, FitParams(flat, listOf(1))).warnings.size)
    }

    @Test fun `the calibration file name is the real name and an opaque picker id is not passed off as one`() {
        assertEquals("UMM-6_0000000_90deg.txt", CalNames.pick("UMM-6_0000000_90deg.txt", "msf:2128"))
        assertEquals("msf:2128", CalNames.pick(null, "msf:2128"))
        assertEquals("a.txt", CalNames.pick(null, "primary:Download/a.txt"))
        assertTrue(CalNames.isOpaque("msf:2128")); assertTrue(CalNames.isOpaque("1000012345")); assertFalse(CalNames.isOpaque("mic cal.txt"))
        assertEquals("UMM-6_0000000_90deg.txt", CalNames.shown("UMM-6_0000000_90deg.txt", "Sens Factor"))
        val shown = CalNames.shown("msf:2128", "Sens Factor =-19.975dB, SERNO: 0000000")
        assertTrue(shown.contains("name not available") && shown.contains("SERNO: 0000000") && shown.contains("msf:2128"), shown)
        val s = newSession()
        s.cal = SavedCal("UMM-6_0000000_90deg.txt", emptyList(), doubleArrayOf(20.0, 20000.0), doubleArrayOf(0.0, 0.0), null)
        assertEquals("UMM-6_0000000_90deg.txt", SessionFile.decode(SessionFile.encode(s)).cal!!.name)
        val fit = SessionMath.fit(SessionMath.combine(positions(), flat), flat, null)
        val ex = SessionExport.build(
            SessionExport.Context("v0.2.3", "p", "c", null, "m", "u", "u", calFile = SessionExport.CalFileInfo("UMM-6_0000000_90deg.txt", "h", 3, 20.0, 20000.0, null)),
            flat, null, null, emptyList(), fit, emptyList(),
        )
        assertTrue(ex.contains("\"display_name\":\"UMM-6_0000000_90deg.txt\""))
    }

    // ------------------------------------------------------------ stale guard

    private val editor = DspEditor(InMemoryFingerprintStore())
    private val during = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
    private fun ours() = SessionMath.fit(SessionMath.combine(positions(), flat), flat, null).bands.toOurEq()
    private fun withOurs(cfg: JsonObject) = editor.withOurs(pid, cfg, ours()).updated.also { }

    private fun edit(cfg: JsonObject, f: (MutableList<kotlinx.serialization.json.JsonElement>) -> Unit): JsonObject {
        val l = cfg["filters"]!!.jsonArray.toMutableList(); f(l)
        return JsonObject(cfg.toMutableMap().apply { put("filters", JsonArray(l)) })
    }

    @Test fun `stale guard is silent when only this app's filter changed`() {
        val edE = DspEditor(InMemoryFingerprintStore())
        val e1 = edE.withOurs(pid, during, ours()); edE.commit(e1)
        val live = e1.updated
        val r = StaleGuard.check(edE, pid, during, null, live)
        assertFalse(r.stale, r.diffs.toString())
        // ours rewritten with other bands, and switched off: still silent
        val e2 = edE.withOurs(pid, live, SessionMath.fit(SessionMath.combine(positions(), flat), flat.copy(flatnessDb = 0.5), null).bands.toOurEq()); edE.commit(e2)
        val r2 = StaleGuard.check(edE, pid, during, null, e2.updated)
        assertFalse(r2.stale, r2.diffs.toString())
        val off = edE.withoutOurs(pid, e2.updated).updated
        val r3 = StaleGuard.check(edE, pid, during, null, off)
        assertFalse(r3.stale, r3.diffs.toString())
        // a refine session: stored chain has ours (index 1), live has ours with different bands
        val r4 = StaleGuard.check(edE, pid, live, 1, e2.updated)
        assertFalse(r4.stale, r4.diffs.toString())
    }

    @Test fun `stale guard fires when filter 1 changed, preamp, limiter, enabled flags or order`() {
        val edE = DspEditor(InMemoryFingerprintStore())
        val e1 = edE.withOurs(pid, during, ours()); edE.commit(e1)
        val live = e1.updated
        fun chk(cfg: JsonObject) = StaleGuard.check(edE, pid, during, null, cfg)

        val bandsChanged = edit(live) { l ->
            val f = l[0].jsonObject; val b = f["bands"]!!.jsonArray.toMutableList()
            b[2] = JsonObject(b[2].jsonObject.toMutableMap().apply { put("gain", JsonPrimitive(-5.0)) })
            l[0] = JsonObject(f.toMutableMap().apply { put("bands", JsonArray(b)) })
        }
        val r1 = chk(bandsChanged)
        assertTrue(r1.stale); assertTrue(r1.diffs.single().startsWith("filter 1 (parametric_eq)"), r1.diffs.toString()); assertTrue(r1.diffs.single().contains("bands changed"))
        val msg = r1.message("Living Room")
        assertTrue(msg.startsWith("Living Room's other EQ changed since this measurement ("), msg)
        assertTrue(msg.endsWith("); the result may be wrong. Measure again or apply anyway."), msg)

        val preamp = edit(live) { l -> l[0] = JsonObject(l[0].jsonObject.toMutableMap().apply { put("preamp", JsonPrimitive(-6.0)) }) }
        assertTrue(chk(preamp).diffs.single().contains("preamp -3.0 -> -6.0\u00A0dB"), chk(preamp).diffs.toString())

        val limiter = edit(live) { l -> l[2] = JsonObject(l[2].jsonObject.toMutableMap().apply { put("ceiling", JsonPrimitive(-3.0)) }) }
        assertTrue(chk(limiter).diffs.single().contains("safety_limiter") && chk(limiter).diffs.single().contains("ceiling"), chk(limiter).diffs.toString())

        val flagOff = edit(live) { l -> l[0] = JsonObject(l[0].jsonObject.toMutableMap().apply { put("enabled", JsonPrimitive(false)) }) }
        assertTrue(chk(flagOff).diffs.single().contains("enabled true -> false"), chk(flagOff).diffs.toString())

        val dspOff = JsonObject(live.toMutableMap().apply { put("enabled", JsonPrimitive(false)) })
        assertTrue(chk(dspOff).diffs.single().contains("DSP enabled"))

        val reordered = edit(live) { l -> val a = l[0]; l[0] = l[2]; l[2] = a }
        assertTrue(chk(reordered).stale)
        assertTrue(chk(reordered).diffs.single().contains("different order"), chk(reordered).diffs.toString())

        val removed = edit(live) { l -> l.removeAt(2) }
        assertTrue(chk(removed).diffs.single().contains("other filter(s)"))

        assertTrue(StaleGuard.check(edE, pid, null, null, live).stale, "a session without a stored chain is treated as stale")
    }

    // ------------------------------------------------------------ against the fake Music Assistant: apply from a reloaded session

    @Test fun `apply from a reloaded session through the fake server, with the stale guard`(@TempDir dir: File) {
        val fake = FakeMaServer()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room")
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.start()
        val client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        try {
            client.connect()
            val ed = DspEditor(InMemoryFingerprintStore())
            val svc = DspService(client, ed, InMemorySnapshotStore())
            val store = FileSessionStore(dir)
            val pos = positions()
            val s = newSession(positions = pos)
            s.dspDuring = fake.dsp[pid]!!
            val rec = SessionRecorder(store, s)
            rec.addFit(FitParams(flat, listOf(0, 1, 2)), SessionMath.fit(SessionMath.combine(pos, flat), flat, null))
            rec.end(emptyList())

            val back = store.load(s.id)!!
            val fit = Retune.fit(back, FitParams(harman, listOf(0, 1, 2)))
            assertNull(ApplyFlow.check(fit.bands, fit.summedEqMaxDb, 48_000.0))
            val liveBefore = client.getDsp(pid)
            assertFalse(StaleGuard.check(ed, pid, back.dspDuring, back.ourIndexDuring, liveBefore).stale, "nothing changed yet")
            val rb = ApplyFlow.apply(client.let { app.roomeq.android.ma.MaConnection.fixed(it) }, svc, ed, pid, "Living Room", fit.bands, "apply from session", 48_000.0)
            assertEquals(1, rb.filterIndex)
            assertEquals(fit.bands, rb.stored)
            assertTrue(rb.maxSummedDb <= 0.0)
            val saves = fake.commandsReceived("config/players/dsp/save")
            assertEquals(1, saves.size, "one save")
            // other filters untouched
            assertEquals(FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)["filters"]!!.jsonArray[0], client.getDsp(pid)["filters"]!!.jsonArray[0])
            // after our own write the guard is still silent ...
            assertFalse(StaleGuard.check(ed, pid, back.dspDuring, back.ourIndexDuring, client.getDsp(pid)).stale)
            // ... and fires once filter 1 is changed in Music Assistant
            val changed = edit(fake.dsp[pid]!!) { l ->
                val f = l[0].jsonObject
                l[0] = JsonObject(f.toMutableMap().apply { put("preamp", JsonPrimitive(-9.0)) })
            }
            fake.dsp[pid] = changed
            val st = StaleGuard.check(ed, pid, back.dspDuring, back.ourIndexDuring, client.getDsp(pid))
            assertTrue(st.stale); assertTrue(st.diffs.single().contains("filter 1"), st.diffs.toString())
            rec.event(SavedSession.EVENT_STALE, "fit-1", "applied anyway: " + st.diffs.joinToString("; "))
            rec.event(SavedSession.EVENT_APPLY, "fit-1", "applied ${rb.stored.size} bands")
            val reread = store.load(s.id)!!
            assertEquals(listOf(SavedSession.EVENT_STALE, SavedSession.EVENT_APPLY), reread.events.map { it.type })
            assertTrue(reread.events[0].detail.contains("filter 1"))
            assertTrue(reread.applied)
            assertNotNull(ApoExport.format(fit.bands))
        } finally { client.close(); fake.stop() }
    }

    // ------------------------------------------------------------ v0.2.8: bands run low to high frequency

    private fun freqs(l: List<Band>) = l.map { it.frequency }
    private fun ascending(l: List<Double>) = l == l.sorted()

    /** A hand-made fit whose bands are in fitter order (not sorted) with the flat curve's real numbers otherwise. */
    private val fitterOrder = listOf(
        Band(app.roomeq.android.core.fit.BandType.PEAK, 120.0, -3.0, 4.0), Band(app.roomeq.android.core.fit.BandType.PEAK, 48.0, -6.0, 6.0),
        Band(app.roomeq.android.core.fit.BandType.HIGH_SHELF, 4000.0, -1.5, 0.7), Band(app.roomeq.android.core.fit.BandType.PEAK, 2400.0, 2.0, 3.0),
        Band(app.roomeq.android.core.fit.BandType.LOW_SHELF, 90.0, 1.0, 0.7),
    )

    @Test fun `a live fit is ascending and the bands written to Music Assistant are ascending`() {
        val pos = positions()
        val fit = SessionMath.fit(SessionMath.combine(pos, flat), flat, null)
        assertTrue(fit.bands.size >= 2); assertTrue(ascending(freqs(fit.bands)), freqs(fit.bands).toString())
        assertTrue(fit.alternatives.all { ascending(freqs(it.bands)) } && fit.searchTable.all { ascending(freqs(it.bands)) })

        val fake = FakeMaServer()
        fake.players[pid] = FakeMaServer.player(pid, "Living Room"); fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP); fake.start()
        val client = MaClient(fake.url, fake.adminToken, fake.httpClient)
        try {
            client.connect()
            val ed = DspEditor(InMemoryFingerprintStore())
            val svc = DspService(client, ed, InMemorySnapshotStore())
            val conn = app.roomeq.android.ma.MaConnection.fixed(client)
            // handed bands in fitter (unsorted) order, Apply still writes low to high and the read-back accepts it
            val rb = ApplyFlow.apply(conn, svc, ed, pid, "Living Room", fitterOrder, "t", 48_000.0)
            val written = client.getDsp(pid)["filters"]!!.jsonArray[rb.filterIndex].jsonObject["bands"]!!.jsonArray.map { it.jsonObject["frequency"]!!.jsonPrimitive.content.toDouble() }
            assertEquals(listOf(48.0, 90.0, 120.0, 2400.0, 4000.0), written)
            assertEquals(fitterOrder.sortedBy { it.frequency }, rb.stored)
            // the read-back comparison treats the bands as sorted sets
            assertTrue(bandsEquivalent(fitterOrder, rb.stored))
            assertFalse(bandsEquivalent(fitterOrder, rb.stored.drop(1)))
            assertTrue(ed.locate(pid, client.getDsp(pid)) != null)
        } finally { client.close(); fake.stop() }
    }

    @Test fun `a chain an older build wrote in fitter order is still recognised as ours`() {
        val old = app.roomeq.android.ma.OurEq(fitterOrder.map { it.toEqBand() }).toFilterJson() // as v0.2.7 wrote it: unsorted
        val base = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        val chain = JsonObject(base.toMutableMap().apply { put("filters", JsonArray(base["filters"]!!.jsonArray + old)) })
        val idx = chain["filters"]!!.jsonArray.size - 1
        // a fingerprint stored by the old build: SHA over the bands in stored (fitter) order
        val store = InMemoryFingerprintStore()
        store.put(app.roomeq.android.ma.OurFingerprint(pid, idx, DspEditor.inOrderHashOf(old)))
        assertTrue(DspEditor.inOrderHashOf(old) != DspEditor.hashOf(old), "the new hash is over the sorted bands")
        assertEquals(idx, DspEditor(store).locate(pid, chain))
        // an old fingerprint at another index is found by scanning too
        val moved = app.roomeq.android.ma.InMemoryFingerprintStore().also { it.put(app.roomeq.android.ma.OurFingerprint(pid, 0, DspEditor.inOrderHashOf(old))) }
        assertEquals(idx, DspEditor(moved).locate(pid, chain))
        // a new-build fingerprint matches the same chain whatever its band order
        val fresh = InMemoryFingerprintStore().also { it.put(app.roomeq.android.ma.OurFingerprint(pid, idx, DspEditor.hashOf(old))) }
        assertEquals(idx, DspEditor(fresh).locate(pid, chain))
        // and a chain with one band changed is not ours
        val edited = JsonObject(old.toMutableMap().apply { put("bands", JsonArray(old["bands"]!!.jsonArray.drop(1))) })
        val chain2 = JsonObject(base.toMutableMap().apply { put("filters", JsonArray(base["filters"]!!.jsonArray + edited)) })
        assertNull(DspEditor(store).locate(pid, chain2))
    }

    @Test fun `the stale guard treats another filter's bands as a sorted set`() {
        val a = app.roomeq.android.ma.OurEq(fitterOrder.map { it.toEqBand() }).toFilterJson()
        val b = app.roomeq.android.ma.OurEq(fitterOrder.sortedBy { it.frequency }.map { it.toEqBand() }).toFilterJson()
        val base = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fun chain(f: JsonObject) = JsonObject(base.toMutableMap().apply { put("filters", JsonArray(listOf(f) + base["filters"]!!.jsonArray)) })
        val ed = DspEditor(InMemoryFingerprintStore())
        // the same non-ours parametric filter in another band order is not a change (a different one is)
        assertFalse(StaleGuard.check(ed, pid, chain(a), null, chain(b)).stale)
        assertTrue(StaleGuard.check(ed, pid, chain(a), null, chain(JsonObject(b.toMutableMap().apply { put("preamp", JsonPrimitive(-3.0)) }))).stale)
    }

    @Test fun `an old session file in fitter order loads sorted, and re-saves sorted`() {
        val pos = positions()
        val s = newSession(positions = pos)
        s.currentBands = fitterOrder
        val fit = SessionMath.fit(SessionMath.combine(pos, flat), flat, null)
        s.fits += Retune.toStored("fit-1", 1L, FitParams(flat, listOf(0, 1, 2)), fit)
        // an old build's file: put every bands array back into a non-ascending (reversed) order
        fun rev(e: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement = when (e) {
            is JsonObject -> JsonObject(e.mapValues { (k, v) -> if (k.endsWith("bands") && v is JsonArray) JsonArray(v.reversed()) else rev(v) })
            is JsonArray -> JsonArray(e.map { rev(it) })
            else -> e
        }
        val oldText = rev(kotlinx.serialization.json.Json.parseToJsonElement(SessionFile.encode(s))).toString()
        val back = SessionFile.decode(oldText)
        assertTrue(ascending(freqs(back.currentBands!!)), freqs(back.currentBands!!).toString())
        assertEquals(fitterOrder.sortedBy { it.frequency }, back.currentBands)
        assertTrue(back.fits.isNotEmpty() && back.fits.all { ascending(freqs(it.bands)) && ascending(freqs(it.previousBands)) })
        assertEquals(fit.bands, back.fits[0].bands)
        // what the screen shows for it
        assertTrue(ascending(freqs(Retune.show(back, back.fits[0]).bands)))
        // exports
        assertTrue(ascending(SessionExport.bands(fitterOrder).jsonArray.map { it.jsonObject["f"]!!.jsonPrimitive.content.toDouble() }))
        assertTrue(ascending(Regex("Fc ([0-9.]+) Hz").findAll(ApoExport.format(back.currentBands!!)).map { it.groupValues[1].toDouble() }.toList()))
        assertTrue(ascending(Regex("\"frequency\":([0-9.]+)").findAll(app.roomeq.android.core.fit.MaExport.parametricEqJson(back.currentBands!!)).map { it.groupValues[1].toDouble() }.toList()))
        assertTrue(Regex("Fc ([0-9.]+) Hz").findAll(Retune.show(back, back.fits[0]).apo).map { it.groupValues[1].toDouble() }.toList().let { ascending(it) && it.isNotEmpty() })
        val resaved = SessionFile.encode(back)
        assertEquals(SessionFile.encode(SessionFile.decode(resaved)), resaved)
    }

    @Test fun `a session saved with the built-in names that had a year loads and saves with the names without it`() {
        val s = newSession(s = harman)
        s.events += SessionEvent(1L, SavedSession.EVENT_APPLY, "fit-1", "applied Harman: 7 filters", null)
        val now = SessionFile.encode(s)
        assertFalse(now.contains("Harman 2013")); assertTrue(now.contains("\"Harman\""))
        // what 0.3.5.4 wrote: the same file with the old names
        val old = now.replace("\"Harman\"", "\"Harman 2013\"").replace("applied Harman:", "applied Harman 2013:")
        assertTrue(old.contains("Harman 2013"))
        val back = SessionFile.decode(old)
        assertEquals("Harman", back.settings.target.name)
        assertTrue(back.events.any { it.detail == "applied Harman: 7 filters" })
        assertEquals(harman.target.db(1000.0), back.settings.target.db(1000.0), 1e-9)   // the same curve: the internal id did not change
        assertFalse(SessionFile.encode(back).contains("Harman 2013"))
        assertEquals("Harman", SessionFile.summary(old.replace("\"target\":\"Harman\"", "\"target\":\"Harman 2013\""))?.targetName)
        // B&K as well
        val bk = SessionFile.encode(newSession(s = flat.copy(target = BuiltInTargets.BK_1974))).replace("\"B&K\"", "\"B&K 1974\"")
        assertEquals("B&K", SessionFile.decode(bk).settings.target.name)
        assertEquals("Harman \u00B7 refine pass 1", LegacyNames.migrate("Harman 2013 \u00B7 refine pass 1"))
        assertEquals(listOf("Flat", "Harman", "B&K", "Olive/Toole slope", "Room curve"), BuiltInTargets.NAMES)
        assertTrue(BuiltInTargets.NAMES.none { n -> Regex("(19|20)\\d\\d").containsMatchIn(n) })
    }
}
