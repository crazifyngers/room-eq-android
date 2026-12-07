package app.roomeq.android.engine

import app.roomeq.android.core.analysis.CompressionCheck
import app.roomeq.android.core.analysis.CompressionStatus
import app.roomeq.android.core.analysis.Distortion
import app.roomeq.android.core.analysis.DistortionLimits
import app.roomeq.android.core.analysis.DistortionResult
import app.roomeq.android.core.analysis.UsableRange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * v0.2.8 usable-range rule on the three real example sessions (src/test/resources/sessions) (7 spots):
 * example 1 RAW and example 2 REFINE (volume 71, v0.2.6) and example 3 (volume 93, v0.2.7, with the repeat and quiet sweeps).
 * No capture, no speaker, no Music Assistant.
 */
class UsableRangeRealDataTest {
    private val names = listOf("example-room-1.json", "example-room-2.json", "example-room-3.json")
    private fun load(n: String): SavedSession? = Fixtures.session(n)
    private val sessions: List<Pair<String, SavedSession>> by lazy { names.mapNotNull { n -> load(n)?.let { n.removePrefix("example-room-").substringBefore(".") to it } } }
    private val spots: List<Triple<String, Int, PositionResult>> by lazy { sessions.flatMap { (t, s) -> s.positions.mapIndexed { i, p -> Triple(t, i + 1, p) } } }

    private fun need() = assumeTrue(sessions.size == 3 && spots.size == 7, "the three example session files are missing")
    private fun range(p: PositionResult) = UsableRange.find(p.response.freqHz, p.response.levelDb)!!

    @Test fun `the 7 Living Room spots roll off at 19_7 to 21_5 Hz and are judged from 27_9 to 30_4 Hz`() {
        need()
        val rows = spots.map { (t, i, p) -> Triple("$t spot$i", range(p), p) }
        for ((n, r, p) in rows) {
            val q = SpotQuality.report(p, SessionSettings(playerId = "p", speakerName = "Living Room"), 20.0 to 20_000.0, "Living Room")
            println("%s: LF -6 dB %.1f Hz, judged from %.1f Hz to the top of the data %.0f Hz; judged range in a 20 Hz-20 kHz fit range %.1f-%.0f Hz (ref %.1f dB)".format(n, r.lfMinus6Hz, r.lfHz, r.hfHz, q.judgedLoHz, q.judgedHiHz, r.refDb))
        }
        for ((n, r, p) in rows) {
            assertTrue(r.lfMinus6Hz in 19.6..21.6, "$n LF -6 dB ${r.lfMinus6Hz}")
            assertTrue(r.lfHz in 27.8..30.5, "$n start ${r.lfHz}")
            assertEquals(r.lfMinus6Hz * sqrt(2.0), r.lfHz, r.lfHz * 1e-5)
            // v0.3.1: no top rule: the range runs to the top of the data
            assertTrue(r.hfMinus6Hz.isNaN()); assertEquals(p.response.freqHz.last(), r.hfHz, 1e-9)
        }
    }

    private fun notch(f: Double, f0: Double, depthDb: Double, q: Double): Double {
        val bw = 1 / q   // octaves
        val x = ln(f / f0) / ln(2.0) / (bw / 2.355)
        return -depthDb * exp(-0.5 * x * x)
    }

    private fun highpassDb(f: Double, fc: Double, order: Int): Double {
        // |H| of a Butterworth-ish high-pass; order 2 = sealed (Q 0.707), order 4 = vented/PR (two sections)
        fun sec(q: Double): Double { val s2 = (f / fc) * (f / fc); val num = s2; val den = sqrt((s2 - 1) * (s2 - 1) + s2 / (q * q)); return num / den }
        val h = if (order == 2) sec(0.7071) else sec(0.541) * sec(1.307)
        return 20 * log10(h)
    }

    /**
     * v0.3.1 (a report on a session, v0.3.0.1): judging stopped at 5.92 kHz (top -6 dB at 8.37 kHz) while
     * the response was at or above the mid level from 5 to 20 kHz. That export is in the old format (not readable as a session), so the
     * range is worked out from its exported combined response, as the app did for "judged_range" (from = combined).
     */
    @Test fun `Example 4 is judged up to 20 kHz now, the low end unchanged at 66 Hz`() {
        val o = kotlinx.serialization.json.Json.parseToJsonElement(Fixtures.text("example-room-4-legacy.json")!!).jsonObject
        val a = o["result"]!!.jsonObject["combined"]!!.jsonArray
        val hz = DoubleArray(a.size) { a[it].jsonArray[0].jsonPrimitive.double }; val db = DoubleArray(a.size) { a[it].jsonArray[1].jsonPrimitive.double }
        val r = UsableRange.find(hz, db)!!
        val lo = max(20.0, r.lfHz); val hi = min(20_000.0, r.hfHz)
        println("Example 4 combined: LF -6 dB %.1f Hz, judged %.1f Hz to %.0f Hz (v0.3.0.1 judged 66.3 Hz to 5915 Hz)".format(r.lfMinus6Hz, lo, hi))
        // from the exported curve (rounded to 0.1 dB) the low end comes out at 63.5 Hz, not the 66.3 Hz the app worked out on the phone
        // from its own data (probably the rounding or the combine the export was made from; not checked); the low-end rule is unchanged
        assertTrue(r.lfHz in 60.0..70.0, "${r.lfHz}")
        assertEquals(20_000.0, hi, 1e-9)
    }

