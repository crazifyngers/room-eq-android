package app.roomeq.android.core.fit

import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.core.target.TargetLevel
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/** [FitConfig.maxCutDb] and the shelf's cut limit: no filter of any fit the search or a refine returns cuts deeper. */
// a refine with new filters once looped for ever at a small limit: a timeout on its own thread turns that into a failure
@Timeout(value = 10, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FitCutLimitTest {
    private val grid = SyntheticRoom.GRID

    /** Peaks far above the small limits, so the limit is what stops the fit. */
    private val modes = SyntheticRoom().highPass(30.0, 2).resonance(60.0, 14.0, 4.0).resonance(150.0, 10.0, 5.0).resonance(1000.0, 8.0, 1.5).ripple()
    /** A rising treble and a lifted low end: both ask for a shelf cut. */
    private val rising = SyntheticRoom().highPass(30.0, 2).tilt(2000.0, 3.0).ripple()
    private val bassy = SyntheticRoom().tilt(40.0, -3.0).ripple()

    private fun config(limit: Double) = FitConfig(sampleRate = 48_000.0, maxFilters = 5, maxCutDb = limit, shelfMaxCutDb = limit)

    private fun check(bands: List<Band>, limit: Double, what: String) {
        bands.forEach { assertTrue(it.gain >= -limit - 1e-9, "$what, limit $limit: $it") }
        assertTrue(EqCurve.maxSummedDb(bands, 48_000.0) <= 0.0, "$what, limit $limit: summed EQ above 0 dB")
    }

    private fun search(room: SyntheticRoom, limit: Double): List<Band> {
        val measured = room.evaluate(grid)
        val target = TargetLevel.alignedTargetDb(grid, measured, BuiltInTargets.FLAT)
        val r = PeqFitter(config(limit)).search(grid, measured, target, FitRange.of(15.0, 20_000.0))
        val options = r.all + listOf(r.chosen, r.chosenGoal, r.best, r.chosenBeforeBroadQ, r.chosenGoalBeforeBroadQ)
        options.forEach { check(it.bands, limit, "${it.structure} n=${it.n}") }
        return options.flatMap { it.bands }
    }

    // 1.1 is the rounding case: -1.1 * 100 is -110.00000000000001, which floors to -1.11 dB
    @Test fun `no peak cuts deeper than the limit, and the limit is reached`() {
        for (limit in listOf(6.0, 2.3, 1.1)) {
            val peaks = search(modes, limit).filter { it.type == BandType.PEAK }
            assertTrue(peaks.any { it.gain <= -limit + 0.02 }, "limit $limit never reached: the test proves nothing")
        }
    }

    @Test fun `no shelf cuts deeper than the limit, and the limit is reached`() {
        for ((room, type) in listOf(rising to BandType.HIGH_SHELF, bassy to BandType.LOW_SHELF)) {
            for (limit in listOf(6.0, 1.1)) {
                val shelves = search(room, limit).filter { it.type == type }
                assertTrue(shelves.any { it.gain <= -limit + 0.02 }, "$type, limit $limit never reached: ${shelves.map { it.gain }}")
            }
        }
    }

    @Test fun `a refine brings a deeper filter up to the limit and adds none below it`() {
        val current = listOf(Band(BandType.PEAK, 60.0, -13.0, 4.0), Band(BandType.PEAK, 150.0, -9.0, 5.0))
        val eq = EqCurve.sumDb(current, grid, 48_000.0)
        val room = modes.evaluate(grid)
        val measuredWithEq = DoubleArray(grid.size) { room[it] + eq[it] }
        val target = TargetLevel.alignedTargetDb(grid, room, BuiltInTargets.FLAT)
        for (limit in listOf(6.0, 1.1)) {
            val r = PeqFitter(config(limit)).refine(grid, measuredWithEq, target, current, maxNewFilters = 2, range = FitRange.of(15.0, 20_000.0))
            check(r.bands, limit, "refine")
            assertTrue(r.bands.size >= current.size)
        }
    }
}
