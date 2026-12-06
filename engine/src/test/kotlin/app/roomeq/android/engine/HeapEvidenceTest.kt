package app.roomeq.android.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** v0.3.5.2: what the app records when the heap runs full. */
class HeapEvidenceTest {
    @TempDir lateinit var dir: File

    @Test fun `an out-of-memory crash report carries the heap summary, the probes, the last log lines and the dump line`() {
        HeapReport.register("Test holder") { "42 things" }
        try {
            val log = (1..400).map { "line $it" }
            var dumped = false
            val s = CrashStore(File(dir, "c.txt"), { "Room EQ v0.3.5.2; Pixel" }, { 1_800_000_000_000L }, recentLog = { log.takeLast(CrashStore.RECENT_LINES) },
                onOutOfMemory = { dumped = true; "Heap dump written (12 MB)." })
            s.install()
            assertTrue(s.reserveHeld)
            s.write("OkHttp Dispatcher", OutOfMemoryError("Failed to allocate a 32 byte allocation"))
            val t = s.last()!!
            assertTrue(t.contains("Thread: OkHttp Dispatcher")); assertTrue(t.contains("java.lang.OutOfMemoryError"))
            assertTrue(t.contains("Out of memory (a 1\u00A0MB reserve was let go to write this)"), t)
            assertTrue(t.contains("Java heap ")); assertTrue(t.contains("Test holder: 42 things"))
            assertTrue(t.contains("Last 150 lines of the session log")); assertTrue(t.contains("line 400")); assertFalse(t.contains("line 250\n"))
            assertTrue(dumped); assertTrue(t.trimEnd().endsWith("Heap dump written (12 MB)."), t.takeLast(200))
            assertFalse(s.reserveHeld)
        } finally { HeapReport.unregister("Test holder"); Thread.setDefaultUncaughtExceptionHandler(null) }
    }

    @Test fun `another crash gets no heap part and no dump`() {
        var dumped = false
        val s = CrashStore(File(dir, "c.txt"), recentLog = { listOf("x") }, onOutOfMemory = { dumped = true; "d" })
        s.write("main", IllegalStateException("boom"))
        assertFalse(s.last()!!.contains("Out of memory")); assertFalse(dumped)
    }

    @Test fun `a probe that throws does not stop the report`() {
        HeapReport.register("Broken") { error("no") }
        try { assertTrue(HeapReport.summary().contains("Broken: (could not read: IllegalStateException)")) } finally { HeapReport.unregister("Broken") }
    }

    @Test fun `the high-heap watch fires once above 80 percent and again only after falling below 70`() {
        val fired = mutableListOf<Double>()
        val w = HeapReport.Watch { fired += it }
        w.check(0.5); w.check(0.81); w.check(0.9); w.check(0.75); w.check(0.85)
        assertEquals(listOf(0.81), fired)
        w.check(0.6); w.check(0.82)
        assertEquals(listOf(0.81, 0.82), fired)
    }

    @Test fun `event log size and last lines without copying everything`() {
        val l = EventLog(maxEntries = 10)
        repeat(25) { l.add("e$it") }
        assertEquals(10, l.size)
        assertEquals(listOf("e23", "e24"), l.last(2).map { it.substringAfter("M ") })
        assertEquals(10, l.last(50).size)
    }
}
