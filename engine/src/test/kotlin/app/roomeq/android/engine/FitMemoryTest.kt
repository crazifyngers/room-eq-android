package app.roomeq.android.engine

import app.roomeq.android.core.fit.FitConfig
import app.roomeq.android.core.fit.FitRange
import app.roomeq.android.core.fit.PeqFitter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * v0.3.5.3: the fit's memory. A stereo speaker is two searches of up to 20 filters each, one after the other. The child JVM
 * ([FitMemoryChild]) runs both with a heap cap well under the phone's 256 MB and must finish without running out of memory.
 */
class FitMemoryTest {
    @Test fun `a stereo 20 filter fit runs in a 192 MB heap`() = runChild(192)

    /** The live data of a fit is a few MB; this cap is a tight bound that a return of per-call arrays or kept results would break. */
    @Test fun `a stereo 20 filter fit runs in a 48 MB heap`() = runChild(48)

    private fun runChild(xmxMb: Int) {
        val java = System.getProperty("java.home") + "/bin/java"
        val pb = ProcessBuilder(java, "-Xmx${xmxMb}m", "-cp", System.getProperty("java.class.path"), FitMemoryChild::class.java.name).redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        assertTrue(!out.contains("OutOfMemoryError"), "the fit ran out of memory at -Xmx${xmxMb}m:\n$out")
        assertEquals(0, code, "child JVM failed at -Xmx${xmxMb}m:\n$out")
        assertTrue(out.contains("FITMEM_OK sides=2 filters=20"), out)
    }
}

/** The child of [FitMemoryTest]: two fits (left, then right) of 20 filters on the legacy example's curve. */
object FitMemoryChild {
    @JvmStatic fun main(args: Array<String>) {
        val text = FitMemoryChild::class.java.getResourceAsStream("/sessions/example-room-4-legacy.json")!!.use { it.readBytes().toString(Charsets.UTF_8) }
        val r = Json.parseToJsonElement(text).jsonObject["result"]!!.jsonObject
        fun pairs(k: String): Pair<DoubleArray, DoubleArray> {
            val l = r[k]!!.jsonArray
            return DoubleArray(l.size) { l[it].jsonArray[0].jsonPrimitive.double } to DoubleArray(l.size) { l[it].jsonArray[1].jsonPrimitive.double }
        }
        val (hz, lvl) = pairs("combined"); val (_, target) = pairs("target"); val (_, snr) = pairs("combined_snr_db")
        val excl = BooleanArray(hz.size) { snr[it] < 10.0 }
        val cfg = FitConfig(sampleRate = 48_000.0, maxFilters = 20, maxBoostDb = 5.0, flatnessDb = 1.5, shelfMaxCutDb = 15.0, shelfMaxBoostDb = 5.0, rmsToleranceDb = 0.3, maxWorseDb = 1.0, maxWorseGoalDb = 1.5)
        val kept = (1..2).map { PeqFitter(cfg, SessionMath.smootherFor(1.0)).search(hz, lvl, target, FitRange(40.0, 20_000.0), excl, null, null) }
        println("FITMEM_OK sides=${kept.size} filters=${kept.maxOf { it.all.maxOf { o -> o.n } }}")
        System.exit(0)
    }
}
