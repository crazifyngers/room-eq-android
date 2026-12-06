package app.roomeq.android.ma

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.decodeCertificatePem
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Child-JVM side of [MaEventFloodTest]: a MaClient with the app's one event listener, polling the player like a capture does. */
object MaFloodProbe {
    const val PLAYER = "probe_player"

    private fun usedMb(): Double { val r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) / 1048576.0 }
    private fun steadyMb(): Double { repeat(2) { System.gc(); Thread.sleep(50) }; return usedMb() }

    @JvmStatic fun main(args: Array<String>) {
        Thread.setDefaultUncaughtExceptionHandler { t, e -> println("FLOOD OOM-or-crash in ${t.name}: $e"); if (e is OutOfMemoryError) println("FLOOD OOM"); System.out.flush(); Runtime.getRuntime().halt(3) }
        val (url, pemPath, cyclesText) = args
        val cycles = cyclesText.toInt()
        val certs = HandshakeCertificates.Builder().addTrustedCertificate(File(pemPath).readText().decodeCertificatePem()).build()
        val http = OkHttpClient.Builder().sslSocketFactory(certs.sslSocketFactory(), certs.trustManager).build()
        val c = MaClient(url, "token", http, timeoutMs = 120_000)
        c.connect()
        val playerEvents = AtomicInteger(); val tasksParsed = AtomicInteger()
        val peak = AtomicLong()
        // the app's listener shape (MeasurementEngine.guarded); the old client delivers every event to it, the new one only what it asks for
        c.addEventListener { o ->
            val e = (o["event"] as? JsonPrimitive)?.contentOrNull
            if (e == "tasks_updated") tasksParsed.incrementAndGet()
            if (e == "player_updated" && (o["object_id"] as? JsonPrimitive)?.contentOrNull == PLAYER) playerEvents.incrementAndGet()
        }
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = thread(isDaemon = true) { while (running.get()) { val u = (usedMb() * 1024).toLong(); if (u > peak.get()) peak.set(u); Thread.sleep(5) } }
        val poller = thread(isDaemon = true) { while (running.get()) { runCatching { c.player(PLAYER) }; Thread.sleep(1_000) } }
        val first = steadyMb()
        println("FLOOD READY steady=${"%.1f".format(first)}")
        var lastReport = 0
        val t0 = System.currentTimeMillis()
        var last = first
        while (playerEvents.get() < cycles && System.currentTimeMillis() - t0 < 9 * 60_000) {
            Thread.sleep(50)
            val n = playerEvents.get()
            if (n >= lastReport + maxOf(1, cycles / 12)) { lastReport = n; last = steadyMb(); println("FLOOD cycle=$n steadyMb=${"%.1f".format(last)} peakMb=${"%.1f".format(peak.get() / 1024.0)} ${runCatching { c.javaClass.getMethod("stats").invoke(c) }.getOrNull() ?: ""}") }
        }
        running.set(false); sampler.join(); poller.join(2_000)
        last = steadyMb()
        println("FLOOD RESULT playerEvents=${playerEvents.get()} tasksEventsParsed=${tasksParsed.get()} firstSteadyMb=${"%.1f".format(first)} lastSteadyMb=${"%.1f".format(last)} peakInUseMb=${"%.1f".format(peak.get() / 1024.0)} open=${c.isOpen}")
        c.close()
        System.out.flush()
        Runtime.getRuntime().halt(if (playerEvents.get() == cycles) 0 else 2)
    }
}
