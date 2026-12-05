package app.roomeq.android.core.target

import app.roomeq.android.core.analysis.SmoothingLaw
import app.roomeq.android.core.analysis.VariableSmoothing
import app.roomeq.android.core.fit.LogGrid
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TargetLevelRangeTest {
    private val f = LogGrid.create(20.0, 20_000.0, 48)

    @Test fun `mean over the alignment range is the level the target is moved to`() {
        val measured = DoubleArray(f.size) { -30.0 + 0.001 * it }
        val t = BuiltInTargets.oliveToole().evaluate(f)
        val off = TargetLevel.offsetDb(f, measured, t, 200.0, 2000.0)
        val aligned = DoubleArray(f.size) { t[it] + off }
        assertEquals(TargetLevel.meanDb(f, measured, 200.0, 2000.0), TargetLevel.meanDb(f, aligned, 200.0, 2000.0), 1e-9)
    }

    @Test fun `a smoothing scale of 1 is the standard law and a bigger one smooths more`() {
        assertTrue(SmoothingLaw.DEFAULT.scaled(1.0) === SmoothingLaw.DEFAULT)
        val db = DoubleArray(f.size) { if (it % 2 == 0) 3.0 else -3.0 }
        val a = VariableSmoothing.smooth(f, db)
        val b = VariableSmoothing.smooth(f, db, SmoothingLaw.DEFAULT.scaled(1.0))
        assertArrayEquals(a, b)
        val c = VariableSmoothing.smooth(f, db, SmoothingLaw.DEFAULT.scaled(4.0))
        assertTrue(c.maxOrNull()!! <= a.maxOrNull()!! + 1e-9)
        assertTrue(c.toList().zipWithNext().sumOf { (x, y) -> Math.abs(x - y) } <= a.toList().zipWithNext().sumOf { (x, y) -> Math.abs(x - y) })
    }
}
