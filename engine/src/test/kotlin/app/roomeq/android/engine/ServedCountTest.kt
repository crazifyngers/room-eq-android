package app.roomeq.android.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** v0.3.5.2: the per-sweep serving lines kept working past the 200 deliveries the source keeps. */
class ServedCountTest {
    private class Source : UrlSource {
        val kept = ArrayList<ServeStat>(); var total = 0
        fun serve(st: ServeStat) { kept += st; total++; while (kept.size > 200) kept.removeAt(0) }
        override fun urls(rate: Int, layout: StimulusLayout) = StimulusUrls("https://192.168.1.5/a.wav", "https://192.168.1.5/b.wav", "https://192.168.1.5/c.wav")
        override fun servedStats(): List<ServeStat> = kept.toList()
        override fun servedCount(): Int = total
    }

    @Test fun `deliveries after the 200th are still reported per sweep`() {
        val src = Source()
        val set = StimulusSet(48_000, { DoubleArray(1) }, src)
        val sample = sampleStat()
        repeat(250) { src.serve(sample) }
        val before = set.servedCount()
        assertEquals(250, before)
        repeat(3) { src.serve(sample) }
        assertEquals(3, set.servedSince(before).size)
        assertEquals(0, set.servedSince(set.servedCount()).size)
        assertEquals(200, set.servedSince(0).size)   // only what is still kept
    }

    private fun sampleStat() = ServeStat("a.wav", 1000L, 1L, 2L, 1.0, "t", false)
}
