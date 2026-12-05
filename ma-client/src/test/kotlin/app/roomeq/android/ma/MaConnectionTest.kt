package app.roomeq.android.ma

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The app-wide connection: reconnect when the socket is gone, retry only what is safe to repeat. */
class MaConnectionTest {
    private lateinit var fake: FakeMaServer
    private val events = CopyOnWriteArrayList<String>()

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players["up1"] = FakeMaServer.player("up1", "Speaker 1", volume = 50)
    }

    @AfterEach fun down() = fake.stop()

    private fun conn(timeoutMs: Long = 3_000, token: String = fake.adminToken) =
        MaConnection({ fake.url }, { token }, fake.httpClient, timeoutMs, onEvent = { events += it })

    private fun waitUntil(ms: Long = 5_000, cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    @Test fun connectsOnceAndReusesTheLiveClient() {
        val c = conn()
        val a = c.connected(); val b = c.connected()
        assertSame(a, b)
        assertEquals(1, fake.authCount.get())
        assertEquals(1, c.generation)
        assertTrue(events.any { it.startsWith("MA connecting to wss://localhost:") && it.endsWith("(first connect)") }, events.toString())
        assertTrue(events.any { it == "MA connected: server 2.10.8, schema 65, user admin" }, events.toString())
        c.close()
    }

    @Test fun reconnectsWhenTheServerClosedTheSocketWithACloseFrame() {
        val c = conn()
        val first = c.connected()
        fake.closeAllSockets(1001, "going away")
        assertTrue(waitUntil { !c.isOpen })
        val second = c.connected()
        assertNotSame(first, second)
        assertTrue(second.isOpen)
        assertEquals(2, fake.authCount.get())
        assertEquals("Speaker 1", c.player("up1").name)
        assertTrue(events.any { it.startsWith("MA socket lost: socket closed by the server (1001") }, events.toString())
        assertTrue(events.any { it.contains("(connection lost: socket closed by the server (1001") }, events.toString())
        assertEquals(2, events.count { it.startsWith("MA connected:") })
        c.close()
    }

    @Test fun reconnectsWhenTheTcpConnectionWasDroppedWithoutACloseFrame() {
        val c = conn()
        val first = c.connected()
        fake.dropAllSockets()
        assertTrue(waitUntil { !c.isOpen })
        val second = c.connected()
        assertNotSame(first, second)
        assertEquals(2, fake.authCount.get())
        assertEquals("Speaker 1", c.player("up1").name)
        assertTrue(events.any { it.startsWith("MA socket lost:") }, events.toString())
        c.close()
    }

    @Test fun aHalfOpenSocketIsFoundByTheReadTimeoutAndReplacedInTheSameCall() {
        val c = conn(timeoutMs = 2_000)
        c.connected()
        fake.muteAllSockets()   // receives, never answers: what a black-holed connection looks like
        val t0 = System.nanoTime()
        val p = c.player("up1")
        assertEquals("Speaker 1", p.name)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 8_000)
        assertEquals(2, fake.authCount.get())
        assertEquals(2, fake.commandsReceived("players/get").size, "asked once on the dead socket, once on the new one")
        assertTrue(events.any { it.contains("players/get failed") && it.contains("timed out after 2000 ms") && it.contains("retrying once") }, events.toString())
        c.close()
    }

    @Test fun anIdempotentReadIsRetriedOnceOnAFreshConnectionAfterAConnectionFailure() {
        val c = conn()
        c.connected()
        fake.fault("players/get", FakeMaServer.Fault.CloseConnection())
        assertEquals("Speaker 1", c.player("up1").name)
        assertEquals(2, fake.commandsReceived("players/get").size)
        assertEquals(2, fake.authCount.get())
        c.close()
    }

    @Test fun everyIdempotentReadIsCoveredByTheRetry() {
        fake.dsp["up1"] = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
        fake.queues["up1"] = FakeMaServer.obj("""{"queue_id":"up1","state":"idle"}""")
        val c = conn()
        c.connected()
        for ((cmd, call) in listOf<Pair<String, () -> Any?>>(
            "players/all" to { c.players() },
            "players/get" to { c.player("up1") },
            "player_queues/get" to { c.queue("up1") },
            "config/players/dsp/get" to { c.getDsp("up1") },
            "config/dsp_presets/get" to { c.getPresets() },
            "player_queues/stop" to { c.stop("up1") },
            "player_queues/clear" to { c.clearQueue("up1") },
        )) {
            fake.fault(cmd, FakeMaServer.Fault.DropConnection)
            call()
            assertEquals(2, fake.commandsReceived(cmd).size, "$cmd must be sent again once after the reconnect")
        }
        c.close()
    }

    @Test fun aSecondConnectionFailureIsReportedNotRetriedForever() {
        val c = conn()
        c.connected()
        fake.fault("players/get", FakeMaServer.Fault.DropConnection, times = 2)
        assertThrows(MaConnectionException::class.java) { c.player("up1") }
        assertEquals(2, fake.commandsReceived("players/get").size)
        c.close()
    }

    @Test fun aServerErrorIsNotRetried() {
        val c = conn()
        c.connected()
        val e = assertThrows(MaCommandException::class.java) { c.player("nobody") }
        assertEquals(10, e.errorCode)
        assertEquals(1, fake.commandsReceived("players/get").size)
        assertEquals(1, fake.authCount.get())
        c.close()
    }

    @Test fun aWriteIsNeverRepeatedByTheConnection() {
        val c = conn()
        c.connected()
        fake.fault("player_queues/play_media", FakeMaServer.Fault.CloseConnection())
        assertThrows(MaConnectionException::class.java) { c.connected().playMedia("up1", "https://ha.example/x.wav") }
        assertEquals(1, fake.commandsReceived("player_queues/play_media").size)
        c.close()
    }

    @Test fun aFixedConnectionNeverReconnects() {
        val client = MaClient(fake.url, fake.adminToken, fake.httpClient, timeoutMs = 3_000); client.connect()
        val c = MaConnection.fixed(client)
        assertFalse(c.canReconnect)
        fake.closeAllSockets()
        assertTrue(waitUntil { !client.isOpen })
        assertSame(client, c.connected())
        assertThrows(MaConnectionException::class.java) { c.player("up1") }
        assertEquals(1, fake.authCount.get())
        client.close()
    }

    @Test fun aBadTokenFailsToConnectAndIsReportedAsAnEvent() {
        val c = conn(token = "wrong")
        assertThrows(MaAuthException::class.java) { c.connected() }
        assertTrue(events.any { it.startsWith("MA connect failed: MaAuthException") }, events.toString())
        assertFalse(c.isOpen)
    }

    @Test fun noTokenStoredIsAClearError() {
        val c = MaConnection({ fake.url }, { null }, fake.httpClient, 3_000, onEvent = { events += it })
        val e = assertThrows(IllegalStateException::class.java) { c.connected() }
        assertTrue(e.message!!.contains("No Music Assistant token"))
    }

    @Test fun noEventEverContainsTheToken() {
        val c = conn(); c.connected(); fake.closeAllSockets(); waitUntil { !c.isOpen }; c.connected()
        assertTrue(events.none { it.contains(fake.adminToken) }, events.toString())
        c.close()
    }

    @Test fun reconnectReplacesTheClient() {
        val c = conn()
        val a = c.connected()
        val b = c.reconnect("user requested")
        assertNotSame(a, b); assertFalse(a.isOpen); assertTrue(b.isOpen)
        assertTrue(events.any { it.endsWith("(user requested)") })
        c.close()
    }

    @Test fun serverEventsReachTheListenersAlsoAfterAReconnect() {
        val c = conn()
        val got = java.util.concurrent.LinkedBlockingQueue<String>()
        val l: (kotlinx.serialization.json.JsonObject) -> Unit = { got.add(it["event"].toString() + ":" + it["object_id"].toString() + ":" + it["data"].toString()) }
        c.addEventListener(l)
        c.connected()
        val data = FakeMaServer.obj("""{"volume_level":30,"volume_muted":false}""")
        fake.pushEvent("player_updated", "up1", data)
        assertEquals("\"player_updated\":\"up1\":$data", got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        fake.closeAllSockets(); assertTrue(waitUntil { !c.isOpen }); c.connected()
        fake.pushEvent("player_updated", "up1", data)
        assertEquals("\"player_updated\":\"up1\":$data", got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        c.removeEventListener(l)
        fake.pushEvent("player_updated", "up1", data)
        assertNull(got.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS))
        c.close()
    }
}
