package app.roomeq.android.engine.serve

import app.roomeq.android.core.analysis.Stimulus
import app.roomeq.android.core.analysis.TimingReference
import app.roomeq.android.core.io.WavFormat
import app.roomeq.android.core.io.WavIo
import app.roomeq.android.engine.StimulusFiles
import app.roomeq.android.engine.StimulusLayout
import app.roomeq.android.engine.StimulusSpec
import java.io.File

/**
 * The played test sounds, made on the device and kept in private storage with their sha256 (v0.3.0), once per app version and,
 * since v0.3.1, per sample rate: `<dir>/v<app>-s<spec>/r<rate>/` with its own manifest. Every file is built from the same generator
 * code the analysis uses ([StimulusSpec]); [ensure] re-checks size and hash of every file each time a session starts and rebuilds what
 * is missing or does not match, so every sweep plays exactly the same bytes. The pink period the analysis uses is read back out of the
 * played pink file, and the sweep the analysis uses is checked sample by sample against the played sweep (at most one 24-bit step
 * apart: the file is the 24-bit rounding of it).
 *
 * v0.3.1: left and right copies ([StimulusLayout.LEFT]/[StimulusLayout.RIGHT]: the mono file's samples on one side, exact zeros on the
 * other) of the sweep, the -6 dB sweep and the pink file are made when a session asks for them, from the mono files' bytes.
 */