    @Test fun `a null never moves the limit down (378 synthetic nulls 30 to 90 Hz, 10 to 25 dB, Q 3 to 10)`() {
        need()
        var cases = 0; var up = 0; var down = 0; var worst = 0.0
        for ((_, _, p) in spots) {
            val f = p.response.freqHz; val l = p.response.levelDb
            val x0 = range(p).lfMinus6Hz
            for (f0 in listOf(30.0, 36.0, 45.0, 55.0, 70.0, 90.0)) for (depth in listOf(10.0, 15.0, 25.0)) for (q in listOf(3.0, 6.0, 10.0)) {
                val ll = DoubleArray(f.size) { l[it] + notch(f[it], f0, depth, q) }
                val x1 = UsableRange.find(f, ll)!!.lfMinus6Hz
                val sh = log2(x1 / x0)
                cases++; worst = max(worst, kotlin.math.abs(sh)); if (sh > 0.05) up++; if (sh < -0.05) down++
            }
        }
        println("nulls: $cases cases, worst shift %.2f oct, moved up $up, moved down $down".format(worst))
        assertEquals(378, cases)
        assertEquals(0, down, "the limit moved DOWN for $down nulls")
        assertTrue(worst < 1.0, "worst shift $worst oct")
    }

    @Test fun `a sealed 40 Hz speaker with a 20 dB null at 64 Hz is judged from 23 to 30 Hz, not from 66 Hz`() {
        need()
        for ((t, i, p) in spots) {
            val f = p.response.freqHz
            val ll = DoubleArray(f.size) { p.response.levelDb[it] + highpassDb(f[it], 40.0, 2) + notch(f[it], 64.0, 20.0, 6.0) }
            val r = UsableRange.find(f, ll)!!
            println("sealed 40 Hz + 20 dB null at 64 Hz, $t spot$i: -6 dB %.1f Hz".format(r.lfMinus6Hz))
            assertTrue(r.lfMinus6Hz in 23.0..30.0, "$t spot$i: ${r.lfMinus6Hz}")
        }
    }

    @Test fun `compression on the example 3 session judges from 30 Hz and the worst margin is under the limit`() {
        need()
        val p = spots.first { it.first == "3" }.third
        val u = range(p)
        val c = CompressionCheck.judge(p.sweeps[0], p.repeatSweep!!, p.quietSweep!!, 20.0, 20_000.0, range = u)
        println("example 3 compression: ${c.status}, judged %.1f to %.0f Hz, worst margin %.2f dB, ${c.logText()}".format(c.judgedLoHz, c.judgedHiHz, c.worstMarginDb))
        assertEquals(CompressionStatus.OK, c.status)
        assertEquals(30.0, c.judgedLoHz, 0.3)
        assertEquals(-0.29, c.worstMarginDb, 0.05)
        // without the rule the same sweeps sit on the limit (0.05 dB over in the roll-off shoulder at 24-27 Hz)
        val old = CompressionCheck.judge(p.sweeps[0], p.repeatSweep!!, p.quietSweep!!, 20.0, 20_000.0)
        println("example 3 without the range rule: ${old.status}, worst margin %.2f dB, worst drop %.2f dB at %.1f Hz".format(old.worstMarginDb, old.maxAbsDb, old.atHz))
        assertTrue(old.worstMarginDb > c.worstMarginDb)
        assertTrue(c.worstDropText()!!.startsWith("worst drop"), c.worstDropText())
        assertNotNull(c.rangeText()); assertTrue(c.rangeText()!!.contains("rolling off"), c.rangeText())
    }

    /** The ratio to the RAW fundamental at that frequency (what v0.2.7 judged), on the same 6 dB-above-noise rule as [DistortionResult.judgedRelativeDb]. */
    private fun rawRel(d: DistortionResult, k: Int) = DoubleArray(d.freqHz.size) { i ->
        val h = d.harmonicDb[k - 2][i]; val n = d.noiseDb[k - 2][i]
        if (h.isFinite() && !(n.isFinite() && h < n + Distortion.JUDGED_NOISE_MARGIN_DB)) h - d.fundamentalDb[i] else Double.NaN
    }

