package app.roomeq.android.ma

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The player flags MA sends with every player (music_assistant_models 1.1.205 player.py: `enabled` true, `hide_in_ui` false, `private`
 * false), each read with MA's default when an older server leaves the key out, and players/all asking for disabled players too.
 */
class MaPlayerFlagsTest {
    private fun parse(extraJson: String) = MaPlayer.fromJson(FakeMaServer.player("player_a", "Speaker A", extraJson = extraJson))

    @Test fun eachFlagIsReadWhenPresent() {
        val disabled = parse(""","enabled":false,"hide_in_ui":false,"private":false""")
        assertFalse(disabled.enabled); assertFalse(disabled.hideInUi); assertFalse(disabled.isPrivate); assertTrue(disabled.hiddenInMa)
        val hidden = parse(""","enabled":true,"hide_in_ui":true,"private":false""")
        assertTrue(hidden.enabled); assertTrue(hidden.hideInUi); assertFalse(hidden.isPrivate); assertTrue(hidden.hiddenInMa)
        val priv = parse(""","enabled":true,"hide_in_ui":false,"private":true""")
        assertTrue(priv.enabled); assertFalse(priv.hideInUi); assertTrue(priv.isPrivate); assertTrue(priv.hiddenInMa)
        val normal = parse(""","enabled":true,"hide_in_ui":false,"private":false""")
        assertTrue(normal.enabled); assertFalse(normal.hideInUi); assertFalse(normal.isPrivate); assertFalse(normal.hiddenInMa)
    }

    @Test fun eachMissingFlagTakesMaDefault() {
        val none = parse("")
        assertTrue(none.enabled); assertFalse(none.hideInUi); assertFalse(none.isPrivate); assertFalse(none.hiddenInMa)
        // one key at a time missing, the others set away from their defaults
        val noEnabled = parse(""","hide_in_ui":true,"private":true""")
        assertTrue(noEnabled.enabled); assertTrue(noEnabled.hideInUi); assertTrue(noEnabled.isPrivate)
        val noHide = parse(""","enabled":false,"private":true""")
        assertFalse(noHide.enabled); assertFalse(noHide.hideInUi); assertTrue(noHide.isPrivate)
        val noPrivate = parse(""","enabled":false,"hide_in_ui":true""")
        assertFalse(noPrivate.enabled); assertTrue(noPrivate.hideInUi); assertFalse(noPrivate.isPrivate)
        // a null value counts as missing
        val nulls = parse(""","enabled":null,"hide_in_ui":null,"private":null""")
        assertTrue(nulls.enabled); assertFalse(nulls.hideInUi); assertFalse(nulls.isPrivate)
    }

    private lateinit var fake: FakeMaServer

    @BeforeEach fun up() {
        fake = FakeMaServer(); fake.start()
        fake.players["player_a"] = FakeMaServer.player("player_a", "Speaker A")
        fake.players["player_b"] = FakeMaServer.player("player_b", "Speaker B", available = false, extraJson = ""","enabled":false""")
        fake.players["player_c"] = FakeMaServer.player("player_c", "Speaker C", extraJson = ""","enabled":true,"hide_in_ui":true""")
    }

    @AfterEach fun down() = fake.stop()

    @Test fun playersAllAsksForDisabledPlayersToo() {
        MaClient(fake.url, fake.adminToken, fake.httpClient, timeoutMs = 5_000).use { c ->
            c.connect()
            val all = c.players().associateBy { it.playerId }
            assertEquals(setOf("player_a", "player_b", "player_c"), all.keys)
            assertFalse(all.getValue("player_b").enabled)
            assertTrue(all.getValue("player_c").hideInUi)
            val args = fake.commandsReceived("players/all").single()["args"]!!.jsonObject
            assertEquals("true", args["return_disabled"]!!.jsonPrimitive.content)
        }
    }
}
