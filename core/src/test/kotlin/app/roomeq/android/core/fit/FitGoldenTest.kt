package app.roomeq.android.core.fit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Results with no time pressure must be identical to the pre-v0.2.7-progress fitter. The golden files in
 * test resources were written by the fitter before the progress/cancel/speed-up change.
 * FITGOLDEN_WRITE=<dir> writes new ones; FITGOLDEN_TIMES=<file> appends the search time of each case.
 */
class FitGoldenTest {
    private fun check(c: FitGolden.Case) {
        val t0 = System.nanoTime()
        val fp = FitGolden.fingerprint(FitGolden.run(c))
        val ms = (System.nanoTime() - t0) / 1_000_000
        System.getenv("FITGOLDEN_TIMES")?.let { File(it).appendText("${c.name} $ms ms\n") }
        System.getenv("FITGOLDEN_WRITE")?.let { File(it, "golden-${c.name}.txt").writeText(fp) }
        val golden = FitGoldenTest::class.java.getResourceAsStream("/golden-${c.name}.txt")?.bufferedReader()?.readText()
        if (System.getenv("FITGOLDEN_WRITE") == null) assertEquals(golden?.let { FitGolden.sortedBlocks(it) }, FitGolden.sortedBlocks(fp), "${c.name}: fit differs from the pre-change fitter")
    }

    @Test fun `example room fit identical to the pre-change fitter`() = check(FitGolden.exampleRoom())
    @Test fun `three spot synthetic fit identical to the pre-change fitter`() = check(FitGolden.threeSpots())
}
