package app.roomeq.android.ma

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class MaClientTest {
    private lateinit var fake: FakeMaServer

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players["up1"] = FakeMaServer.player("up1", "Speaker 1")
        fake.players["up2"] = FakeMaServer.player("up2", "Speaker 2", syncedTo = "up9")
        fake.players["up9"] = FakeMaServer.player("up9", "Living Room", members = listOf("up2"))
        fake.players["upg"] = FakeMaServer.player("upg", "Multi", members = listOf("a"), features = listOf("multi_device_dsp"))
    }

    @AfterEach fun down() = fake.stop()

    private fun client(token: String = fake.adminToken) = MaClient(fake.url, token, fake.httpClient, timeoutMs = 5_000)

    @Test fun refusesPlainTextUrls() {
        assertThrows(MaInsecureUrlException::class.java) { MaClient("ws://ma.example/ws", "t") }
        assertThrows(MaInsecureUrlException::class.java) { MaClient("http://ma.example", "t") }
        assertThrows(MaInsecureUrlException::class.java) { MaClient("ma.example", "t") }
        assertEquals("wss://ma.example/ws", MaClient("https://ma.example", "t").wsUrl)
        assertEquals("wss://ma.example:8443/ws", MaClient("wss://ma.example:8443/ws/", "t").wsUrl)
    }

    @Test fun connectHandlesServerInfoAndAuth() {
        client().use { c ->
            val info = c.connect()
            assertEquals("2.10.8", info.serverVersion); assertEquals(65, info.schemaVersion)
            assertEquals("admin", c.user!!["username"]!!.jsonPrimitive.content)
            // auth must be the first command (websocket_client.py:212)
            assertEquals("auth", fake.received.first()["command"]!!.jsonPrimitive.content)
        }
    }

    @Test fun badTokenIsAuthError() {
        val e = assertThrows(MaAuthException::class.java) { client("nope").connect() }
        assertEquals(23, e.errorCode)
    }

    @Test fun missingAdminScopeIsClearError() {
        client(fake.readOnlyToken).use { c ->
            c.connect()
            c.getDsp("up1") // read works
            val e = assertThrows(MaMissingScopeException::class.java) { c.saveDsp("up1", FakeMaServer.obj(FakeMaServer.EMPTY_DSP)) }
            assertEquals(22, e.errorCode)
            assertTrue(e.message!!.contains("ADMIN"))
            assertThrows(MaMissingScopeException::class.java) { c.savePreset("x", FakeMaServer.obj(FakeMaServer.EMPTY_DSP)) }
        }
    }

    @Test fun unknownCommandSurfacesServerError() {
        client().use { c ->
            c.connect()
            val e = assertThrows(MaCommandException::class.java) { c.command("nope/nothing") }
            assertEquals(12, e.errorCode)
        }
    }

    @Test fun playersAndGroupedDetection() {
        client().use { c ->
            c.connect()
            val all = c.players().associateBy { it.playerId }
            assertEquals(4, all.size)
            assertFalse(all.getValue("up1").dspForcedOffByGroup)
            assertTrue(all.getValue("up2").dspForcedOffByGroup)   // follower (synced_to set)
            assertTrue(all.getValue("up9").dspForcedOffByGroup)   // leader with a member
            assertFalse(all.getValue("upg").dspForcedOffByGroup)  // multi_device_dsp feature keeps DSP
            c.requireUngrouped(c.player("up1"))
            val e = assertThrows(MaGroupedPlayerException::class.java) { c.requireUngrouped(c.player("up2")) }
            assertEquals("up2", e.playerId)
            assertTrue(e.message!!.contains("grouped"))
        }
    }

    @Test fun plainHttpIsSentOnlyForTheAppsOwnTestSoundServer() {
        val own = "http://192.168.1.50:41234/s/0123456789abcdef0123456789abcdef/"
        client().use { c ->
            c.connect()
            c.playMedia("up1", own + "sweep.wav?v=1", ownServer = own)
            for ((url, server) in listOf(
                own + "sweep.wav?v=1" to null,                                   // no server of ours running
                "http://plain/x.wav" to own,                                     // another host
                "http://192.168.1.50:41235/s/0123456789abcdef0123456789abcdef/sweep.wav" to own,   // another port
                "http://192.168.1.50:41234/s/other/sweep.wav" to own,            // another path token
                "file:///x.wav" to own,
            )) assertThrows(IllegalArgumentException::class.java, { c.playMedia("up1", url, ownServer = server) }, "$url with $server")
            c.playMedia("up1", "https://ha.example/x.wav", ownServer = own)
        }
        assertEquals(2, fake.commandsReceived("player_queues/play_media").size, "only the two allowed ones were sent")
    }

    @Test fun playMediaSendsQueueIdUrlAndReplace() {
        client().use { c ->
            c.connect()
            c.playMedia("up1", "https://ha.example/local/room-eq/sweep.wav?v=1")
            val m = fake.commandsReceived("player_queues/play_media").single()["args"]!!.jsonObject
            assertEquals("up1", m["queue_id"]!!.jsonPrimitive.content)
            assertEquals("https://ha.example/local/room-eq/sweep.wav?v=1", m["media"]!!.jsonPrimitive.content)
            assertEquals("replace", m["option"]!!.jsonPrimitive.content)
            assertThrows(IllegalArgumentException::class.java) { c.playMedia("up1", "http://plain/x.wav") }
            c.stop("up1")
            assertEquals("up1", fake.commandsReceived("player_queues/stop").single()["args"]!!.jsonObject["queue_id"]!!.jsonPrimitive.content)
            assertNull(c.queue("up1"))
        }
    }

    @Test fun partialResultChunksAreJoined() {
        fake.chunkedCommands = setOf("players/all")
        client().use { c -> c.connect(); assertEquals(4, c.players().size) }
    }

    @Test fun eventsAreDelivered() {
        client().use { c ->
            val got = java.util.concurrent.LinkedBlockingQueue<String>()
            c.addEventListener { got.add(it["event"]!!.jsonPrimitive.content + ":" + it["object_id"]!!.jsonPrimitive.content) }
            c.connect()
            fake.pushEvent("player_dsp_config_updated", "up1")
            assertEquals("player_dsp_config_updated:up1", got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        }
    }

    @Test fun commandAfterCloseFails() {
        val c = client(); c.connect(); c.close()
        assertThrows(MaConnectionException::class.java) { c.getDsp("up1") }
        assertFalse(c.isOpen)
    }

    // ---- a socket MA closed must be noticed at once, not after the command timeout --------------------------------

    private fun waitUntil(ms: Long = 5_000, cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    @Test fun isOpenOnlyBetweenConnectAndClose() {
        val c = client()
        assertFalse(c.isOpen)
        c.connect(); assertTrue(c.isOpen)
        c.close(); assertFalse(c.isOpen)
    }

    @Test fun serverCloseFrameClosesTheClientWithoutAnyPendingCall() {
        client().use { c ->
            c.connect(); assertTrue(c.isOpen)
            fake.closeAllSockets(1001, "going away")
            assertTrue(waitUntil { !c.isOpen }, "onClosing must mark the client closed")
            assertTrue(c.closedBecause!!.contains("1001"), c.closedBecause)
            val e = assertThrows(MaConnectionException::class.java) { c.player("up1") }
            assertTrue(e.message!!.contains("socket closed"), e.message)
        }
    }

    @Test fun serverCloseFrameFailsAWaitingCallAtOnceNotAfterTheTimeout() {
        val c = MaClient(fake.url, fake.adminToken, fake.httpClient, timeoutMs = 20_000)
        c.connect()
        fake.fault("players/get", FakeMaServer.Fault.CloseConnection(1001, "going away"))
        val t0 = System.nanoTime()
        val e = assertThrows(MaConnectionException::class.java) { c.player("up1") }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 5_000, "took $ms ms: the call must fail when the close frame arrives, not wait for its 20 s timeout")
        assertTrue(e.message!!.contains("closed by the server"), e.message)
        assertFalse(c.isOpen)
        c.close()
    }

    @Test fun tcpDropWithoutCloseFrameFailsAWaitingCallAtOnce() {
        val c = MaClient(fake.url, fake.adminToken, fake.httpClient, timeoutMs = 20_000)
        c.connect()
        fake.fault("players/get", FakeMaServer.Fault.DropConnection)
        val t0 = System.nanoTime()
        assertThrows(MaConnectionException::class.java) { c.player("up1") }
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000)
        assertFalse(c.isOpen)
        c.close()
    }

    @Test fun tcpDropWithoutPendingCallClosesTheClient() {
        client().use { c ->
            c.connect()
            fake.dropAllSockets()
            assertTrue(waitUntil { !c.isOpen })
        }
    }

    @Test fun silentServerTimesOutAndTheClientIsClosedSoNobodyReusesIt() {
        val c = MaClient(fake.url, fake.adminToken, fake.httpClient, timeoutMs = 2_000)
        c.connect()
        fake.fault("players/get", FakeMaServer.Fault.Silent)
        val e = assertThrows(MaConnectionException::class.java) { c.player("up1") }
        assertEquals("'players/get' timed out after 2000 ms", e.message)
        assertFalse(c.isOpen, "a socket that did not answer is not trusted again")
        c.close()
    }

    @Test fun addressesShownInEventsHaveNoCredentialsQueryOrFragment() {
        assertEquals("wss://ma.example:8443/ws", MaClient.safeUrl("wss://user:secret@ma.example:8443/ws?token=abc#frag"))
        assertEquals("wss://ma.example/ws", MaClient.safeUrl("wss://ma.example/ws"))
        assertEquals("wss://ma.example/ws", MaClient.safeUrl("wss://tok3n@ma.example/ws"))
        assertEquals("(unreadable address)", MaClient.safeUrl("not a url"))
        // and the connection event of a client given such an address keeps them out
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val url = fake.url.replace("wss://", "wss://user:secret@")
        val c = MaConnection({ url }, { fake.adminToken }, fake.httpClient, 5_000, onEvent = { events += it })
        c.connected()
        assertTrue(events.any { it.startsWith("MA connecting to wss://localhost:") }, events.toString())
        assertTrue(events.none { it.contains("secret") || it.contains(fake.adminToken) }, events.toString())
        c.close()
    }

    @Test fun volumeLevelIntegerFiftyIsShownAsFifty() {
        fake.players["upv"] = FakeMaServer.player("upv", "Living Room", volume = 50, powered = true, muted = false)
        fake.players["upn"] = FakeMaServer.player("upn", "No volume")
        client().use { c ->
            c.connect()
            val p = c.player("upv")
            assertEquals(50.0, p.volumeLevel)
            assertEquals("50", p.volumeText)
            assertEquals(true, p.powered); assertEquals(false, p.volumeMuted)
            assertEquals("?", c.player("upn").volumeText)
            assertNull(c.player("upn").volumeLevel)
        }
    }
}
