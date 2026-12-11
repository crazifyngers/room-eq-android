package app.roomeq.android.core.analysis

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

class SpotAndCombineTest {
    private val fs = 48000
    private val sweep = Stimulus.logSweep(fs)
    private val grid = LogGrid.forSampleRate(fs)
    private fun at(r: FrequencyResponse, f: Double) = r.levelDb[grid.indices.minBy { abs(grid[it] - f) }]

    private fun room(notchHz: Double?) = TestRoom(
        listOfNotNull(Biquad.peaking(48000.0, 100.0, 1.5, 4.0), notchHz?.let { Biquad.peaking(48000.0, it, 8.0, -24.0) }), 300, 0.4)

    @Test fun spotAveragePowerMeanFillsPositionDependentNotch() {
        val notches = listOf(2000.0, 3000.0, 4500.0, 6500.0)
        val sweeps = notches.map { Deconvolve.measure(room(it).play(sweep.signal), sweep, grid = grid) }
        val own = sweeps.mapIndexed { i, s -> at(s.response, notches[i]) }
        val spot = SpotAverage.average(sweeps)
        val avgs = notches.map { at(spot.response, it) }
        val refs = notches.map { room(null).magDb(it, 48000.0) }
        println("notch level, single sweep at own notch: ${own.map { "%.1f".format(it) }}; spot average there: ${avgs.map { "%.1f".format(it) }}; no-notch reference ${refs.map { "%.1f".format(it) }}")
        for ((i, d) in own.withIndex()) { assertTrue(d - refs[i] < -15.0, "single sweep notch $d"); assertTrue(avgs[i] - refs[i] > -3.0, "avg ${avgs[i]} ref ${refs[i]}") }
        val avg = avgs[1]
        assertEquals(4, spot.usedIndices.size); assertTrue(spot.usable)
        // power mean exactness
        val manual = 10 * log10(sweeps.map { 10.0.pow(at(it.response, 3000.0) / 10) }.average())
        assertEquals(manual, avg, 1e-6)
    }

    @Test fun flagsClippedAndLevelOutlier() {
        val good = (0 until 3).map { Deconvolve.measure(room(null).play(sweep.signal), sweep, grid = grid) }
        val clipRec = room(null).play(sweep.signal).also { it[sweep.preSamples + 1000] = 1.0 }
        val clipped = Deconvolve.measure(clipRec, sweep, grid = grid)
        val r = SpotAverage.average(good + clipped)
        assertTrue(SweepFlag.CLIPPED in r.flags[3]); assertEquals(listOf(0, 1, 2), r.usedIndices)
        val loud = Deconvolve.measure(TestRoom(room(null).filters, 300, 0.4 * 2.0).play(sweep.signal), sweep, grid = grid)
        val r2 = SpotAverage.average(good + loud)
        assertTrue(SweepFlag.LEVEL_OUTLIER in r2.flags[3])
        val all = SpotAverage.average(listOf(clipped, clipped))
        assertFalse(all.usable)
    }

    @Test fun levelOutlierUsesTheTrueMedianOfTheOtherSweeps() {
        fun flat(db: Double) = SweepResult(FrequencyResponse(grid, DoubleArray(grid.size) { db }), fs, 0, 0.1, 0)
        // sweep 0 is at 0 dB, the others at 1.8 and 3.6 dB: the true median of the others is 2.7 (inside 3 dB); the upper median 3.6 would flag it
        val r = SpotAverage.average(listOf(flat(0.0), flat(1.8), flat(3.6)))
        assertFalse(SweepFlag.LEVEL_OUTLIER in r.flags[0], "flags ${r.flags}")
        // ... and a sweep 3.2 dB from the true median is flagged
        val r2 = SpotAverage.average(listOf(flat(-0.5), flat(1.8), flat(3.6)))
        assertTrue(SweepFlag.LEVEL_OUTLIER in r2.flags[0], "flags ${r2.flags}")
    }

    // ---- CombinePositions on synthetic grids ----
    private fun resp(levelFn: (Double) -> Double, snr: Double? = null) =
        FrequencyResponse(grid, DoubleArray(grid.size) { levelFn(grid[it]) }, snr?.let { s -> DoubleArray(grid.size) { s } })
    private fun bump(f: Double, a: Double) = a * kotlin.math.exp(-0.5 * (kotlin.math.ln(f / 100.0) / 0.3).pow(2))

