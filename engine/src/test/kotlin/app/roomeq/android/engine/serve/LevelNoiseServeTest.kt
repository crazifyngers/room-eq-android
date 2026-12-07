package app.roomeq.android.engine.serve

import app.roomeq.android.core.io.WavIo
import app.roomeq.android.core.loudness.LoudnessMeter
import app.roomeq.android.engine.LevelNoiseSpec
import app.roomeq.android.engine.StimulusFiles
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** v0.4: the level-match noise is made on the phone, band-limited, cached by hash like the other test sounds and served over https. */
class LevelNoiseServeTest {
    @TempDir lateinit var dir: File
    private var host: StimulusHost? = null
    @AfterEach fun tearDown() { host?.stop("test end") }

    private val log = ArrayList<String>()
    private fun store() = StimulusStore(dir, "t", { log += it })

    @Test fun `made at the given rate, band-limited, 24-bit, and named by its parameters`() {
        for (rate in listOf(44_100, 96_000)) {
            val spec = LevelNoiseSpec(rate, 60.0, 8_000.0, fileSeconds = 8.0)
            val e = store().ensureLevelNoise(spec)
            val wav = WavIo.decode(e.bytes)
            assertEquals(rate, wav.sampleRate); assertEquals(1, wav.channels.size)
            assertEquals(8.0, wav.channels[0].size / rate.toDouble(), 0.01)
            val peak = wav.channels[0].maxOf { Math.abs(it) }
            assertEquals(-12.0, 20 * Math.log10(peak), 0.2)    // headroom
            // energy sits in the band: far less below it and above it
            val x = wav.channels[0]
            val inBand = LoudnessMeter(100.0, 4_000.0).measure(x, rate).levelDb
            val low = LoudnessMeter(20.0, 30.0).measure(x, rate).levelDb
            val high = LoudnessMeter(12_000.0, 20_000.0).measure(x, rate).levelDb
            assertTrue(inBand - low > 25, "low side ${inBand - low} dB down"); assertTrue(inBand - high > 25, "top ${inBand - high} dB down")
            assertTrue(spec.fileName().contains(StimulusFilesRate.tag(rate)), spec.fileName())
        }
        assertNotEquals(LevelNoiseSpec(44_100, 60.0, 8_000.0).fileName(), LevelNoiseSpec(44_100, 60.0, 9_000.0).fileName())
        assertNotEquals(LevelNoiseSpec(44_100, 60.0, 8_000.0).fileName(), LevelNoiseSpec(96_000, 60.0, 8_000.0).fileName())
    }

    private object StimulusFilesRate { fun tag(rate: Int) = app.roomeq.android.engine.StimulusSpec.rateTag(rate) }

    @Test fun `cached by content hash in the manifest, reused, and made again when the file no longer matches`() {
        val spec = LevelNoiseSpec(44_100, 60.0, 8_000.0, fileSeconds = 6.0)
        val e1 = store().ensureLevelNoise(spec)
        val rd = File(dir, "vt-s${app.roomeq.android.engine.StimulusSpec.VERSION}/r44100")
        val manifest = StimulusFiles.parseManifest(File(rd, StimulusStore.MANIFEST).readText())
        assertEquals(e1.sha256, manifest[spec.fileName()])
        log.clear()
        val e2 = store().ensureLevelNoise(spec)
        assertEquals(e1.sha256, e2.sha256); assertTrue(log.none { it.contains("made the level-match noise") }, "reused, not made again")
        // the same parameters always give the same bytes (deterministic generator)
        assertArrayEquals(e1.bytes, spec.generateWav())
        // a damaged file is replaced
        File(rd, spec.fileName()).writeBytes(ByteArray(100))
        log.clear()
        val e3 = store().ensureLevelNoise(spec)
        assertEquals(e1.sha256, e3.sha256); assertTrue(log.any { it.contains("does not match") && it.contains("making it again") })
        assertEquals(e1.bytes.size.toLong(), File(rd, spec.fileName()).length())
        // another noise next to it keeps the first one's manifest line
        val other = LevelNoiseSpec(44_100, 100.0, 5_000.0, fileSeconds = 6.0)
        store().ensureLevelNoise(other)
        val m2 = StimulusFiles.parseManifest(File(rd, StimulusStore.MANIFEST).readText())
        assertEquals(setOf(spec.fileName(), other.fileName()), m2.keys)
    }

    @Test fun `the band is refused when it does not fit the rate`() {
        assertThrows(IllegalArgumentException::class.java) { LevelNoiseSpec(22_050, 60.0, 12_000.0) }
        assertThrows(IllegalArgumentException::class.java) { LevelNoiseSpec(48_000, 600.0, 100.0) }
        val (lo, hi) = LevelNoiseSpec.usableBand(44_100, 35.0, 18_000.0)
        assertEquals(35.0, lo); assertTrue(hi <= 44_100 * 0.45)
        assertEquals(LevelNoiseSpec.DEFAULT_LOW_HZ, LevelNoiseSpec.usableBand(96_000, null, null).first)
    }

    @Test fun `the host serves it over https at a URL that carries the sha prefix`() {
        val a = TestTls.privateAddress(); assumeTrue(a != null, "SKIPPED: no RFC 1918 address on this machine")
        val addrs = listOf(PrivateNet.LocalAddress(a!!, PrivateNet.Link.WIFI, true))
        val h = StimulusHost(store(), { addrs }, TestTls.identity(), log = { log += it }, checkEveryMs = 3_600_000).also { host = it }
        val spec = LevelNoiseSpec(44_100, 60.0, 8_000.0, fileSeconds = 6.0)
        val url = h.levelNoiseUrl(spec)
        assertTrue(url.startsWith("https://")); assertTrue(h.isServing)
        val sha = h.levelNoiseHashes().getValue(spec.fileName())
        assertTrue(url.endsWith("/${spec.fileName()}?v=${sha.take(12)}"), url)
        assertEquals(sha, h.noiseSha256(spec))
        // the same window gives the same URL; the sweeps are still served beside it
        assertEquals(url, h.levelNoiseUrl(spec))
        val sweepUrl = h.urls(44_100).sweep
        assertEquals(URI(url).path.substringBeforeLast('/'), URI(sweepUrl).path.substringBeforeLast('/'), "one random path for all files")
        val c = URI(url).toURL().openConnection() as HttpsURLConnection
        c.sslSocketFactory = TestTls.trustAll().socketFactory; c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        val body = c.inputStream.use { it.readBytes() }
        assertEquals(sha, StimulusFiles.sha256(body))
        val d = WavIo.decode(body); assertEquals(44_100, d.sampleRate)
        // a wrong token is refused like any other file
        val bad = (URI(url).toURL().toString().replace(Regex("/s/[0-9a-f]+/"), "/s/00000000000000000000000000000000/")).let { URI(it).toURL().openConnection() as HttpsURLConnection }
        bad.sslSocketFactory = TestTls.trustAll().socketFactory; bad.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        assertEquals(404, bad.responseCode)
    }
}
