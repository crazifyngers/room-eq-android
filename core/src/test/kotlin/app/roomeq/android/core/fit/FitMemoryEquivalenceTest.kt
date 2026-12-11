package app.roomeq.android.core.fit

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** v0.3.5.3: the memory work of the fitter (no per-call objects or arrays) must not change one bit of a result. */
class FitMemoryEquivalenceTest {
    private fun randomBands(rnd: java.util.Random, n: Int) = List(n) {
        val type = BandType.entries[rnd.nextInt(BandType.entries.size)]
        Band(type, 10.0 * Math.pow(2000.0, rnd.nextDouble()), rnd.nextGaussian() * 8, 0.3 + rnd.nextDouble() * 12, enabled = rnd.nextInt(8) != 0)
    }

    @Test fun `the band numbers overload of bandDb gives the bits of the Band overload`() {
        val rnd = java.util.Random(11)
        for (rate in listOf(44_100.0, 48_000.0, 96_000.0)) {
            val grid = EqGrid(LogGrid.create(5.0, rate / 2 * 0.999, 48), rate)
            repeat(200) {
                val b = randomBands(rnd, 1)[0].copy(enabled = true)
                val a = grid.bandDb(b)
                val c = grid.bandDb(b.type, b.frequency, b.gain, b.q, DoubleArray(grid.size + 5))
                for (i in 0 until grid.size) assertEquals(a[i].toBits(), c[i].toBits(), "$b at index $i")
            }
        }
    }

    @Test fun `maxSummedDb is the max of the sums on the verification grid`() {
        val rnd = java.util.Random(5)
        for (rate in listOf(44_100.0, 48_000.0, 96_000.0)) repeat(60) {
            val bands = randomBands(rnd, 1 + rnd.nextInt(22))
            val old = if (bands.none { it.enabled }) 0.0 else EqCurve.sumDb(bands, EqCurve.verificationGrid(bands, rate, 96), rate).max()
            assertEquals(old.toBits(), EqCurve.maxSummedDb(bands, rate, 96).toBits(), "rate $rate, ${bands.size} bands")
        }
    }

    @Test fun `verificationGrid is sorted and holds the band centres`() {
        val bands = listOf(Band(BandType.PEAK, 123.4, -3.0, 2.0), Band(BandType.PEAK, 4321.0, 2.0, 1.0))
        val g = EqCurve.verificationGrid(bands, 48_000.0, 96)
        assertArrayEquals(g.sortedArray(), g)
        assertEquals(true, g.any { it == 123.4 } && g.any { it == 4321.0 })
        assertEquals(LogGrid.create(EqCurve.CHECK_FMIN_HZ, 48_000.0 / 2 * 0.999, 96).size + 1 + 2, g.size) // log grid + DC + 2 centres
    }
}
