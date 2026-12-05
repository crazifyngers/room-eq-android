package app.roomeq.android.engine.serve

import app.roomeq.android.core.analysis.TimingReference
import app.roomeq.android.core.io.WavIo
import app.roomeq.android.engine.StimulusFiles
import app.roomeq.android.engine.StimulusSpec
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class StimulusStoreTest {
    @TempDir lateinit var dir: File

    @Test
    fun `makes the three files once, the files are the hosted v2 files byte for byte, and reuses them`() {
        val log = ArrayList<String>()
        val t0 = System.nanoTime()
        val b = StimulusStore(dir, "0.3.0-test", { log += it }).ensure(48_000)
        val firstSec = (System.nanoTime() - t0) / 1e9
        println("STIMULUS GENERATION first run (cold JVM, host): %.1f s, pink period decode included; per file: %s".format(firstSec, log.filter { it.contains(" in ") }))
        // sample-identical to the files hosted (their sha256 is pinned in StimulusSpec.HOSTED_SHA256)
        assertEquals(StimulusSpec.HOSTED_SHA256, b.hashes())
        assertEquals(1_425_644, b.sweep.bytes.size); assertEquals(1_425_644, b.sweepM6.bytes.size); assertEquals(10_080_044, b.pink.bytes.size)
        // 48 kHz mono 24-bit WAV
        for (e in b.entries) { val d = WavIo.decode(e.bytes); assertEquals(48_000, d.sampleRate); assertEquals(1, d.channels.size) }
        // the analysis pink period is the played one, sample for sample
        val tiled = WavIo.decode(b.pink.bytes).channels[0]
        for (i in 0 until StimulusSpec.PINK_PERIOD) assertEquals(tiled[StimulusSpec.PINK_PERIOD + i], b.pinkPeriod[i], 0.0)
        // and the analysed sweep is the played one to the 24-bit step
        val ref = TimingReference.layout(StimulusSpec.sweep(48_000)).signal; val played = WavIo.decode(b.sweep.bytes).channels[0]
        assertTrue(ref.indices.all { Math.abs(ref[it] - played[it]) < 1.0 / (1 shl 22) })

        // second ensure: nothing is made again
        log.clear()
        val t1 = System.nanoTime()
        val b2 = StimulusStore(dir, "0.3.0-test", { log += it }).ensure(48_000)
        val reuseSec = (System.nanoTime() - t1) / 1e9
        println("STIMULUS CHECK on a later session start (files present, hashes re-checked): %.2f s".format(reuseSec))
        assertEquals(emptyList<String>(), log)
        assertEquals(b.hashes(), b2.hashes())
        assertTrue(File(dir, "v0.3.0-test-s2/r48000/manifest.txt").readText().contains(b.sweep.sha256))
    }

    @Test
    fun `a changed or missing file is made again, and another app version's files are removed`() {
        val s = StimulusStore(dir, "1", {})
        val b = s.ensure(48_000)
        val old = File(dir, "v0.0.1").apply { mkdirs(); File(this, "x").writeText("old") }
        // flip one byte of the -6 dB sweep and delete the pink file
        val m6 = File(dir, "v1-s2/r48000/${StimulusSpec.SWEEP_M6_FILE}"); val bytes = m6.readBytes(); bytes[1000] = (bytes[1000] + 1).toByte(); m6.writeBytes(bytes)
        File(dir, "v1-s2/r48000/${StimulusSpec.PINK_FILE}").delete()
        val log = ArrayList<String>()
        val b2 = StimulusStore(dir, "1", { log += it }).ensure(48_000)
        assertEquals(b.hashes(), b2.hashes())
        assertTrue(log.any { it.contains(StimulusSpec.SWEEP_M6_FILE) && it.contains("does not match") }, log.toString())
        assertTrue(log.any { it.contains("made the pink noise file") })
        assertArrayEquals(b.sweepM6.bytes, m6.readBytes())
        assertFalse(old.exists())
    }

    @Test
    fun `a new app version makes its own copy`() {
        val a = StimulusStore(dir, "1", {}).ensure(48_000)
        val log = ArrayList<String>()
        StimulusStore(dir, "2", { log += it }).ensure(48_000)
        assertTrue(log.any { it.contains("made the sweep files") })
        assertFalse(File(dir, "v1-s2").exists())
        assertTrue(File(dir, "v2-s2/r48000/${StimulusSpec.SWEEP_FILE}").isFile)
        assertNotEquals(0, a.pinkPeriod.size)
    }
}
