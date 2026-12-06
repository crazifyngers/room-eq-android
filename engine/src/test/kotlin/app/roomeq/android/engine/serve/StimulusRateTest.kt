package app.roomeq.android.engine.serve

import app.roomeq.android.core.io.WavIo
import app.roomeq.android.engine.CaptureRateTooLowException
import app.roomeq.android.engine.StimulusFiles
import app.roomeq.android.engine.StimulusLayout
import app.roomeq.android.engine.StimulusSet
import app.roomeq.android.engine.StimulusSpec
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * v0.3.1: the sample rate is a parameter of every test sound: names, cache folder, manifest, sizes and checks follow
 * it (48 kHz is byte for byte v0.3.0: StimulusStoreTest), and left/right copies carry the mono samples on one side and zeros on the other.
 */
class StimulusRateTest {
    @TempDir lateinit var dir: File

    @Test fun `names carry the rate, and 48 kHz keeps the v0_3_0 names`() {
        assertEquals("roomeq-sweep-48k-5s-ref-v2.wav", StimulusSpec.sweepFile(48_000))
        assertEquals("roomeq-sweep-48k-5s-ref-m6db-v2.wav", StimulusSpec.sweepM6File(48_000))
        assertEquals("roomeq-pink-48k-p65536-70s-v1.wav", StimulusSpec.pinkFile(48_000))
        assertEquals("roomeq-sweep-44k1-5s-ref-v2.wav", StimulusSpec.sweepFile(44_100))
        assertEquals("roomeq-pink-96k-p131072-70s-v1-L.wav", StimulusSpec.pinkFile(96_000, StimulusLayout.LEFT))
        assertEquals("roomeq-sweep-88k2-5s-ref-m6db-v2-R.wav", StimulusSpec.sweepM6File(88_200, StimulusLayout.RIGHT))
        assertEquals("22k05", StimulusSpec.rateTag(22_050)); assertEquals("176k4", StimulusSpec.rateTag(176_400))
        // the pink period stays about 1.4 s
        assertEquals(65_536, StimulusSpec.pinkPeriodSamples(44_100)); assertEquals(65_536, StimulusSpec.pinkPeriodSamples(48_000))
        assertEquals(131_072, StimulusSpec.pinkPeriodSamples(96_000)); assertEquals(262_144, StimulusSpec.pinkPeriodSamples(192_000))
    }

    @Test fun `44_1 kHz files are made at 44_1 kHz in their own folder with their own manifest, next to the 48 kHz ones`() {
        val log = ArrayList<String>()
        val s = StimulusStore(dir, "t", { log += it })
        val t0 = System.nanoTime()
        val b = s.ensure(44_100)
        println("STIMULUS GENERATION 44.1 kHz (host): %.1f s".format((System.nanoTime() - t0) / 1e9))
        assertEquals(44_100, b.rate)
        assertEquals(StimulusStore.expectedBytes(44_100).values.toList(), b.entries.map { it.bytes.size })
        // 9.9 s and 70 s at 44.1 kHz, 24-bit mono
        assertEquals(44 + 436_590 * 3, b.sweep.bytes.size); assertEquals(44 + 3_087_000 * 3, b.pink.bytes.size)
        for (e in b.entries) { val d = WavIo.decode(e.bytes); assertEquals(44_100, d.sampleRate); assertEquals(1, d.channels.size) }
        assertEquals(65_536, b.pinkPeriod.size)
        val pink = WavIo.decode(b.pink.bytes).channels[0]
        for (i in b.pinkPeriod.indices) assertEquals(pink[65_536 + i], b.pinkPeriod[i], 0.0)
        val manifest = File(dir, "vt-s2/r44100/manifest.txt").readText()
        assertTrue(manifest.startsWith("# Room EQ stimuli v2, 44100 Hz"), manifest)
        for (e in b.entries) assertTrue(manifest.contains("${e.sha256}  ${e.bytes.size}  ${e.name}"))
        // another rate of the same version is kept; a second ensure makes nothing
        val b48 = s.ensure(48_000)
        assertEquals(StimulusSpec.HOSTED_SHA256, b48.hashes())
        log.clear()
        assertEquals(b.hashes(), StimulusStore(dir, "t", { log += it }).ensure(44_100).hashes())
        assertEquals(emptyList<String>(), log)
        assertTrue(File(dir, "vt-s2/r48000/manifest.txt").isFile)
        // 44.1 and 48 kHz files differ (another rate is another signal)
        assertFalse(b.sweep.sha256 == b48.sweep.sha256)
    }

