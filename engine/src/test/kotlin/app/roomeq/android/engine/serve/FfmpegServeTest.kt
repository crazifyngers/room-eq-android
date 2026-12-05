package app.roomeq.android.engine.serve

import app.roomeq.android.core.io.WavIo
import app.roomeq.android.engine.StimulusSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The proof that Music Assistant's own tools can use the phone's server: the real server code (a self-signed certificate, nothing
 * verified) is fetched over https by ffprobe and ffmpeg 7.x with the options MA 2.10.15 gives them (helpers/tags.py parse_tags,
 * helpers/ffmpeg.py get_ffmpeg_args: protocol whitelist, probesize, reconnect options), and the decoded audio is compared with the files.
 * ffmpeg/ffprobe come from $ROOMEQ_FF_DIR (a static build, 7.x); without them the test is skipped, loudly.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FfmpegServeTest {
    private val ffDir = File(System.getenv("ROOMEQ_FF_DIR") ?: (System.getProperty("user.home") + "/ffmpeg-static"))
    private val ffmpeg get() = File(ffDir, "ffmpeg")
    private val ffprobe get() = File(ffDir, "ffprobe")
    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    private lateinit var tmp: File
    private lateinit var bundle: StimulusStore.Bundle
    private var server: StimulusServer? = null

    @BeforeAll fun up() {
        val a = TestTls.privateAddress()
        assumeTrue(a != null && ffmpeg.canExecute() && ffprobe.canExecute(), "SKIPPED: needs an RFC 1918 address and ffmpeg/ffprobe in $ffDir")
        tmp = java.nio.file.Files.createTempDirectory("roomeq-ff").toFile()
        bundle = StimulusStore(File(tmp, "store"), "t").ensure(48_000)
        server = StimulusServer(a!!, TestTls.identity().sslContext(), bundle.files(), { log += it }).also { it.start() }
        val v = run(listOf(ffmpeg.path, "-version")).first.lines().first()
        println("FFMPEG under test: $v")
    }
    @AfterAll fun down() { server?.stop(); if (::tmp.isInitialized) tmp.deleteRecursively() }

    private fun url(e: StimulusStore.Entry) = server!!.baseUrl() + e.name + "?v=" + e.sha256.take(12)

    private fun run(cmd: List<String>): Pair<String, Int> = runBytes(cmd).let { String(it.first, Charsets.ISO_8859_1) to it.second }

    private fun runBytes(cmd: List<String>): Pair<ByteArray, Int> {
        val p = ProcessBuilder(cmd).redirectError(File(tmp, "err.txt")).start()
        val out = p.inputStream.readBytes()
        check(p.waitFor(120, TimeUnit.SECONDS)) { "timed out: $cmd" }
        return out to p.exitValue()
    }

    /** helpers/ffmpeg.py: _INPUT_READ_ARGS + the http reconnect options, then -i URL. */
    private fun maInput(url: String, extra: List<String> = emptyList()) = listOf(
        "-protocol_whitelist", "file,hls,http,https,tcp,tls,crypto,pipe,data,fd,rtp,udp,concat", "-probesize", "8096", "-analyzeduration", "500000",
        *extra.toTypedArray(),
        "-reconnect", "1", "-reconnect_delay_max", "10", "-reconnect_streamed", "1", "-reconnect_on_network_error", "0", "-reconnect_on_http_error", "5xx,429",
        "-i", url,
    )

    private fun probe(url: String): JsonObject {
        // helpers/tags.py parse_tags
        val cmd = listOf(ffprobe.path, "-hide_banner", "-loglevel", "error", "-threads", "0", "-show_error", "-show_format", "-show_streams", "-show_chapters", "-print_format", "json",
            "-rw_timeout", "30000000", "-i", url)
        val (out, code) = run(cmd)
        assertEquals(0, code, "ffprobe failed: $out ${File(tmp, "err.txt").readText()}")
        return Json.parseToJsonElement(out).jsonObject
    }

    private fun decode(url: String, extraIn: List<String> = emptyList()): ByteArray {
        val cmd = listOf(ffmpeg.path, "-hide_banner", "-loglevel", "error", "-nostats", "-ignore_unknown") + maInput(url, extraIn) +
            listOf("-f", "s24le", "-acodec", "pcm_s24le", "-ac", "1", "-ar", "48000", "-")
        val (out, code) = runBytes(cmd)
        assertEquals(0, code, "ffmpeg failed: ${File(tmp, "err.txt").readText()}")
        return out
    }

    @Test
    fun `ffprobe reads all three files over https with the self-signed certificate`() {
        for ((e, secs) in listOf(bundle.sweep to 9.9, bundle.sweepM6 to 9.9, bundle.pink to 70.0)) {
            val j = probe(url(e))
            val st = j["streams"]!!.jsonArray[0].jsonObject
            assertEquals("pcm_s24le", st["codec_name"]!!.jsonPrimitive.content)
            assertEquals("48000", st["sample_rate"]!!.jsonPrimitive.content); assertEquals("1", st["channels"]!!.jsonPrimitive.content)
            assertEquals("24", st["bits_per_raw_sample"]?.jsonPrimitive?.content ?: "24")
            assertEquals(secs, j["format"]!!.jsonObject["duration"]!!.jsonPrimitive.content.toDouble(), 0.001)
            assertEquals(e.bytes.size.toString(), j["format"]!!.jsonObject["size"]!!.jsonPrimitive.content)
            println("FFPROBE ${e.name}: ${st["codec_name"]!!.jsonPrimitive.content} ${st["sample_rate"]!!.jsonPrimitive.content} Hz, ${st["channels"]!!.jsonPrimitive.content} ch, ${j["format"]!!.jsonObject["duration"]!!.jsonPrimitive.content} s, ${e.bytes.size} bytes")
        }
    }

    @Test
    fun `ffmpeg decodes the sweeps and the pink noise bit for bit over https`() {
        for (e in bundle.entries) {
            val pcm = decode(url(e))
            val want = e.bytes.copyOfRange(44, e.bytes.size)
            assertEquals(want.size, pcm.size, e.name)
            assertArrayEquals(want, pcm, "${e.name}: decoded audio differs from the file")
            // and the decoded integers are exactly the app's samples (WavIo's reading of the same file, which analysis is checked against)
            val d = WavIo.decode(e.bytes).channels[0]
            var bad = 0
            for (i in d.indices) {
                val v = (pcm[3 * i].toInt() and 0xff) or ((pcm[3 * i + 1].toInt() and 0xff) shl 8) or (pcm[3 * i + 2].toInt() shl 16)
                if (v / 8388608.0 != d[i]) bad++
            }
            assertEquals(0, bad, e.name)
            println("FFMPEG ${e.name}: ${d.size} samples decoded over https, 0 differ (data sha256 equal)")
        }
        // the sweep the analysis uses (generator, 24-bit rounding) equals what ffmpeg got
        val ref = app.roomeq.android.core.analysis.TimingReference.layout(StimulusSpec.sweep(48_000)).signal
        val pcm = decode(url(bundle.sweep))
        for (i in ref.indices) {
            val v = (pcm[3 * i].toInt() and 0xff) or ((pcm[3 * i + 1].toInt() and 0xff) shl 8) or (pcm[3 * i + 2].toInt() shl 16)
            assertEquals(Math.round(ref[i].coerceIn(-1.0, 1.0) * 8388607.0).toInt(), v, "sample $i")
        }
    }

    @Test
    fun `ffmpeg can seek in the files with range requests`() {
        log.clear()
        val pcm = decode(url(bundle.sweep), listOf("-ss", "5.0"))
        val want = bundle.sweep.bytes.copyOfRange(44 + 240_000 * 3, bundle.sweep.bytes.size)
        assertArrayEquals(want, pcm)
        val pink = decode(url(bundle.pink), listOf("-ss", "30.0"))
        assertArrayEquals(bundle.pink.bytes.copyOfRange(44 + 30 * 48_000 * 3, bundle.pink.bytes.size), pink)
        println("SERVER LOG during the seek runs: " + log.filter { it.contains("bytes ") }.take(4))
        assertTrue(log.any { it.contains(" bytes ") }, "ffmpeg did not use a Range request: $log")
    }

    @Test
    fun `ffmpeg only needs the certificate to be accepted, not trusted (as in MA), and a verifying client would refuse it`() {
        // MA passes no -tls_verify, ffmpeg's default is not to verify
        assertEquals(bundle.sweep.bytes.size - 44, decode(url(bundle.sweep)).size)
        val (_, code) = runBytes(listOf(ffprobe.path, "-v", "error", "-tls_verify", "1", "-i", url(bundle.sweep)))
        assertNotEquals(0, code, "a verifying client should refuse the self-signed certificate")
    }

    @Test
    fun `a wrong path is a 404 for ffprobe and ffmpeg`() {
        val bad = server!!.baseUrl().replace(server!!.token, "0".repeat(32)) + bundle.sweep.name
        assertNotEquals(0, runBytes(listOf(ffprobe.path, "-v", "error", "-i", bad)).second)
        assertNotEquals(0, runBytes(listOf(ffmpeg.path, "-v", "error") + maInput(bad) + listOf("-f", "null", "-")).second)
    }
}
