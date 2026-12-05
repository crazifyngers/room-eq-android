package app.roomeq.android.ma

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * `players/cmd/volume_set {player_id, volume_level}`, as Music Assistant 2.10.15 defines it (players/controller.py:942-961): an integer 0-100,
 * answered with null at once, the player's own `volume_level` (an integer) follows. An unavailable player is ignored without an error.
 */
class MaVolumeSetTest {
    private lateinit var fake: FakeMaServer
    @BeforeEach fun up() { fake = FakeMaServer().also { it.start() }; fake.players["up1"] = FakeMaServer.player("up1", "Living Room", volume = 32) }
    @AfterEach fun down() = fake.stop()
    private fun client() = MaClient(fake.url, fake.adminToken, fake.httpClient, timeoutMs = 5_000).also { it.connect() }

    @Test fun sendsTheCommandWithTheServerArgNamesAndIntegerLevel() {
        client().use { it.setVolume("up1", 35) }
        val sent = fake.commandsReceived("players/cmd/volume_set").single()
        assertEquals("""{"player_id":"up1","volume_level":35}""", sent["args"]!!.jsonObject.toString())
        client().use { assertEquals(35.0, it.player("up1").volumeLevel) }
    }

    @Test fun readsThe2_10_15PlayerShapeBack() {
        fake.players["up1"] = FakeMaServer.obj("""{"player_id":"up1","provider":"universal_player","type":"player","name":"Living Room","available":true,"playback_state":"idle","synced_to":null,"group_members":[],"supported_features":["volume_set","play_media"],"volume_control":"native","active_source":"up1","volume_level":32,"volume_muted":false,"powered":true}""")
        client().use { c -> c.setVolume("up1", 0); assertEquals(0.0, c.player("up1").volumeLevel); c.setVolume("up1", 100); assertEquals("100", c.player("up1").volumeText) }
    }

    @Test fun rejectsAnOutOfRangeLevelBeforeSending() {
        client().use { c -> assertThrows(IllegalArgumentException::class.java) { c.setVolume("up1", 101) }; assertThrows(IllegalArgumentException::class.java) { c.setVolume("up1", -1) } }
        assertEquals(0, fake.commandsReceived("players/cmd/volume_set").size)
    }

    @Test fun anUnavailablePlayerIsIgnoredByTheServerSoTheCallerMustReadBack() {
        fake.players["up1"] = FakeMaServer.player("up1", "Living Room", volume = 32, available = false)
        client().use { c -> c.setVolume("up1", 50); assertEquals(32.0, c.player("up1").volumeLevel) }
    }

    @Test fun aReadOnlyUserGetsTheScopeError() {
        // volume_set needs players.control; the fake treats only the admin token as allowed to write
        val c = MaClient(fake.url, fake.readOnlyToken, fake.httpClient, timeoutMs = 5_000).also { it.connect() }
        c.use { assertThrows(MaException::class.java) { it.setVolume("up1", 50) } }
        assertEquals(32.0, MaClient(fake.url, fake.adminToken, fake.httpClient, timeoutMs = 5_000).also { it.connect() }.use { it.player("up1").volumeLevel })
    }

    @Test fun connectionDoesNotRetryAfterALostAnswer() {
        val conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 600)
        fake.fault("players/cmd/volume_set", FakeMaServer.Fault.Silent)
        assertThrows(MaConnectionException::class.java) { conn.setVolume("up1", 40) }
        assertEquals(1, fake.commandsReceived("players/cmd/volume_set").size)
        conn.close()
    }
}