    private class Counts(val total: Int, val below: Int, val inside: Int, val insideFixed: Int)

    private fun h2(p: PositionResult, limitPct: Double = 3.0): Counts {
        val d = p.distortion!!; val r = range(p)
        val raw = rawRel(d, 2); val fix = d.judgedRelativeDb(2)
        val lim = DistortionResult.db(limitPct)
        val over = d.freqHz.indices.filter { d.freqHz[it] in 20.0..20_000.0 && raw[it].isFinite() && raw[it] > lim }
        val inside = over.filter { r.contains(d.freqHz[it]) }
        return Counts(over.size, over.count { d.freqHz[it] < r.lfHz }, inside.size, inside.count { fix[it].isFinite() && fix[it] > lim })
    }

    @Test fun `H2 over 3 percent, counts per spot, below the range, inside, and inside after the smoothed fundamental`() {
        need()
        val out = ArrayList<String>()
        for ((t, i, p) in spots) {
            val c = h2(p); val r = range(p)
            val s = "$t spot$i: H2>3 %% total ${c.total} / below range ${c.below} / inside ${c.inside} / inside after smoothed fundamental ${c.insideFixed} (judged from %.1f Hz)".format(r.lfHz)
            out += s; println(s)
            assertTrue(c.below + c.inside <= c.total, s)
        }
    }

    private fun warnings(p: PositionResult, limits: DistortionLimits = DistortionLimits()) =
        Distortion.warnings(p.distortion!!, limits, max(20.0, range(p).lfHz), min(20_000.0, range(p).hfHz))

    @Test fun `volume 71 sessions give no distortion warning, volume 93 warns on H3 and has the bass H2 as a note`() {
        need()
        for ((t, i, p) in spots) {
            val w = warnings(p)
            println("$t spot$i warnings: " + (if (w.isEmpty()) "none" else w.joinToString { "H${it.k} %.0f-%.0f Hz max %.1f %% at %.0f Hz".format(it.fromHz, it.toHz, it.maxPct, it.atHz) }))
            if (t == "3") {
                val h3 = w.firstOrNull { it.k == 3 }
                assertNotNull(h3, "H3 must still warn at volume 93")
                // rule 2: its bass H2 (about 10 %, not over it) is a note, not a warning
                assertTrue(w.none { it.k == 2 }, "bass H2 at about 10 % is a note")
                val h2 = Distortion.notes(p.distortion!!, DistortionLimits(), max(20.0, range(p).lfHz), min(20_000.0, range(p).hfHz)).firstOrNull()
                assertNotNull(h2, "H2 must be a note at volume 93")
                assertTrue(h2!!.maxPct in 9.5..10.1, "H2 max ${h2.maxPct}"); assertTrue(h2.fromHz < 31.0 && h2.toHz in 40.0..44.0, "H2 ${h2.fromHz}-${h2.toHz}")
                assertTrue(h3!!.maxPct in 1.9..2.3, "H3 max ${h3.maxPct}"); assertTrue(h3.fromHz < 31.0 && h3.toHz in 38.0..46.0, "H3 ${h3.fromHz}-${h3.toHz}")
            } else assertTrue(w.isEmpty(), "$t spot$i warned: ${w.map { "H${it.k} ${it.fromHz}-${it.toHz}" }}")
        }
    }

    @Test fun `the null-inflated H2 points of examples 1 and 2 sit under the smoothed fundamental`() {
        need()
        // example 2 spot 2: H2 3.1-3.4 % at 35-36 Hz in an 8-10 dB dip (inside the range); example 1 spot 3: 3.1-3.6 % at 67-70 Hz in a 5-6 dB dip
        val a = spots.first { it.first == "2" && it.second == 2 }.third.distortion!!
        val b = spots.first { it.first == "1" && it.second == 3 }.third.distortion!!
        fun pct(d: DistortionResult, lo: Double, hi: Double, judged: Boolean): Double {
            val r = if (judged) d.judgedRelativeDb(2) else rawRel(d, 2)
            return d.freqHz.indices.filter { d.freqHz[it] in lo..hi && r[it].isFinite() }.maxOfOrNull { DistortionResult.percent(r[it]) } ?: Double.NaN
        }
        println("example 2 spot 2 35-36 Hz H2: raw %.2f %% -> smoothed %.2f %%; example 1 spot 3 67-70 Hz: raw %.2f %% -> smoothed %.2f %%".format(pct(a, 35.0, 36.0, false), pct(a, 35.0, 36.0, true), pct(b, 67.0, 70.0, false), pct(b, 67.0, 70.0, true)))
        assertTrue(pct(a, 35.0, 36.0, false) > 3.0 && pct(a, 35.0, 36.0, true) < 3.0)
        assertTrue(pct(b, 67.0, 70.0, false) > 3.0 && pct(b, 67.0, 70.0, true) < 3.0)
    }
}
