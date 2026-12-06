package app.roomeq.android.ma

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.decodeCertificatePem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * v0.3.5.1 ran out of its 256 MB Java heap on the phone inside MaClient's parse of a Music Assistant message. A live 2.10.15 server
 * sends every authenticated socket a 34 MB `tasks_updated` event every 30 s (see [MaTraffic]). These tests replay that traffic
 * through a real MaClient running in a child JVM capped at the phone's 256 MB, and check the heap stays flat.
 */
class MaEventFloodTest {

    /** Cycles of 30 s of traffic; 20 = 10 minutes. `-Droomeq.flood.cycles=120` replays an hour. */
    private val cycles = (System.getProperty("roomeq.flood.cycles") ?: System.getenv("ROOMEQ_FLOOD_CYCLES"))?.toInt() ?: 20

    @Test fun anHourOfRealSizedMaTrafficKeepsTheHeapFlatUnder256Mb() {
        val server = RawMaServer().start()
        val pem = File.createTempFile("ma-cert", ".pem").apply { writeText(server.certificatePem); deleteOnExit() }
        // a sample file of real traffic can replace the synthetic event (not part of the repo)
        val tasks = System.getenv("ROOMEQ_FLOOD_SAMPLE")?.let { File(it).readText() } ?: MaTraffic.tasksUpdated()
        val big = server.prepared(tasks)
        println("FLOOD tasks_updated ${tasks.length} chars, ${big.raw.size} bytes, ${big.deflated.size} bytes compressed")
        val javaBin = System.getProperty("java.home") + "/bin/java"
        val p = ProcessBuilder(javaBin, "-Xmx" + (System.getenv("ROOMEQ_FLOOD_XMX") ?: "256m"), "-XX:+UseSerialGC", "-cp", System.getProperty("java.class.path"),
            "app.roomeq.android.ma.MaFloodProbe", server.url, pem.path, cycles.toString())
            .redirectErrorStream(true).start()
        val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
        val ready = java.util.concurrent.CountDownLatch(1)
        val reader = thread { p.inputStream.bufferedReader().forEachLine { lines += it; println(it); if (it.startsWith("FLOOD READY")) ready.countDown() } }
        try {
            assertTrue(ready.await(60, TimeUnit.SECONDS), "probe did not connect: $lines")
            val t0 = System.nanoTime()
            for (c in 1..cycles) {
                if (!p.isAlive) break
                server.broadcast(big)
                for (k in 1..6) server.broadcast(MaTraffic.playerUpdated("other_$k", c))
                server.broadcast(MaTraffic.mediaItemUpdated(c))
                server.broadcast(MaTraffic.playerUpdated(MaFloodProbe.PLAYER, c))
            }
            println("FLOOD sent $cycles cycles in ${(System.nanoTime() - t0) / 1_000_000} ms")
            assertTrue(p.waitFor(10, TimeUnit.MINUTES), "probe did not finish")
            reader.join(5_000)
        } finally { p.destroyForcibly(); server.stop() }
        val result = lines.lastOrNull { it.startsWith("FLOOD RESULT") } ?: error("no result: ${lines.takeLast(20)}")
        assertTrue(lines.none { it.startsWith("FLOOD OOM") }, "out of memory: $lines")
        assertEquals(0, p.exitValue(), result)
        val kv = result.removePrefix("FLOOD RESULT ").split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals(cycles, kv["playerEvents"]!!.toInt(), "every event of the measured player arrives: $result")
        assertTrue(kv["firstSteadyMb"]!!.toDouble() < 40 && kv["lastSteadyMb"]!!.toDouble() - kv["firstSteadyMb"]!!.toDouble() < 4, "live heap stays flat: $result")
        assertEquals(0, kv["tasksEventsParsed"]!!.toInt(), "tasks_updated is never parsed: $result")
    }

    @Test fun waitingCallsAreAllGoneAfterTimeouts() {
        val fake = FakeMaServer(); fake.players["p1"] = FakeMaServer.player("p1", "One"); fake.start()
        try {
            val c = MaClient(fake.url, fake.adminToken, fake.httpClient, timeoutMs = 600)
            c.connect()
            fake.muteAllSockets()
            val failures = AtomicInteger()
            val ts = (1..5).map { thread { runCatching { c.command("players/get", null, 600) }.onFailure { failures.incrementAndGet() } } }
            ts.forEach { it.join(5_000) }
            assertEquals(5, failures.get())
            assertEquals(0, c.stats().pendingCalls)
            assertTrue(!c.isOpen)
        } finally { fake.stop() }
    }