    @Test fun `left and right files carry the mono samples on one side, bit for bit, and exact zeros on the other`() {
        val b = StimulusStore(dir, "t", {}).ensure(48_000, setOf(StimulusLayout.LEFT, StimulusLayout.RIGHT))
        assertEquals(setOf(StimulusLayout.MONO, StimulusLayout.LEFT, StimulusLayout.RIGHT), b.layouts.keys)
        assertEquals(StimulusSpec.HOSTED_SHA256, b.mono.entries.associate { it.name to it.sha256 }, "mono files unchanged")
        for (side in listOf(StimulusLayout.LEFT, StimulusLayout.RIGHT)) {
            val f = b.layout(side)
            assertEquals(StimulusStore.expectedBytes(48_000, 2).values.toList(), f.entries.map { it.bytes.size })
            for ((mono, st) in b.mono.entries.zip(f.entries)) {
                val m = WavIo.decode(mono.bytes); val d = WavIo.decode(st.bytes)
                assertEquals(48_000, d.sampleRate); assertEquals(2, d.channels.size)
                val sig = if (side == StimulusLayout.LEFT) 0 else 1
                assertArrayEquals(m.channels[0], d.channels[sig], 0.0, "${st.name}: signal side")
                assertTrue(d.channels[1 - sig].all { it == 0.0 }, "${st.name}: silent side")
                // and the bytes: every frame is the mono frame's 3 bytes plus 3 zero bytes
                for (i in 0 until 2000) {
                    for (k in 0 until 3) {
                        assertEquals(mono.bytes[44 + 3 * i + k], st.bytes[44 + 6 * i + 3 * sig + k])
                        assertEquals(0.toByte(), st.bytes[44 + 6 * i + 3 * (1 - sig) + k])
                    }
                }
            }
        }
        val manifest = File(dir, "vt-s2/r48000/manifest.txt").readText()
        for (e in b.entries) assertTrue(manifest.contains("${e.sha256}  ${e.bytes.size}  ${e.name}"), e.name)
        // a later session that does not ask for the sides holds the mono files only; the sides stay on disk and in the manifest,
        // and are used again (not made again) when asked for
        val log = mutableListOf<String>()
        val again = StimulusStore(dir, "t", { log += it }).ensure(48_000)
        assertEquals(setOf(StimulusLayout.MONO), again.layouts.keys)
        assertEquals(b.mono.entries.associate { it.name to it.sha256 }, again.hashes())
        val sides = StimulusStore(dir, "t", { log += it }).ensure(48_000, setOf(StimulusLayout.LEFT, StimulusLayout.RIGHT))
        assertEquals(b.hashes(), sides.hashes())
        assertEquals(emptyList<String>(), log, "nothing made again")
        assertArrayEquals(WavIo.decode(b.pink.bytes).channels[0].copyOfRange(StimulusSpec.pinkPeriodSamples(48_000), 2 * StimulusSpec.pinkPeriodSamples(48_000)), again.pinkPeriod, 0.0,
            "the pink period read from its slice of the file equals the whole file's decode")
    }

