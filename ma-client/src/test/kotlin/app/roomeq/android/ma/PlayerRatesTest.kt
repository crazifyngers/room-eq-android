package app.roomeq.android.ma

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The speaker's rates from `config/players/get` and the native-rate rule (Music Assistant 2.10.15 rules, cited
 * in [NativeRate]). Every case is a config shaped by [FakeMaServer.playerConfig], read back through a real client where it matters.
 */
class PlayerRatesTest {
    private fun pick(cfg: kotlinx.serialization.json.JsonObject, mic: Int = 48_000) = NativeRate.pick(PlayerRates.fromConfig(cfg), mic)

    @Test fun `a Sendspin speaker on automatic - its first listed format is its own rate (Living Room flac 48 kHz 16 bit mono)`() {
        val cfg = FakeMaServer.playerConfig("bsmt", sendspinFormats = listOf("flac:48000:16:1", "flac:44100:16:1", "pcm:48000:16:1"), flowModeSampleRate = "smart")
        val r = PlayerRates.fromConfig(cfg)
        assertEquals(RatesSource.SENDSPIN_FORMATS, r.source)
        assertEquals(listOf(44_100, 48_000), r.rates, "rates of the top codec (flac) only")
        assertEquals(true, r.flowMode)
        val p = NativeRate.pick(r, 44_100)
        assertEquals(48_000, p.rate); assertFalse(p.needsConfirm); assertEquals(48_000, p.maOutputRate)
        assertTrue(p.reason.contains("flac:48000:16:1"), p.reason)
    }

    @Test fun `a Sendspin speaker with a fixed format plays only that rate`() {
        val cfg = FakeMaServer.playerConfig("s", sendspinFormats = listOf("flac:48000:24:2", "flac:96000:24:2"), sendspinPreferred = "flac:96000:24:2")
        val p = pick(cfg)
        assertEquals(RatesSource.SENDSPIN_FIXED_FORMAT, p.reported.source)
        assertEquals(96_000, p.rate); assertFalse(p.needsConfirm)
    }

    @Test fun `a fixed format the client no longer lists falls back to automatic`() {
        val cfg = FakeMaServer.playerConfig("s", sendspinFormats = listOf("flac:44100:16:2"), sendspinPreferred = "flac:96000:24:2")
        assertEquals(RatesSource.SENDSPIN_FORMATS, PlayerRates.fromConfig(cfg).source)
        assertEquals(44_100, pick(cfg).rate)
    }

    @Test fun `one rate in the sample_rates setting is the rate`() {
        val p = pick(FakeMaServer.playerConfig("a", sampleRates = listOf("44100||16")), mic = 48_000)
        assertEquals(44_100, p.rate); assertFalse(p.needsConfirm); assertEquals(44_100, p.maOutputRate)
    }

    @Test fun `several rates are ambiguous - the mic's rate when the speaker takes it, else the lowest, and the user is asked`() {
        val both = pick(FakeMaServer.playerConfig("a", sampleRates = listOf("44100||16", "48000||16", "96000||24")), mic = 48_000)
        assertEquals(48_000, both.rate); assertTrue(both.needsConfirm); assertEquals(listOf(44_100, 48_000, 96_000), both.candidates)
        val noMic = pick(FakeMaServer.playerConfig("a", sampleRates = listOf("88200||24", "96000||24")), mic = 48_000)
        assertEquals(88_200, noMic.rate); assertTrue(noMic.needsConfirm)
        // a confirmation keeps the rate and clears the question
        val c = both.confirmed(96_000)
        assertEquals(96_000, c.rate); assertFalse(c.needsConfirm); assertTrue(c.userConfirmed); assertEquals(96_000, c.maOutputRate)
    }

    @Test fun `a fixed flow-mode rate decides what Music Assistant sends, so the test sound is made at it`() {
        val rates = listOf("44100||16", "48000||16", "96000||24", "192000||24")
        assertEquals(48_000, pick(FakeMaServer.playerConfig("a", sampleRates = rates, flowMode = true, flowModeSampleRate = "48000")).rate)
        assertEquals(96_000, pick(FakeMaServer.playerConfig("a", sampleRates = rates, flowMode = true, flowModeSampleRate = "96000")).rate)
        assertEquals(192_000, pick(FakeMaServer.playerConfig("a", sampleRates = rates, flowMode = true, flowModeSampleRate = "highest")).rate)
        // "48000" snaps DOWN to the highest supported rate at or below 48 kHz (_snap_supported_rate_down)
        assertEquals(44_100, pick(FakeMaServer.playerConfig("a", sampleRates = listOf("44100||16", "96000||24"), flowMode = true, flowModeSampleRate = "48000")).rate)
        // the setting only counts in flow mode
        val off = pick(FakeMaServer.playerConfig("a", sampleRates = rates, flowMode = false, flowModeSampleRate = "highest"))
        assertTrue(off.needsConfirm); assertEquals(48_000, off.rate)
        // enforced flow mode (entry without depends_on): the setting counts
        val enforced = PlayerRates.fromConfig(FakeMaServer.playerConfig("a", sampleRates = rates, flowModeSampleRate = "highest"))
        assertEquals(true, enforced.flowMode)
        assertEquals(192_000, NativeRate.pick(enforced, 48_000).rate)
    }

