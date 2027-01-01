package app.roomeq.android.engine.serve

import app.roomeq.android.engine.ServeStat
import app.roomeq.android.engine.StimulusLayout
import app.roomeq.android.engine.StimulusSpec
import app.roomeq.android.engine.StimulusUrls
import app.roomeq.android.engine.UrlSource
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** The phone's addresses right now (Android: from ConnectivityManager; tests: fixed lists). */
fun interface AddressSource { fun candidates(): List<PrivateNet.LocalAddress> }

/** Keeps the app alive while it measures and serves (Android: a foreground service). */
interface ServingHooks {
    fun started()
    fun stopped()
    companion object { val NONE = object : ServingHooks { override fun started() {}; override fun stopped() {} } }
}

class NoPrivateAddressException(message: String) : IllegalStateException(message)

/**
 * Owns the test sounds and the plain-HTTP server for one app: makes the files ([StimulusStore]) and serves them on the phone's
 * private address only while test sounds play. The listening socket opens when the URL of a sound is asked for (right before it
 * is played; [prepare] opens nothing), gives every start a new port and random path, and closes [lingerMs] after the last sound
 * ended ([beginSound]), never while a sound plays or a download is open. It closes at once on [stop], on [abandon] (a
 * measurement cancelled or failed) and when the address it listens on is gone. The foreground service ([hooks]) stays for the
 * whole measurement ([beginMeasurement]), so the socket can be opened again with the screen locked. It is the [UrlSource] the
 * measurement engine reads.
 */
