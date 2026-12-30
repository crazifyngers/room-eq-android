package app.roomeq.android.engine.serve

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SelfCheckTest {
    @TempDir lateinit var dir: File
    private var started = 0; private var stopped = 0
    private var host: StimulusHost? = null

    private fun host(addrs: List<PrivateNet.LocalAddress>? = null, store: File = dir): StimulusHost {
        val list = addrs ?: run {
            val a = TestNet.privateAddress(); assumeTrue(a != null, "SKIPPED: no RFC 1918 address on this machine")
            listOf(PrivateNet.LocalAddress(a!!, PrivateNet.Link.WIFI, true))
        }
        val hooks = object : ServingHooks { override fun started() { started++ }; override fun stopped() { stopped++ } }
        return StimulusHost(StimulusStore(store, "t", {}), { list }, hooks, {}, checkEveryMs = 3_600_000).also { host = it }
    }
    @AfterEach fun tearDown() { host?.stop("end") }

    @Test fun `the check makes the files, names the address and opens nothing`() {
        val h = host()
        val r = SelfCheck.run(h, 48_000)
        assertTrue(r.ok, r.text)
        assertTrue(r.text.contains("Nothing was opened or played"), r.text); assertTrue(r.text.contains("Files: sweep-48k"), r.text)
        assertEquals(0, started); assertEquals(0, stopped); assertFalse(h.isServing)
    }

    @Test fun `a failure while making the files is reported with class and message instead of throwing`() {
        val notADirectory = File(dir, "file").apply { writeText("x") }
        val r = SelfCheck.run(host(store = notADirectory), 48_000)
        assertFalse(r.ok)
        assertTrue(r.text.startsWith("Check failed while making the test sounds: java."), r.text)
    }

    @Test fun `no private address is plain words, not a crash`() {
        val r = SelfCheck.run(host(addrs = emptyList()), 48_000)
        assertFalse(r.ok); assertFalse(r.text.startsWith("Check failed")); assertTrue(r.text.isNotBlank())
    }

    @Test fun `the check during a measurement leaves the running server alone`() {
        val h = host()
        val url = h.urls(48_000).sweep
        assertTrue(SelfCheck.run(h, 48_000).ok)
        assertTrue(h.isServing)
        assertEquals(url, h.urls(48_000).sweep)
    }
}
