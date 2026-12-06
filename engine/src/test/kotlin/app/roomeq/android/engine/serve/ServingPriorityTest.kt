package app.roomeq.android.engine.serve

import app.roomeq.android.engine.Scheduling
import app.roomeq.android.engine.ServeStat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket

/** v0.3.5: a test sound is delivered faster than real time while the analysis keeps every core busy, and the priorities are as designed. */
class ServingPriorityTest {
    private var server: StimulusServer? = null
    private val spin = AtomicBoolean(true)
    private val heavy = ArrayList<Thread>()

    @AfterEach fun tearDown() {
        spin.set(false); heavy.forEach { it.join(2_000); Scheduling.unregisterHeavy(it) }
        server?.stop()
        while (Scheduling.sweepActive) Scheduling.sweepEnd()
        Scheduling.audioHook = { null }
    }

    /** A 5 s mono 48 kHz 16-bit WAV (480 044 bytes). */
    private fun wav5s(): ByteArray {
        val n = 48_000 * 5 * 2
        val b = ByteBuffer.allocate(44 + n).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + n).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(16)
        b.putShort(1).putShort(1).putInt(48_000).putInt(96_000).putShort(2).putShort(16).put("data".toByteArray()).putInt(n)
        return b.array().also { for (i in 44 until it.size) it[i] = (i * 7).toByte() }
    }

    private fun busyAnalysis(count: Int) {
        repeat(count) { i ->
            val t = Thread({ var x = 1.0; while (spin.get()) { x = x * 1.0000001 + 1e-9; if (x > 1e9) x = 1.0 } }, "roomeq-analysis-test-$i").apply { isDaemon = true }
            Scheduling.registerHeavy(t); t.start(); heavy += t
        }
    }

    @Test
    fun `a 5 s test sound is delivered well faster than real time while the analysis is busy on every core`() {
        val a = TestTls.privateAddress(); assumeTrue(a != null, "SKIPPED: this machine has no RFC 1918 address to listen on")
        val cores = Runtime.getRuntime().availableProcessors()
        val hookThreads = java.util.concurrent.CopyOnWriteArrayList<String>()
        Scheduling.audioHook = { hookThreads += Thread.currentThread().name; "audio priority" }
        val data = wav5s()
        val stats = java.util.concurrent.CopyOnWriteArrayList<ServeStat>()
        val s = StimulusServer(a!!, TestTls.identity().sslContext(), mapOf("sweep.wav" to data), {}, onServed = { stats += it }).also { it.start(); server = it }

        Scheduling.sweepBegin()               // a sweep is being served and recorded
        busyAnalysis(cores * 2)               // analysis threads: more than there are cores, all spinning
        assertTrue(heavy.all { it.priority == Scheduling.BACKGROUND_PRIORITY }, "heavy threads run at background priority while a sweep plays")

        val t0 = System.nanoTime()
        val raw = Socket().apply { soTimeout = 10_000; connect(InetSocketAddress(a, s.port), 3_000) }
        val got = (TestTls.trustAll().socketFactory.createSocket(raw, a.hostAddress, s.port, true) as SSLSocket).use {
            it.outputStream.write("GET /s/${s.token}/sweep.wav HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray()); it.outputStream.flush()
            it.inputStream.readBytes()
        }
        val seconds = (System.nanoTime() - t0) / 1e9

        assertTrue(got.size > data.size, "the whole file arrived")
        assertTrue(seconds < 1.0, "delivered in $seconds s; the sound plays for 5 s")
        assertEquals(1, stats.size)
        val st = stats[0]
        assertEquals(data.size.toLong(), st.bytes)
        assertEquals(5.0, st.audioSec!!, 0.001)
        assertTrue(st.sweepActive)
        assertFalse(st.slowerThanRealTime)
        assertTrue(st.speedFactor!! > 5.0, "at least 5 x real time, was ${st.speedFactor}")
        assertTrue(st.firstByteMs <= st.totalMs)
        assertTrue(st.thread.startsWith("roomeq-serve (java priority ${Scheduling.SERVING_PRIORITY}"), st.thread)
        assertTrue(st.thread.endsWith("audio priority"), "the platform's audio priority was asked for inside the thread: ${st.thread}")
        assertTrue(hookThreads.any { it.startsWith("roomeq-serve") })

        Scheduling.sweepEnd()                 // nothing plays: heavy work is back at normal priority
        assertTrue(heavy.all { it.priority == Scheduling.NORMAL_PRIORITY })
    }

    @Test
    fun `a heavy thread registered while a sweep plays starts in the background and a slow delivery is flagged`() {
        Scheduling.sweepBegin()
        val t = Thread({}, "roomeq-analysis-late")
        Scheduling.registerHeavy(t)
        assertEquals(Scheduling.BACKGROUND_PRIORITY, t.priority)
        Scheduling.unregisterHeavy(t)
        Scheduling.sweepEnd()
        assertFalse(Scheduling.sweepActive)
        val slow = ServeStat("sweep.wav", 480_044, 40, 6_100, 5.0, "roomeq-serve (java priority 5)", true)
        assertTrue(slow.slowerThanRealTime)
        assertTrue(slow.warning().contains("slower than it plays"))
    }
}