class StimulusHost(
    private val store: StimulusStore,
    private val addresses: AddressSource,
    private val hooks: ServingHooks = ServingHooks.NONE,
    private val log: (String) -> Unit = {},
    private val lingerMs: Long = LINGER_MS,
    private val now: () -> Long = System::currentTimeMillis,
    private val checkEveryMs: Long = 1_000L,
) : UrlSource, app.roomeq.android.engine.LevelNoiseSource {
    @Volatile private var server: StimulusServer? = null
    @Volatile private var bundle: StimulusStore.Bundle? = null
    /** What the running server serves: the current bundle's files (replaced when the rate or the sides change; the server reads it live). */
    private val served = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    /** The level-match noise being served next to the bundle's files (one at a time; kept when the bundle is replaced). */
    private var levelNoise: StimulusStore.Entry? = null
    /** Test sounds in progress ([beginSound] not yet closed), and measurements in progress ([beginMeasurement]). */
    private var sounds = 0
    private var measurements = 0
    /** When the last test sound ended (or the server opened with none in progress): the close is counted from here, never from a request. */
    private var quietSince = 0L
    private var serviceOn = false
    private var watchdog: ScheduledExecutorService? = null
    private var boundTo: java.net.InetAddress? = null

    val isServing: Boolean @Synchronized get() = server?.isRunning == true
    /** The running server's refused-connection count (tests, status). */
    val refused: Int @Synchronized get() = server?.refusedConnections?.get() ?: 0
    /** The rate of the files made last (null before the first). */
    val currentRate: Int? @Synchronized get() = bundle?.rate

    /**
     * The made files at [rate] with the sides in [layouts] (making them on first use per app version and rate; a few seconds on a phone).
     * Only one rate is kept in memory and served at a time.
     */
    @Synchronized fun bundle(rate: Int, layouts: Set<StimulusLayout> = setOf(StimulusLayout.MONO)): StimulusStore.Bundle {
        val b = bundle
        if (b != null && b.rate == rate && b.layouts.keys.containsAll(layouts)) return b
        val keep = if (b != null && b.rate == rate) b.layouts.keys else emptySet()
        return store.ensure(rate, layouts + keep).also { use(it) }
    }

    /**
     * before a fresh check of the files while nothing is served: the layouts to check, and the files in memory are let go first,
     * so the check's copy is not held next to the old one (two bundles at once: 26-130 MB at 48 kHz).
     */
    private fun releaseForCheck(rate: Int): Set<StimulusLayout> {
        val keys = bundle?.takeIf { it.rate == rate }?.layouts?.keys ?: setOf(StimulusLayout.MONO)
        if (server?.isRunning != true) { bundle = null; served.clear() }
        return keys
    }

    /** For [SelfCheck]: the address the server would listen on, and the files checked afresh. Opens nothing. */
    @Synchronized fun checkFiles(rate: Int): Pair<PrivateNet.LocalAddress, StimulusStore.Bundle> {
        val address = pickAddress()
        return address to store.ensure(rate, releaseForCheck(rate)).also { use(it) }
    }

    private fun use(b: StimulusStore.Bundle) {
        bundle = b
        val files = b.files()
        val extra = levelNoise?.takeIf { it.name !in files.keys }
        served.keys.retainAll(files.keys + listOfNotNull(extra?.name)); served.putAll(files)
        if (extra != null) served[extra.name] = extra.bytes
    }

    /**
     * The URL of the level-match noise for [spec] on the running server (opened when needed, like [urls]): generated on first use,
     * cached by content hash in the store and served next to the sweeps; the URL carries the first 12 hex digits of its sha256 (`?v=`).
     */
    @Synchronized override fun levelNoiseUrl(spec: app.roomeq.android.engine.LevelNoiseSpec): String {
        urls(spec.rate)   // the server (and the bundle at this rate) first
        val e = store.ensureLevelNoise(spec)
        levelNoise = e
        served[e.name] = e.bytes
        return server!!.baseUrl() + e.name + "?v=" + e.sha256.take(12)
    }

    /** Makes the level-match noise for [spec] ahead of its first play (and says why when there is no private network); opens nothing. */
    @Synchronized override fun prepareLevelNoise(spec: app.roomeq.android.engine.LevelNoiseSpec) {
        pickAddress()
        bundle(spec.rate)
        val e = store.ensureLevelNoise(spec)
        levelNoise = e
        served[e.name] = e.bytes
    }

    @Synchronized override fun noiseSha256(spec: app.roomeq.android.engine.LevelNoiseSpec): String? = levelNoise?.takeIf { it.name == spec.fileName() }?.sha256

    /** name -> sha256 of the level-match noise being served (empty before the first). */
    @Synchronized fun levelNoiseHashes(): Map<String, String> = levelNoise?.let { mapOf(it.name to it.sha256) } ?: emptyMap()

    @Synchronized override fun hashes(): Map<String, String> = bundle?.hashes() ?: emptyMap()
    private var last: StimulusUrls? = null
    private val served0 = java.util.concurrent.CopyOnWriteArrayList<ServeStat>()
    private val servedTotal = java.util.concurrent.atomic.AtomicInteger()
    private fun onServed(st: ServeStat) { served0 += st; servedTotal.incrementAndGet(); while (served0.size > 200) runCatching { served0.removeAt(0) } }
    override fun servedStats(): List<ServeStat> = served0.toList()
    /** Every answer counted, also past the 200 kept. */
    override fun servedCount(): Int = servedTotal.get()

    /** Sizes of what this holds, for the heap report. Not synchronized: it must answer while [urls] is busy making files (and in the crash handler). */
    fun memoryText(): String {
        val b = bundle
        val bundleBytes = b?.files()?.values?.sumOf { it.size.toLong() } ?: 0L
        val servedBytes = served.values.sumOf { it.size.toLong() }
        return "test sounds ${b?.rate ?: "-"}\u00A0Hz, sides ${b?.layouts?.keys?.joinToString("+") { it.name.lowercase() } ?: "none"}: " +
            "${bundleBytes / 1_048_576}\u00A0MB in the bundle, ${servedBytes / 1_048_576}\u00A0MB in ${served.size} served files, server ${if (server?.isRunning == true) "running" else "stopped"}, ${served0.size} serving stats kept"
    }
    @Synchronized override fun lastUrls(): StimulusUrls? = last

    @Synchronized override fun urls(rate: Int, layout: StimulusLayout): StimulusUrls {
        var s = server
        if (s != null && !s.isRunning) { server = null; s = null }
        // The server (and its fresh check of the files) first, the bundle after: holding the old bundle in a local while the
        // check made the new one kept two copies in memory at every serving window (26-260 MB)
        if (s == null) s = startServer(rate, setOf(StimulusLayout.MONO, layout))
        val b = bundle(rate, setOf(StimulusLayout.MONO, layout))
        val base = s.baseUrl()
        val f = b.layout(layout)
        return StimulusUrls(
            base + f.sweep.name + "?v=" + f.sweep.sha256.take(12),
            base + f.sweepM6.name + "?v=" + f.sweepM6.sha256.take(12),
            base + f.pink.name + "?v=" + f.pink.sha256.take(12),
        ).also { last = it }
    }

    private fun pickAddress(): PrivateNet.LocalAddress {
        val pick = PrivateNet.pick(addresses.candidates())
        if (pick is PrivateNet.Pick.None) {
            log("Test sounds: not started: ${pick.message}")
            throw NoPrivateAddressException(pick.message)
        }
        return (pick as PrivateNet.Pick.Use).address
    }

    private fun startServer(rate: Int, layouts: Set<StimulusLayout> = emptySet()): StimulusServer {
        val addr = pickAddress()
        // a fresh check of the files at the start of every serving window; rebuilt when missing or changed
        use(store.ensure(rate, releaseForCheck(rate) + layouts))
        val srv = StimulusServer(addr.address, served, log, onServed = ::onServed)
        srv.start()
        server = srv
        boundTo = addr.address
        quietSince = now()
        log("Test sounds: server opened for a test sound (${addr.link.name.lowercase()}${if (addr.active) ", active network" else ""})")
        startService()
        if (watchdog == null) {
            watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "roomeq-serve-watch").apply { isDaemon = true } }.also {
                it.scheduleWithFixedDelay({ runCatching { check() } }, checkEveryMs, checkEveryMs, TimeUnit.MILLISECONDS)
            }
        }
        return srv
    }

    private fun startService() {
        if (serviceOn) return
        try { hooks.started(); serviceOn = true }
        catch (e: Exception) { log("Test sounds: could not start the foreground service, serving without it while the screen is on: ${e.javaClass.simpleName}: ${e.message}") }
    }

    private fun stopService() {
        if (!serviceOn) return
        serviceOn = false
        try { hooks.stopped() } catch (e: Exception) { log("Test sounds: could not stop the foreground service: ${e.javaClass.simpleName}: ${e.message}") }
    }

    /** A [Closeable] that runs [end] once, however often it is closed. */
    private fun once(end: () -> Unit): Closeable {
        val done = java.util.concurrent.atomic.AtomicBoolean()
        return Closeable { if (done.compareAndSet(false, true)) end() }
    }

    @Synchronized override fun beginSound(): Closeable {
        sounds++
        server?.draining = false
        return once { synchronized(this) { if (--sounds == 0) quietSince = now() } }
    }

    @Synchronized override fun beginMeasurement(): Closeable {
        measurements++
        startService()
        return once { synchronized(this) { if (--measurements == 0 && server == null) stopService() } }
    }

    override fun <T> idle(reason: String, wait: () -> T): T {
        // not synchronized as a whole: the wait is long and the host must stay usable (stop, status) meanwhile
        val held = synchronized(this) {
            val h = measurements
            measurements = 0
            stop(reason)
            if (server == null) stopService()   // also when the server had closed by itself already
            h
        }
        var back = false
        try {
            return wait().also { back = true }
        } finally {
            synchronized(this) {
                measurements += held
                if (back && held > 0) startService()
            }
        }
    }

    @Synchronized override fun abandon(reason: String) { if (sounds == 0) stop(reason) }

    @Synchronized override fun ownBaseUrl(): String? = server?.takeIf { it.isRunning }?.baseUrl()

    /** Closes the server when the address went away, or [lingerMs] after the last test sound with nothing playing or downloading. */
    @Synchronized fun check() {
        val s = server ?: return
        if (!s.isRunning) { stop("server ended"); return }
        val bound = boundTo
        if (bound != null && addresses.candidates().none { it.address == bound }) { stop("the phone no longer has the address ${bound.hostAddress}"); return }
        if (sounds == 0 && now() - quietSince >= lingerMs) {
            // a download still open is left to finish, but nothing new is served, so asking again cannot hold the server open
            if (s.activeDownloads == 0) stop("${lingerMs / 1000} s after the last test sound") else s.draining = true
        }
    }

    /** Makes the files and checks for a private address, so that a problem shows before any sound. Opens nothing. */
    @Synchronized override fun prepare(rate: Int) { pickAddress(); bundle(rate) }

    @Synchronized override fun prepare(rate: Int, layout: StimulusLayout) { pickAddress(); bundle(rate, setOf(StimulusLayout.MONO, layout)) }

    /** Closes the server now. The foreground service stays while a measurement is still in progress. */
    @Synchronized fun stop(reason: String = "measurement ended") {
        val s = server ?: return
        server = null
        log("Test sounds: closing the server ($reason)")
        s.stop()
        watchdog?.shutdownNow(); watchdog = null
        if (measurements == 0) stopService()
    }

    companion object {
        /** How long the server stays open after the last test sound ended. */
        const val LINGER_MS = 30_000L
    }
}
