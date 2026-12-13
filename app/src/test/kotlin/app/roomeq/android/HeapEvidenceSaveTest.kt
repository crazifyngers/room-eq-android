package app.roomeq.android

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * The heap dump's two guards: [HeapEvidence.secretsToScrub] fails closed when the stored token cannot be read, and [HeapEvidence.saveDump]
 * writes a "-scrubbed" file without the token, host or addresses (in every encoding) or a "-FULL" file that keeps them, and writes
 * nothing when the secrets cannot be determined. Downloads is a small in-memory stand-in for the media provider.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HeapEvidenceSaveTest {
    /** Keeps what is inserted as a file in the app's cache, keyed by insertion order. */
    class FakeMedia : ContentProvider() {
        companion object { val files = ArrayList<Pair<String, File>>(); var dir: File? = null }
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val name = values!!.getAsString("_display_name")
            val f = File(dir, "dl-${files.size}-$name")
            files += name to f
            return Uri.parse("content://media/external/downloads/${files.size - 1}")
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(files[uri.lastPathSegment!!.toInt()].second,
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 1
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            files[uri.lastPathSegment!!.toInt()].second.delete(); return 1
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
    }

    private val ctx get() = RuntimeEnvironment.getApplication()
    private val token = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0LXVzZXIifQ.signaturesignaturesignature12345"
    private val oldToken = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJvbGQtdXNlciJ9.oldsignatureoldsignature67890"
    private val url = "https://ma.example.test:8095"

    @Before fun setUp() {
        FakeMedia.files.clear(); FakeMedia.dir = ctx.cacheDir.also { it.mkdirs() }
        Robolectric.buildContentProvider(FakeMedia::class.java).create("media")
        HeapEvidence.dumpFile(ctx).delete()
    }

    @After fun tearDown() { HeapEvidence.dumpFile(ctx).delete() }

    private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private fun indexOf(h: ByteArray, n: ByteArray): Int {
        outer@ for (i in 0..h.size - n.size) { for (j in n.indices) if (h[i + j] != n[j]) continue@outer; return i }
        return -1
    }
    private fun holds(h: ByteArray, s: String) = listOf(Charsets.ISO_8859_1, Charsets.UTF_16LE, Charsets.UTF_16BE).any { indexOf(h, s.toByteArray(it)) >= 0 }

    private fun writeDump() {
        val pad = ByteArray(64) { 0x90.toByte() }
        HeapEvidence.dumpFile(ctx).writeBytes(
            pad + latin(token) + pad + token.toByteArray(Charsets.UTF_16LE) + pad + token.toByteArray(Charsets.UTF_16BE) + pad +
                latin(oldToken) + pad + latin("host ma.example.test peer 10.0.0.5.") + pad + "ma.example.test".toByteArray(Charsets.UTF_16BE))
    }

    private fun readSaved(i: Int): ByteArray = GZIPInputStream(FakeMedia.files[i].second.inputStream()).use { it.readBytes() }

    @Test fun `the secrets are the token, the address, its host and host with port`() {
        val l = HeapEvidence.secretsToScrub({ true }, { token }, { " $url " })
        assertEquals(listOf(token, url, "ma.example.test", "ma.example.test:8095"), l)
        // no token stored at all: nothing to name, the address still is
        assertEquals(listOf(url, "ma.example.test", "ma.example.test:8095"), HeapEvidence.secretsToScrub({ false }, { null }, { url }))
        assertTrue(HeapEvidence.secretsToScrub({ false }, { null }, { null }).isEmpty())
    }

    @Test fun `a stored token that cannot be read makes the list fail instead of coming back without it`() {
        for (read in listOf<() -> String?>({ null }, { "" }, { throw IllegalStateException("keystore") })) {
            try { HeapEvidence.secretsToScrub({ true }, read, { url }); fail("must throw") }
            catch (e: HeapEvidence.CannotCleanDump) { assertTrue(e.message!!.contains("cannot be cleaned")) }
        }
        // when even asking whether a token is stored fails, it is treated as stored
        try { HeapEvidence.secretsToScrub({ throw IllegalStateException("prefs") }, { null }, { url }); fail("must throw") } catch (_: HeapEvidence.CannotCleanDump) { }
    }

    @Test fun `a scrubbed save holds no token, host or address in any encoding and removes the raw dump`() {
        writeDump()
        val where = HeapEvidence.saveDump(ctx, false) { HeapEvidence.secretsToScrub({ true }, { token }, { url }) }
        assertTrue(where, where.endsWith("-scrubbed.hprof.gz"))
        val out = readSaved(0)
        for (s in listOf(token, "ma.example.test", "10.0.0.5")) assertFalse("left $s", holds(out, s))
        assertFalse("a JWT that is not in the list (a replaced token) is scrubbed too", holds(out, oldToken))
        assertEquals(writeDumpSize(), out.size)
        assertFalse(HeapEvidence.dumpFile(ctx).exists())
    }

    private fun writeDumpSize(): Int = 64 * 6 + latin(token).size + token.length * 4 + latin(oldToken).size + "host ma.example.test peer 10.0.0.5.".length + "ma.example.test".length * 2

    @Test fun `a full save keeps everything and says so in its name`() {
        writeDump()
        val before = HeapEvidence.dumpFile(ctx).readBytes()
        val where = HeapEvidence.saveDump(ctx, true) { throw AssertionError("a full save needs no secrets") }
        assertTrue(where, where.endsWith("-FULL.hprof.gz"))
        assertTrue(before.contentEquals(readSaved(0)))
        assertFalse(HeapEvidence.dumpFile(ctx).exists())
    }

    @Test fun `when the secrets cannot be determined nothing is written and the dump stays`() {
        writeDump()
        try { HeapEvidence.saveDump(ctx, false) { HeapEvidence.secretsToScrub({ true }, { null }, { url }) }; fail("must throw") }
        catch (_: HeapEvidence.CannotCleanDump) { }
        assertTrue("no file was created in Downloads", FakeMedia.files.isEmpty())
        assertTrue(HeapEvidence.dumpFile(ctx).isFile)
    }

    @Test fun `replacing the token or address cleans the pending dump of the old ones, or deletes it`() {
        writeDump()
        HeapEvidence.credentialsChanged(ctx, listOf(token, url, "ma.example.test"))
        val f = HeapEvidence.dumpFile(ctx)
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && holds(f.readBytes(), token)) Thread.sleep(20)
        val cleaned = f.readBytes()
        assertFalse(holds(cleaned, token)); assertFalse(holds(cleaned, "ma.example.test"))
        assertEquals(writeDumpSize(), cleaned.size)
        // the old secrets are not known (the stored token could not be read): the dump goes
        HeapEvidence.credentialsChanged(ctx, null)
        assertFalse(f.exists())
    }

    @Test fun `a failed in-place clean leaves no half-written copy`() {
        writeDump()
        val f = HeapEvidence.dumpFile(ctx)
        HeapEvidence.scrubInPlace(f, listOf(token))
        assertFalse(File(f.path + ".tmp").exists())
        assertFalse(holds(f.readBytes(), token))
    }
}