    @Test fun oneListenerAfterManyReconnectsAndOldSocketsAreClosed() {
        val fake = FakeMaServer(); fake.players["p1"] = FakeMaServer.player("p1", "One"); fake.start()
        try {
            val conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000)
            val got = AtomicInteger()
            val l: (kotlinx.serialization.json.JsonObject) -> Unit = { got.incrementAndGet() }
            conn.addEventListener(setOf("player_updated"), "p1", l)
            conn.connected()
            repeat(5) { conn.reconnect("test") }
            assertEquals(1, conn.eventListenerCount)
            Thread.sleep(300)
            fake.pushEvent("player_updated", "p1")
            fake.pushEvent("player_updated", "p2")          // other player: not wanted
            fake.pushEvent("queue_updated", "p1")           // other type: not wanted
            val until = System.currentTimeMillis() + 3_000
            while (got.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(20)
            Thread.sleep(200)
            assertEquals(1, got.get(), "one delivery, from the live socket only")
            assertEquals(1, conn.stats()!!.eventListeners)
            conn.removeEventListener(l)
            assertEquals(0, conn.eventListenerCount)
            conn.close()
        } finally { fake.stop() }
    }

    @Test fun anEventNobodyWantsIsDroppedUnparsedAndAWantedOneArrives() {
        val server = RawMaServer().start()
        try {
            val http = OkHttpClient.Builder().sslSocketFactory(server.clientCertificates.sslSocketFactory(), server.clientCertificates.trustManager).build()
            val c = MaClient(server.url, "t", http, timeoutMs = 5_000)
            c.connect()
            val got = mutableListOf<String>()
            c.addEventListener(setOf("player_updated"), "p1") { synchronized(got) { got += (it["object_id"] as JsonPrimitive).contentOrNull!! } }
            server.broadcast(MaTraffic.tasksUpdated(10_000))   // ~5.8 MB, over the 4 MB read limit, and not wanted anyway
            server.broadcast(MaTraffic.playerUpdated("p2", 1))
            server.broadcast(MaTraffic.playerUpdated("p1", 1))
            assertEquals("p1", c.player("p1").playerId)               // a result after them: the socket kept its place in the stream
            val until = System.currentTimeMillis() + 3_000
            while (synchronized(got) { got.isEmpty() } && System.currentTimeMillis() < until) Thread.sleep(20)
            assertEquals(listOf("p1"), synchronized(got) { got.toList() })
            val s = c.stats()
            assertEquals(2L, s.droppedMessages, s.toString())
            assertTrue(s.largestMessageBytes > 5_000_000, s.toString())
            c.close()
        } finally { server.stop() }
    }

    @Test fun aResultLargerThanTheReadLimitFailsAtOnceAndTheConnectionStaysUsable() {
        val server = RawMaServer().start()
        try {
            server.hugeResultFor = "players/all"; server.hugeResultBytes = MaClient.MAX_KEPT_MESSAGE_BYTES + 100_000
            val http = OkHttpClient.Builder().sslSocketFactory(server.clientCertificates.sslSocketFactory(), server.clientCertificates.trustManager).build()
            val c = MaClient(server.url, "t", http, timeoutMs = 20_000)
            c.connect()
            val t0 = System.currentTimeMillis()
            val e = assertThrows<MaCommandException> { c.players() }
            assertTrue(System.currentTimeMillis() - t0 < 5_000)
            assertTrue(e.message!!.contains("larger than"), e.message)
            assertEquals("p9", c.player("p9").playerId)
            assertEquals(0, c.stats().pendingCalls)
            c.close()
        } finally { server.stop() }
    }

    @Test fun headOfMessagesIsReadFromTheFirstBytes() {
        fun h(s: String) = s.toByteArray().let { MessageHead.parse(it, minOf(it.size, 512)) }
        h("""{"event":"player_updated","object_id":"up\"1","data":{"x":1}}""").let { assertEquals("player_updated", it.event); assertEquals("up\"1", it.objectId) }
        h("""{"event":"tasks_updated","object_id":null,"data":[""").let { assertEquals("tasks_updated", it.event); assertEquals(null, it.objectId) }
        h("""{"message_id":"17","result":{"a":1},"partial":false}""").let { assertEquals("17", it.messageId); assertEquals(null, it.event) }
        h("""{ "event" : "queue_updated" , "object_id" : "q\u00e9" }""").let { assertEquals("queue_updated", it.event); assertEquals("q\u00e9", it.objectId) }
        h("""{"server_id":"x","server_version":"2.10.15"}""").let { assertEquals(null, it.event); assertEquals(null, it.messageId) }
        h("""{"data":[1,2],"event":"player_updated"}""").let { assertEquals(null, it.event) }   // not in Music Assistant's order: read in full
        h("""{"event":"player_upd""").let { assertEquals(null, it.event) }
    }
}
