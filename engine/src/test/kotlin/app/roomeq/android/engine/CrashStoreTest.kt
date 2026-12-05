package app.roomeq.android.engine

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CrashStoreTest {
    @TempDir lateinit var dir: File
    private fun store() = CrashStore(File(dir, "x/last-crash.txt"), { "Room EQ v0.3.0.1; Pixel" }, { 1_800_000_000_000L })

    @Test fun `writes the stack trace with time, header and thread and reads it back until dismissed`() {
        val s = store()
        assertNull(s.last())
        s.write("main", IllegalStateException("boom", RuntimeException("inner")))
        val t = s.last()!!
        assertTrue(t.startsWith("Crash at 2027-01-15"), t); assertTrue(t.contains("Room EQ v0.3.0.1; Pixel")); assertTrue(t.contains("Thread: main"))
        assertTrue(t.contains("java.lang.IllegalStateException: boom")); assertTrue(t.contains("Caused by: java.lang.RuntimeException: inner"))
        s.dismiss(); assertNull(s.last())
    }

    @Test fun `server paths and token-like strings are blanked`() {
        val s = store()
        val token = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9abcdefghij"
        s.write("t", RuntimeException("GET https://10.0.0.5:4443/s/0123456789abcdef0123456789abcdef/x.wav failed, Bearer $token and token=abc123"))
        val t = s.last()!!
        assertFalse(t.contains("0123456789abcdef0123456789abcdef")); assertFalse(t.contains(token)); assertFalse(t.contains("abc123"))
        assertTrue(t.contains("/s/<redacted>/x.wav"))
    }

    @Test fun `the installed handler records the crash and still calls the previous handler`() {
        val old = Thread.getDefaultUncaughtExceptionHandler()
        try {
            var prevSaw: Throwable? = null
            Thread.setDefaultUncaughtExceptionHandler { _, e -> prevSaw = e }
            val s = store(); s.install()
            val th = Thread { throw IllegalArgumentException("on a worker") }.apply { name = "worker-1" }
            th.start(); th.join()
            assertTrue(s.last()!!.contains("Thread: worker-1")); assertTrue(s.last()!!.contains("on a worker"))
            assertTrue(prevSaw is IllegalArgumentException)
        } finally { Thread.setDefaultUncaughtExceptionHandler(old) }
    }

    @Test fun `writing never throws, even to an impossible path`() {
        CrashStore(File("/proc/nope/x/last"), { "" }).write("t", RuntimeException("x"))
    }
}
