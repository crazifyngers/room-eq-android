package app.roomeq.android.engine

import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.BandType
import app.roomeq.android.ma.FakeMaServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Filters on a speaker that are not ours may hold band types this app has never heard of: reading them must never throw. */
class MappingTest {
    private fun f(s: String) = FakeMaServer.obj(s)

    private val withUnknown = f(
        """{"enabled":true,"type":"parametric_eq","preamp":0.0,"per_channel_preamp":{},"bands":[
            {"frequency":100.0,"q":1.0,"gain":-3.0,"type":"peak","enabled":true,"channel":"ALL"},
            {"frequency":1000.0,"q":1.0,"gain":0.0,"type":"band_pass","enabled":true,"channel":"ALL"},
            {"frequency":120.0,"q":1.0,"gain":99.0,"type":"peak","enabled":true,"channel":"ALL"},
            {"frequency":8000.0,"q":0.7,"gain":-2.0,"type":"high_shelf","enabled":true,"channel":"ALL"}]}""",
    )

    @Test fun aChainWithAnUnknownBandTypeCanStillBeReadAndTheUnknownBandIsSkipped() {
        val chain = f("""{"enabled":true,"filters":[${withUnknown}],"input_gain":0.0,"output_gain":0.0}""")
        val bands = enabledChainBands(chain)
        assertEquals(listOf(BandType.PEAK, BandType.HIGH_SHELF), bands.map { it.type }, "the band_pass and the out-of-range band are skipped, the rest kept")
    }

    @Test fun lenientReadingCountsWhatItSkips() {
        val lb = parametricBandsLenient(withUnknown)
        assertEquals(2, lb.bands.size)
        assertEquals(2, lb.skipped)
    }

    @Test fun ourOwnFilterIsReadStrictlyAndAnUnknownBandIsAClearError() {
        val e = assertThrows(UnknownBandException::class.java) { parametricBands(withUnknown) }
        assertEquals("band_pass", e.bandType)
        assertEquals("a band of type 'band_pass' that this app does not know", e.message)
        assertNull(parametricBandsOrNull(withUnknown))
        val ours = f("""{"enabled":true,"type":"parametric_eq","preamp":0.0,"per_channel_preamp":{},"bands":[{"frequency":63.0,"q":4.0,"gain":-4.5,"type":"peak","enabled":true,"channel":"ALL"}]}""")
        assertEquals(listOf(Band(BandType.PEAK, 63.0, -4.5, 4.0)), parametricBandsOrNull(ours))
    }

    @Test fun aMalformedFilterDoesNotThrowInTheLenientReaders() {
        val odd = f("""{"enabled":true,"type":"parametric_eq","bands":["x",{"type":5},{"frequency":"a"}]}""")
        assertEquals(0, parametricBandsLenient(odd).bands.size)
        assertEquals(emptyList<Band>(), enabledChainBands(f("""{"enabled":true,"filters":[$odd,"y"]}""")))
        assertEquals(emptyList<Band>(), enabledChainBands(f("""{"enabled":false,"filters":[$withUnknown]}""")))
    }

    @Test fun bandsAreComparedAsNumbers() {
        val a = listOf(Band(BandType.PEAK, 63.0, -4.5, 4.0), Band(BandType.HIGH_SHELF, 8000.0, 1.0E-4, 0.7))
        val b = listOf(Band(BandType.PEAK, 63.0 + 1e-12, -4.5, 4.0), Band(BandType.HIGH_SHELF, 8000.0, 0.0001, 0.7000000000000001))
        assertTrue(bandsEquivalent(a, b))
        assertFalse(bandsEquivalent(a, listOf(a[0], a[1].copy(gain = 0.0101))))
        assertFalse(bandsEquivalent(a, listOf(a[0])))
        assertFalse(bandsEquivalent(a, listOf(a[0], a[1].copy(type = BandType.LOW_SHELF))))
        assertFalse(bandsEquivalent(a, listOf(a[0], a[1].copy(enabled = false))))
    }
}