    @Test fun `the phone serves the asked rate and side over https from the same server`() {
        val a = TestTls.privateAddress(); org.junit.jupiter.api.Assumptions.assumeTrue(a != null, "SKIPPED: no RFC 1918 address on this machine")
        val h = StimulusHost(StimulusStore(dir, "t", {}), { listOf(PrivateNet.LocalAddress(a!!, PrivateNet.Link.WIFI, true)) }, TestTls.identity(), checkEveryMs = 3_600_000)
        try {
            val mono = h.urls(48_000)
            val left = h.urls(48_000, StimulusLayout.LEFT)
            assertTrue(left.sweep.contains(StimulusSpec.sweepFile(48_000, StimulusLayout.LEFT)))
            assertEquals(mono.sweep.substringBeforeLast('/'), left.sweep.substringBeforeLast('/'), "same server, same path")
            assertTrue(h.hashes().keys.contains(StimulusSpec.pinkFile(48_000, StimulusLayout.LEFT)))
            val r44 = h.urls(44_100)
            assertTrue(r44.sweep.contains("roomeq-sweep-44k1-"))
            assertEquals(44_100, h.currentRate)
        } finally { h.stop() }
    }

    @Test fun `the hosted folder only serves 48 kHz mono and says so for anything else`() {
        val set = StimulusSet.of("https://example.invalid/room-eq/", StimulusSpec.pinkPeriod(48_000), "a".repeat(64), "b".repeat(64))
        assertTrue(set.sweepUrl.contains(StimulusSpec.SWEEP_FILE))
        set.useRate(44_100)
        val e = assertThrows(IllegalStateException::class.java) { set.sweepUrl }
        assertTrue(e.message!!.contains("44.1\u00A0kHz"), e.message)
        set.useRate(48_000)
        assertThrows(IllegalStateException::class.java) { set.urls(StimulusLayout.LEFT).pink }
    }

    @Test fun `the analysis sweep at another capture rate is the same signal in time`() {
        val play = StimulusSpec.referenced(44_100)
        val an = StimulusSpec.analysisSweep(44_100, 48_000)
        assertEquals(48_000, an.sampleRate); assertEquals(22_050.0, an.fEndHz); assertEquals(play.sweep.fStartHz, an.fStartHz)
        val anL = app.roomeq.android.core.analysis.TimingReference.layout(an)
        // every part of the layout lines up in seconds
        assertEquals(play.segmentOffset / 44_100.0, anL.segmentOffset / 48_000.0, 1e-12)
        assertEquals(play.spacing / 44_100.0, anL.spacing / 48_000.0, 1e-12)
        assertEquals(play.durationSec, anL.durationSec, 1e-12)
        assertEquals(play.sweep.sweepSeconds, an.sweepSeconds, 1e-12)
        // equal rates: exactly the played sweep
        assertArrayEquals(StimulusSpec.sweep(48_000).signal, StimulusSpec.analysisSweep(48_000, 48_000).signal, 0.0)
        // 96 kHz play, 48 kHz capture: the sweep tops at 24 kHz, which 48 kHz holds
        assertEquals(24_000.0, StimulusSpec.analysisSweep(96_000, 48_000).fEndHz)
        // a 44.1 kHz mic cannot hold a 48 kHz sweep's 24 kHz top: plain words
        val e = assertThrows(CaptureRateTooLowException::class.java) { StimulusSpec.analysisSweep(48_000, 44_100) }
        assertTrue(e.message!!.contains("44.1\u00A0kHz") && e.message!!.contains("48\u00A0kHz"), e.message)
    }

    @Test fun `stereo needs a 24-bit mono source`() {
        assertThrows(IllegalArgumentException::class.java) { StimulusFiles.stereo(ByteArray(10), StimulusLayout.LEFT) }
        val mono = WavIo.encode(DoubleArray(10) { 0.1 }, 44_100)
        assertThrows(IllegalArgumentException::class.java) { StimulusFiles.stereo(mono, StimulusLayout.MONO) }
        val st = StimulusFiles.stereo(mono, StimulusLayout.RIGHT)
        val d = WavIo.decode(st)
        assertEquals(44_100, d.sampleRate); assertTrue(d.channels[0].all { it == 0.0 }); assertArrayEquals(WavIo.decode(mono).channels[0], d.channels[1], 0.0)
    }
}
