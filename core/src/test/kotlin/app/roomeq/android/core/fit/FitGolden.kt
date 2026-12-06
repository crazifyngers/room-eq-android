package app.roomeq.android.core.fit

import java.util.Locale
import kotlin.math.log10

/** Inputs and a text fingerprint of a whole search, used to prove a speed-up did not change any result. */
object FitGolden {
    class Case(val name: String, val f: DoubleArray, val measured: DoubleArray, val target: DoubleArray, val range: FitRange)

    /** The Living Room response of a first real fit (1/12 octave as exported), interpolated to 48 points per octave. */
    fun exampleRoom(): Case {
        val lines = FitGolden::class.java.getResourceAsStream("/example-room-smoothed.txt")!!.bufferedReader().readLines()
        val head = lines.first().split(' ')
        val targetDb = head[head.indexOf("target_db") + 1].toDouble()
        val low = head[head.indexOf("fit_range") + 1].toDouble()
        val high = head[head.indexOf("fit_range") + 2].toDouble()
        val pts = lines.drop(1).filter { it.isNotBlank() }.map { l -> l.trim().split(' ').let { it[0].toDouble() to it[1].toDouble() } }
        val src = pts.map { it.first }.toDoubleArray()
        val v = pts.map { it.second }.toDoubleArray()
        val g = LogGrid.create(src.first(), src.last(), 48)
        val m = LogGrid.interpolate(src, v, g)
        return Case("example-room", g, m, DoubleArray(g.size) { targetDb }, FitRange(low, high))
    }

    /** Three spots of one synthetic room: same modes, each spot with its own extra mode and ripple, power-averaged. */
    fun threeSpots(): Case {
        val g = SyntheticRoom.GRID
        val spots = listOf(
            SyntheticRoom().highPass(25.0, 2).resonance(45.0, 9.0, 8.0).resonance(72.0, 7.0, 6.0).resonance(130.0, 8.0, 7.0).resonance(250.0, 4.0, 5.0).ripple(0.3),
            SyntheticRoom().highPass(25.0, 2).resonance(46.0, 8.0, 7.0).resonance(72.0, 6.0, 6.0).resonance(115.0, 7.0, 6.0).resonance(900.0, 3.0, 1.2).ripple(0.4),
            SyntheticRoom().highPass(25.0, 2).resonance(44.0, 10.0, 8.0).resonance(74.0, 7.0, 5.0).resonance(135.0, 6.0, 7.0).resonance(3000.0, 4.0, 2.0).ripple(0.25),
        ).map { it.evaluate(g) }
        val m = DoubleArray(g.size) { i -> 10 * log10(spots.sumOf { Math.pow(10.0, it[i] / 10) } / spots.size) }
        val t = app.roomeq.android.core.target.TargetLevel.alignedTargetDb(g, m, app.roomeq.android.core.target.BuiltInTargets.FLAT)
        return Case("three-spots", g, m, t, FitRange.of(15.0, 20_000.0))
    }

    fun run(c: Case, cfg: FitConfig = FitConfig(sampleRate = 48_000.0)): FitSearchResult = PeqFitter(cfg).search(c.f, c.measured, c.target, c.range)

    private fun fmt(o: FitOption) = buildString {
        append(String.format(Locale.ROOT, "%s N=%d wrms=%.9f max=%.9f summed=%.9f%n", o.structure.name, o.n, o.weightedRmsDb, o.result.residualMaxDb, o.result.summedEqMaxDb))
        for (b in o.bands) append(String.format(Locale.ROOT, "  %s %.4f %.4f %.4f%n", b.type, b.frequency, b.gain, b.q))
    }

    /**
     * v0.2.8 sorts a fit's bands low to high; the golden files were written in fitter order (v0.2.6 era). The same bands in another
     * order are the same fit, so both texts are compared with each band block sorted by frequency (stable); every number stays as it was.
     */
    fun sortedBlocks(text: String): String {
        val out = ArrayList<String>(); val block = ArrayList<String>()
        fun flush() { block.sortedBy { it.trim().split(' ')[1].toDouble() }.forEach { out += it }; block.clear() }
        for (l in text.lines()) { if (l.startsWith("  ") && l.trim().split(' ').size == 4) block += l else { flush(); out += l } }
        flush()
        return out.joinToString("\n")
    }

    fun fingerprint(s: FitSearchResult) = buildString {
        for ((k, o) in listOf("chosen" to s.chosen, "beforeBroad" to s.chosenBeforeBroadQ, "best" to s.best, "chosenGoal" to s.chosenGoal, "goalBeforeBroad" to s.chosenGoalBeforeBroadQ)) {
            append("# $k\n").append(fmt(o))
        }
        append("# all\n")
        for (o in s.all) append(fmt(o))
        append("# notes\n"); s.notes.forEach { append(it).append('\n') }
    }
}