    @Test fun weightsSeatVersusRoom() {
        // MLP is 6 dB above the others at 100 Hz (same shape elsewhere): SEAT weight 2 sits between mean and MLP
        val mlp = PositionInput("seat", resp({ bump(it, 6.0) }), true)
        val a = PositionInput("a", resp({ 0.0 })); val b = PositionInput("b", resp({ 0.0 }))
        val seat = CombinePositions.combine(listOf(mlp, a, b), CombineMode.SEAT, 2.0)
        val room = CombinePositions.combine(listOf(mlp, a, b), CombineMode.ROOM)
        val k = grid.indices.minBy { abs(grid[it] - 100) }
        // alignment: levels 500-2000 equal, so only the 100 Hz bump differs
        val pMlp = 10.0.pow(6.0 / 10)
        assertEquals(10 * log10((2 * pMlp + 1 + 1) / 4.0), seat.levelDb[k] , 0.4)
        assertEquals(10 * log10((pMlp + 1 + 1) / 3.0), room.levelDb[k], 0.4)
        assertTrue(seat.levelDb[k] > room.levelDb[k])
        assertEquals(listOf(2.0, 1.0, 1.0), seat.weights); assertEquals(listOf(1.0, 1.0, 1.0), room.weights)
        assertThrows(IllegalArgumentException::class.java) { CombinePositions.combine(listOf(mlp, a), CombineMode.SEAT, 3.5) }
    }

    @Test fun outlierFromThreePositionsAndMlpNeverDropped() {
        val flat = { _: Double -> 0.0 }
        val tilted = { f: Double -> 8.0 * kotlin.math.ln(f / 1000.0) / kotlin.math.ln(2.0) / 3.0 } // strongly different shape
        val ps = listOf(PositionInput("seat", resp(flat), true), PositionInput("a", resp(flat)), PositionInput("odd", resp(tilted)))
        val r = CombinePositions.combine(ps)
        assertEquals(listOf("odd"), r.outlierPositions); assertFalse(r.remeasureMlp)
        assertEquals(listOf("seat", "a"), r.usedPositions)
        // when the MLP is the odd one: kept, flagged
        val ps2 = listOf(PositionInput("seat", resp(tilted), true), PositionInput("a", resp(flat)), PositionInput("b", resp(flat)), PositionInput("c", resp(flat)))
        val r2 = CombinePositions.combine(ps2)
        assertTrue(r2.remeasureMlp); assertTrue("seat" in r2.usedPositions); assertTrue(r2.outlierPositions.isEmpty())
        // two positions: no outlier test
        assertTrue(CombinePositions.combine(ps.take(2)).outlierPositions.isEmpty())
    }

    @Test fun trimFromFivePositionsKeepsMlp() {
        // five positions with 100 Hz level 0,1,2,3,10 dB; MLP is the 10 dB one. Trim drops lowest and highest of non-MLP (0 and 3).
        val lv = listOf(0.0, 1.0, 2.0, 3.0, 10.0)
        val ps = lv.mapIndexed { i, v -> PositionInput("p$i", resp({ bump(it, v) }), i == 4) }
        val r = CombinePositions.combine(ps, CombineMode.ROOM) // room: no exemption; 0 and 10 trimmed
        val k = grid.indices.minBy { abs(grid[it] - 100) }
        // in ROOM mode lowest (0) and highest (10) are trimmed; remaining 1,2,3 power mean
        val expect = 10 * log10(listOf(1.0, 2.0, 3.0).map { 10.0.pow(it / 10) }.average())
        assertEquals(expect, r.levelDb[k], 0.5)
        assertTrue(r.trimmedFrequencies > 0)
        val seat = CombinePositions.combine(ps, CombineMode.SEAT, 2.0)
        val pw = { v: Double -> 10.0.pow(v / 10) }
        val exp2 = 10 * log10((2 * pw(10.0) + pw(1.0) + pw(2.0)) / 4.0)
        assertEquals(exp2, seat.levelDb[k], 0.5)
        assertTrue("p4" in seat.usedPositions)
    }

    @Test fun snrGateSkipsNoisyPositionsPerFrequency() {
        val clean = PositionInput("a", resp({ 0.0 }, snr = 30.0), false)
        val noisyBass = PositionInput("b", FrequencyResponse(grid, DoubleArray(grid.size) { if (grid[it] < 60) 12.0 else 0.0 }, DoubleArray(grid.size) { if (grid[it] < 60) 3.0 else 30.0 }))
        val c = PositionInput("c", resp({ 0.0 }, snr = 30.0), false)
        val r = CombinePositions.combine(listOf(clean, noisyBass, c), CombineMode.ROOM)
        val k = grid.indices.minBy { abs(grid[it] - 30) }
        assertEquals(0.0, r.levelDb[k], 0.3) // the noisy +12 dB at 30 Hz is ignored
        // the MLP is never gated but flagged when mostly noisy
        val noisyMlp = PositionInput("m", resp({ 0.0 }, snr = 5.0), true)
        val r2 = CombinePositions.combine(listOf(noisyMlp, clean, c))
        assertTrue(r2.remeasureMlp)
    }
}
