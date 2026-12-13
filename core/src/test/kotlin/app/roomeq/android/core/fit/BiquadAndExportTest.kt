package app.roomeq.android.core.fit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BiquadAndExportTest {
    private val fs = 48_000.0

    /** |H|^2 in dB from the direct complex sums (the real part first, so the cancellation near DC stays far below the tolerance). */
    private fun directDb(c: BiquadCoefficients, f: Double, rate: Double): Double {
        val w = 2 * Math.PI * f / rate
        fun mag2(x0: Double, x1: Double, x2: Double): Double {
            val re = x0 + x1 * Math.cos(w) + x2 * Math.cos(2 * w)
            val im = -(x1 * Math.sin(w) + x2 * Math.sin(2 * w))
            return re * re + im * im
        }
        return 10 * Math.log10(mag2(c.b0, c.b1, c.b2) / mag2(c.a0, c.a1, c.a2))
    }

    @Test
    fun `v0_3_1 EqGrid bandDb matches the direct evaluation for every band type, and the numbers overload is bit for bit the Band one`() {
        val rnd = java.util.Random(7)
        for (rate in listOf(44_100.0, 48_000.0, 96_000.0, 192_000.0)) {
            val grid = LogGrid.create(5.0, rate / 2 * 0.999, 48)
            val eq = EqGrid(grid, rate)
            repeat(300) {
                val type = BandType.entries[rnd.nextInt(BandType.entries.size)]
                val b = Band(type, 10.0 * Math.pow(2000.0, rnd.nextDouble()), rnd.nextGaussian() * 8, 0.3 + rnd.nextDouble() * 12)
                val fast = eq.bandDb(b)
                val byNumbers = eq.bandDb(b.type, b.frequency, b.gain, b.q, DoubleArray(grid.size))
                val c = Biquad.coefficients(b, rate)
                for (i in grid.indices) {
                    assertTrue(fast[i].toBits() == byNumbers[i].toBits(), "$b at ${grid[i]} Hz: ${fast[i]} vs $byNumbers")
                    val ref = directDb(c, grid[i], rate)
                    if (ref > -30.0) assertEquals(ref, fast[i], 1e-4, "$b at ${grid[i]} Hz, rate $rate")
                }
            }
        }
    }

    @Test
    fun `cookbook magnitudes at characteristic points`() {
        assertEquals(6.0, Biquad.magnitudeDb(Band(BandType.PEAK, 1000.0, 6.0, 2.0), 1000.0, fs), 1e-9)
        assertEquals(-9.0, Biquad.magnitudeDb(Band(BandType.PEAK, 63.0, -9.0, 8.0), 63.0, fs), 1e-3)
        assertEquals(0.0, Biquad.magnitudeDb(Band(BandType.PEAK, 63.0, -9.0, 8.0), 5000.0, fs), 0.01)
        // Shelves: full gain far on their side, half gain (in dB) at f0.
        assertEquals(6.0, Biquad.magnitudeDb(Band(BandType.LOW_SHELF, 100.0, 6.0, 0.7071), 5.0, fs), 0.01)
        assertEquals(3.0, Biquad.magnitudeDb(Band(BandType.LOW_SHELF, 100.0, 6.0, 0.7071), 100.0, fs), 1e-3)
        assertEquals(-4.0, Biquad.magnitudeDb(Band(BandType.HIGH_SHELF, 2000.0, -4.0, 0.7071), 23_999.0, fs), 0.01)
        assertEquals(-3.0103, Biquad.magnitudeDb(Band(BandType.HIGH_PASS, 30.0, 0.0, 0.7071), 30.0, fs), 0.001)
        assertEquals(-3.0103, Biquad.magnitudeDb(Band(BandType.LOW_PASS, 8000.0, 0.0, 0.7071), 8000.0, fs), 0.001)
        assertTrue(Biquad.magnitudeDb(Band(BandType.NOTCH, 50.0, 0.0, 5.0), 50.0, fs) < -100)
    }

    @Test
    fun `a cut-only set never exceeds 0 dB`() {
        val bands = listOf(Band(BandType.PEAK, 40.0, -8.0, 6.0), Band(BandType.HIGH_SHELF, 3000.0, -3.0, 0.7071), Band(BandType.LOW_SHELF, 60.0, -2.0, 0.5))
        assertTrue(EqCurve.maxSummedDb(bands, 48_000.0) <= 0.0)
    }

    @Test
    fun `boost alone breaks the rule and is detected`() {
        assertEquals(3.0, EqCurve.maxSummedDb(listOf(Band(BandType.PEAK, 100.0, 3.0, 2.0)), 48_000.0), 0.01)
    }

    @Test
    fun `APO export round-trips through the parser`() {
        val bands = listOf(
            Band(BandType.PEAK, 41.3, -9.87, 6.123),
            Band(BandType.PEAK, 63.0, 2.5, 4.0),
            Band(BandType.LOW_SHELF, 105.0, 6.6, 0.707),
            Band(BandType.HIGH_SHELF, 2500.0, -2.4, 0.707),
            Band(BandType.HIGH_PASS, 30.0, 0.0, 0.5),
            Band(BandType.LOW_PASS, 18000.0, 0.0, 0.707),
            Band(BandType.NOTCH, 50.0, 0.0, 10.0, enabled = false),
        )
        val text = ApoExport.format(bands)
        assertTrue(text.startsWith("Preamp: 0.00 dB\nFilter 1: ON PK Fc 41.3 Hz Gain -9.87 dB Q 6.123\n"), text)
        val parsed = ApoExport.parse(text)
        assertEquals(0.0, parsed.preampDb)
        assertEquals(bands, parsed.bands)
    }

    @Test
    fun `APO parser reads the documentation examples`() {
        val text = """
            Preamp: -6.5 dB
            Filter  1: ON  HP       Fc     30 Hz
            Filter  2: ON  LPQ      Fc     10000 Hz  Q  0.400
            Filter: ON  NO       Fc     50 Hz
            Filter 3: ON  PK       Fc    50.0 Hz  Gain -10.0 dB  Q  2.50
            Filter: ON  LSC Fc     300 Hz  Gain   5.0 dB Q 0.6473
            # comment
        """.trimIndent()
        val c = ApoExport.parse(text)
        assertEquals(-6.5, c.preampDb)
        assertEquals(listOf(BandType.HIGH_PASS, BandType.LOW_PASS, BandType.NOTCH, BandType.PEAK, BandType.LOW_SHELF), c.bands.map { it.type })
        assertEquals(Band(BandType.PEAK, 50.0, -10.0, 2.5), c.bands[3])
        assertEquals(0.4, c.bands[1].q)
    }

    @Test
    fun `MA parametric_eq JSON has the model's fields`() {
        val json = MaExport.parametricEqJson(listOf(Band(BandType.PEAK, 63.0, -8.5, 4.2), Band(BandType.HIGH_SHELF, 3000.0, -2.0, 0.7071)))
        assertEquals(
            "{\"type\":\"parametric_eq\",\"enabled\":true,\"preamp\":0.0,\"per_channel_preamp\":{},\"bands\":[" +
                "{\"frequency\":63.0,\"q\":4.2,\"gain\":-8.5,\"type\":\"peak\",\"enabled\":true,\"channel\":\"ALL\"}," +
                "{\"frequency\":3000.0,\"q\":0.7071,\"gain\":-2.0,\"type\":\"high_shelf\",\"enabled\":true,\"channel\":\"ALL\"}]}",
            json,
        )
    }
}