    @Test fun `what Music Assistant sends for a source rate follows its snap rules`() {
        val r = PlayerRates.fromConfig(FakeMaServer.playerConfig("a", sampleRates = listOf("44100||16", "96000||24")))
        assertEquals(44_100, NativeRate.outputRate(44_100, r))
        assertEquals(44_100, NativeRate.outputRate(48_000, r), "single item: the highest supported rate at or below the source")
        val flow = PlayerRates.fromConfig(FakeMaServer.playerConfig("a", sampleRates = listOf("44100||16", "96000||24"), flowMode = true, flowModeSampleRate = "smart"))
        assertEquals(96_000, NativeRate.outputRate(48_000, flow), "smart flow: the next higher supported rate")
        val lossy = PlayerRates.fromConfig(FakeMaServer.playerConfig("a", sampleRates = listOf("96000||24"), outputCodec = "mp3"))
        assertEquals(48_000, NativeRate.outputRate(96_000, lossy), "a lossy codec caps at 48 kHz")
        assertTrue(NativeRate.pick(lossy, 48_000).warnings.single().contains("lossy"))
    }

    @Test fun `a player whose provider declares its rates reports none - the mic's rate, to be confirmed`() {
        val p = pick(FakeMaServer.playerConfig("air", sampleRates = null), mic = 48_000)
        assertEquals(RatesSource.NOT_REPORTED, p.reported.source)
        assertNull(p.reported.supported)
        assertEquals(48_000, p.rate); assertTrue(p.needsConfirm); assertNull(p.maOutputRate)
        // and an empty answer (a failed read) is the same
        assertEquals(RatesSource.NOT_REPORTED, PlayerRates.fromConfig(null).source)
    }

    /** A native Sendspin player on MA 2.11: none of the 2.10 rate keys, only playback quality and method. */
    private fun ma211(quality: String) = FakeMaServer.playerConfig("bsmt", outputCodec = null, playbackQuality = quality)

    @Test fun `MA 2_11 reports no rates - the mic's rate is suggested and 44_1, 48 and 96 kHz are offered`() {
        for (q in listOf("lossless_uncompressed", "lossless_compressed")) {
            val p = pick(ma211(q), mic = 48_000)
            assertEquals(RatesSource.NOT_REPORTED, p.reported.source)
            assertNull(p.reported.rates); assertNull(p.reported.outputCodec); assertEquals(q, p.reported.playbackQuality)
            assertEquals(48_000, p.rate); assertTrue(p.needsConfirm); assertNull(p.maOutputRate)
            assertEquals(listOf(44_100, 48_000, 96_000), p.candidates)
            assertTrue(p.reason.startsWith("This Music Assistant version does not report"), p.reason)
            assertTrue(p.warnings.isEmpty(), p.warnings.toString())
            assertTrue(p.reported.describe().contains("playback quality $q"), p.reported.describe())
        }
        val chosen = pick(ma211("lossless_compressed"), mic = 48_000).confirmed(96_000)
        assertEquals(96_000, chosen.rate); assertFalse(chosen.needsConfirm); assertEquals(listOf(44_100, 48_000, 96_000), chosen.candidates)
    }

    @Test fun `MA 2_11 playback quality compressed warns about the lossy format and names the setting`() {
        val w = pick(ma211("compressed")).warnings.single()
        assertTrue(w.contains("lossy") && w.contains("playback quality"), w)
    }

    @Test fun `rate strings parse with the 2_10_15 splitter and the older one`() {
        assertEquals(RateBits(48_000, 16), PlayerRates.parseRateBits("48000||16"))
        assertEquals(RateBits(44_100, 24), PlayerRates.parseRateBits("44100;24"))
        assertNull(PlayerRates.parseRateBits("garbage"))
        assertEquals("flac" to RateBits(48_000, 16), PlayerRates.parseSendspin("flac:48000:16:1"))
        assertEquals("44.1\u00A0kHz", NativeRate.khz(44_100)); assertEquals("48\u00A0kHz", NativeRate.khz(48_000)); assertEquals("88.2\u00A0kHz", NativeRate.khz(88_200))
    }

    @Test fun `config players get goes over the real client and reads the fake's config`() {
        val fake = FakeMaServer()
        fake.playerConfigs["bsmt"] = FakeMaServer.playerConfig("bsmt", sendspinFormats = listOf("flac:48000:16:1"))
        fake.start()
        try {
            val c = MaClient(fake.url, fake.readOnlyToken, fake.httpClient).also { it.connect() }
            val got = PlayerRates.fromConfig(c.playerConfig("bsmt"))
            assertEquals(RatesSource.SENDSPIN_FORMATS, got.source); assertEquals(listOf(48_000), got.rates)
            // a player without a stored config answers with empty values: not reported
            assertEquals(RatesSource.NOT_REPORTED, PlayerRates.fromConfig(c.playerConfig("other")).source)
            c.close()
        } finally { fake.stop() }
    }
}