class StimulusStore(
    private val dir: File,
    private val appVersion: String,
    private val log: (String) -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
) {
    class Entry(val name: String, val bytes: ByteArray) {
        val sha256: String by lazy { StimulusFiles.sha256(bytes) }
    }

    /** The three files of one layout. */
    class Files(val sweep: Entry, val sweepM6: Entry, val pink: Entry) {
        val entries: List<Entry> get() = listOf(sweep, sweepM6, pink)
    }

    class Bundle(
        val rate: Int,
        /** The files of each layout made so far (always [StimulusLayout.MONO]). */
        val layouts: Map<StimulusLayout, Files>,
        val pinkPeriod: DoubleArray,
        val generationSeconds: Double,
    ) {
        val mono: Files get() = layouts.getValue(StimulusLayout.MONO)
        val sweep: Entry get() = mono.sweep
        val sweepM6: Entry get() = mono.sweepM6
        val pink: Entry get() = mono.pink
        val entries: List<Entry> get() = layouts.values.flatMap { it.entries }
        fun files(): Map<String, ByteArray> = entries.associate { it.name to it.bytes }
        /** name -> sha256 of what is played (goes into the session file). */
        fun hashes(): Map<String, String> = entries.associate { it.name to it.sha256 }
        fun layout(l: StimulusLayout): Files = layouts[l] ?: throw IllegalStateException("the ${l.name.lowercase()} test sounds were not made")
    }

    private val versionDir get() = File(dir, "v$appVersion-s${StimulusSpec.VERSION}")
    private fun rateDir(rate: Int) = File(versionDir, "r$rate")

    /** Makes (or checks) the mono files at [rate], plus the left/right copies in [layouts]. */
    @Synchronized fun ensure(rate: Int, layouts: Set<StimulusLayout> = setOf(StimulusLayout.MONO)): Bundle {
        val t0 = nanoTime()
        val rd = rateDir(rate)
        rd.mkdirs()
        // other app versions' files are no longer needed (other rates of this version are kept: another speaker may use them)
        dir.listFiles()?.filter { it.isDirectory && it.name != versionDir.name }?.forEach { runCatching { it.deleteRecursively() } }

        val layoutRef = StimulusSpec.referenced(rate)
        val sweepFrames = layoutRef.signal.size
        val pinkFrames = (StimulusSpec.PINK_FILE_SECONDS * rate).toInt()
        val period = StimulusSpec.pinkPeriodSamples(rate)
        fun expected(name: String, channels: Int, frames: Int) = 44 + frames * 3 * channels
        val known = readManifest(rd)
        fun load(name: String, bytes: Int): Entry? {
            val f = File(rd, name)
            if (!f.isFile) return null
            val b = runCatching { f.readBytes() }.getOrNull() ?: return null
            val e = Entry(name, b)
            val want = known[name]
            return if (want != null && want == e.sha256 && b.size == bytes) e else { log("Test sounds: $name does not match its stored hash or size; making it again"); null }
        }
        var generated = false
        val mono = StimulusLayout.MONO
        var sweep = load(StimulusSpec.sweepFile(rate), expected("", 1, sweepFrames))
        var m6 = load(StimulusSpec.sweepM6File(rate), expected("", 1, sweepFrames))
        var pink = load(StimulusSpec.pinkFile(rate), expected("", 1, pinkFrames))
        if (sweep == null || m6 == null) {
            val t = nanoTime()
            val v2 = WavIo.encode(layoutRef.signal, rate, WavFormat.PCM24)
            sweep = Entry(StimulusSpec.sweepFile(rate), v2)
            m6 = Entry(StimulusSpec.sweepM6File(rate), StimulusFiles.scalePcm24(v2, Math.pow(10.0, StimulusSpec.SWEEP_M6_GAIN_DB / 20.0)))
            write(rd, sweep); write(rd, m6); generated = true
            log("Test sounds: made the sweep files (${khz(rate)}) in ${"%.1f".format((nanoTime() - t) / 1e9)}\u00A0s")
        }
        if (pink == null) {
            val t = nanoTime()
            val p = StimulusSpec.pinkPeriod(rate)
            val tiled = Stimulus.tilePeriodic(p, rate, StimulusSpec.PINK_FILE_SECONDS)
            pink = Entry(StimulusSpec.pinkFile(rate), WavIo.encode(tiled, rate, WavFormat.PCM24))
            write(rd, pink); generated = true
            log("Test sounds: made the pink noise file (${khz(rate)}) in ${"%.1f".format((nanoTime() - t) / 1e9)}\u00A0s")
        }
        val made = linkedMapOf(mono to StimulusStore.Files(sweep, m6, pink))
        for (l in listOf(StimulusLayout.LEFT, StimulusLayout.RIGHT)) {
            // a side asked for now: checked like the mono files. a side made earlier but not asked for stays on disk only (v0.3.5
            // loaded both sides into memory for every session once they had been made: 52 MB more at 48 kHz, 103 MB at 96 kHz)
            if (l !in layouts) continue
            val src = made.getValue(mono)
            var s = load(StimulusSpec.sweepFile(rate, l), expected("", 2, sweepFrames))
            var s6 = load(StimulusSpec.sweepM6File(rate, l), expected("", 2, sweepFrames))
            var pk = load(StimulusSpec.pinkFile(rate, l), expected("", 2, pinkFrames))
            if (s == null || s6 == null || pk == null) {
                val t = nanoTime()
                if (s == null) s = Entry(StimulusSpec.sweepFile(rate, l), StimulusFiles.stereo(src.sweep.bytes, l)).also { write(rd, it) }
                if (s6 == null) s6 = Entry(StimulusSpec.sweepM6File(rate, l), StimulusFiles.stereo(src.sweepM6.bytes, l)).also { write(rd, it) }
                if (pk == null) pk = Entry(StimulusSpec.pinkFile(rate, l), StimulusFiles.stereo(src.pink.bytes, l)).also { write(rd, it) }
                generated = true
                log("Test sounds: made the ${khz(rate)} ${l.name.lowercase()}-side files in ${"%.1f".format((nanoTime() - t) / 1e9)}\u00A0s")
            }
            made[l] = StimulusStore.Files(s, s6, pk)
        }
        if (generated) writeManifest(rd, rate, made.values.flatMap { it.entries }, keep = known.filterKeys { k -> made.values.none { f -> f.entries.any { it.name == k } } })
        check(sweep.bytes.size == expected("", 1, sweepFrames) && pink.bytes.size == expected("", 1, pinkFrames)) { "test sound file has an unexpected size" }

        // the analysis uses these exact samples: the pink period is read out of the played file (second period: the first is faded in) ...
        // (only that period is decoded, not the whole 70 s file: 27 MB of doubles at 48 kHz; the same samples)
        val decodedPink = WavIo.decode(pinkSlice(pink.bytes, period, period))
        check(decodedPink.sampleRate == rate) { "pink file is not ${khz(rate)}" }
        val pinkPeriod = decodedPink.channels[0]
        check(pinkPeriod.size == period) { "pink file is shorter than two periods" }
        // ... and the generator's sweep is checked against the played one
        val played = WavIo.decode(sweep.bytes)
        check(played.sampleRate == rate) { "sweep file is not ${khz(rate)}" }
        val ref = layoutRef.signal
        val ps = played.channels[0]
        check(ps.size == ref.size) { "played sweep has ${ps.size} samples, the analysis expects ${ref.size}" }
        val step = 1.0 / (1 shl 22)
        for (i in ref.indices) check(kotlin.math.abs(ref[i] - ps[i]) < step) { "played sweep differs from the analyzed sweep at sample $i" }

        val secs = (nanoTime() - t0) / 1e9
        if (generated) log("Test sounds: ${khz(rate)} ready in ${"%.1f".format(secs)}\u00A0s (sweep ${sweep.sha256.take(12)}, -6\u00A0dB ${m6.sha256.take(12)}, pink ${pink.sha256.take(12)})")
        return Bundle(rate, made, pinkPeriod, secs)
    }

    /**
     * v0.4: the level-match noise for [spec], generated on the phone and kept next to the other test sounds of its rate with its SHA-256 in
     * the same `manifest.txt`. A stored file is used only when its hash matches the manifest line; otherwise it is made again.
     */
    @Synchronized fun ensureLevelNoise(spec: app.roomeq.android.engine.LevelNoiseSpec): Entry {
        val rd = rateDir(spec.rate); rd.mkdirs()
        val name = spec.fileName()
        val f = File(rd, name)
        val want = readManifest(rd)[name]
        if (want != null && f.isFile) {
            val b = runCatching { f.readBytes() }.getOrNull()
            if (b != null) { val e = Entry(name, b); if (e.sha256 == want) return e }
            log("Test sounds: $name does not match its stored hash; making it again")
        }
        val t = nanoTime()
        val e = Entry(name, spec.generateWav())
        write(rd, e)
        // keep every other manifest line as it is; add (or replace) this file's
        val lines = runCatching { File(rd, MANIFEST).readLines() }.getOrDefault(emptyList()).filterNot { it.trim().endsWith("  $name") }
        val head = lines.ifEmpty { StimulusFiles.manifest(emptyList(), spec.rate).trimEnd().lines() }
        val tmp = File(rd, "$MANIFEST.tmp")
        tmp.writeText((head + "${e.sha256}  ${e.bytes.size}  $name").joinToString("\n", postfix = "\n"))
        File(rd, MANIFEST).delete(); tmp.renameTo(File(rd, MANIFEST))
        log("Test sounds: made the level-match noise (${khz(spec.rate)}, ${spec.loHz.toInt()}-${spec.hiHz.toInt()}\u00A0Hz) in ${"%.1f".format((nanoTime() - t) / 1e9)}\u00A0s (sha256 ${e.sha256.take(12)})")
        return e
    }

    private fun khz(rate: Int) = app.roomeq.android.ma.NativeRate.khz(rate)

    private fun write(rd: File, e: Entry) {
        val tmp = File(rd, e.name + ".tmp")
        tmp.writeBytes(e.bytes)
        check(tmp.renameTo(File(rd, e.name)) || File(rd, e.name).let { it.delete() && tmp.renameTo(it) }) { "could not store ${e.name}" }
    }

    private fun writeManifest(rd: File, rate: Int, es: List<Entry>, keep: Map<String, String> = emptyMap()) {
        // files of a side that was not loaded this time keep their line (hash as recorded, size as on disk)
        val text = StimulusFiles.manifest(es.map { StimulusFiles.Generated(it.name, it.bytes) }, rate) +
            keep.entries.filter { File(rd, it.key).isFile }.joinToString("") { "${it.value}  ${File(rd, it.key).length()}  ${it.key}\n" }
        val tmp = File(rd, "$MANIFEST.tmp")
        tmp.writeText(text)
        File(rd, MANIFEST).delete(); tmp.renameTo(File(rd, MANIFEST))
    }

    private fun readManifest(rd: File): Map<String, String> =
        runCatching { StimulusFiles.parseManifest(File(rd, MANIFEST).readText()) }.getOrDefault(emptyMap())

    companion object {
        const val MANIFEST = "manifest.txt"

        /**
         * a mono PCM24 file's 44-byte header plus only the frames [from, from + n): [WavIo.decode] reads it as those frames, with the
         * same per-sample conversion as the whole file (the data chunk's length is clamped to the bytes present).
         */
        internal fun pinkSlice(file: ByteArray, from: Int, n: Int): ByteArray {
            val out = ByteArray(44 + n * 3)
            System.arraycopy(file, 0, out, 0, 44)
            System.arraycopy(file, 44 + from * 3, out, 44, n * 3)
            return out
        }
        /** 44-byte header + PCM24: the sweep file (9.9 s) and the pink file (70 s) at [rate], [channels] channels. */
        fun expectedBytes(rate: Int, channels: Int = 1): Map<String, Int> {
            val l = if (channels == 1) StimulusLayout.MONO else StimulusLayout.LEFT
            val sweepFrames = StimulusSpec.referenced(rate).signal.size
            val pinkFrames = (StimulusSpec.PINK_FILE_SECONDS * rate).toInt()
            return mapOf(
                StimulusSpec.sweepFile(rate, l) to 44 + sweepFrames * 3 * channels,
                StimulusSpec.sweepM6File(rate, l) to 44 + sweepFrames * 3 * channels,
                StimulusSpec.pinkFile(rate, l) to 44 + pinkFrames * 3 * channels,
            )
        }
    }
}
