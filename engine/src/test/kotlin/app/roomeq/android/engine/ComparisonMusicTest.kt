package app.roomeq.android.engine

import app.roomeq.android.ma.FakeMaServer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Random

/** A/B and blind ABX listen to the speaker's own queue: they never play a test sound, and leave the music as the user had it. */
class ComparisonMusicTest {
    private val fix = LevelMatchFixture()
    private val kv = InMemoryKeyValue()

    @BeforeEach fun up() { fix.up() }
    @AfterEach fun down() { fix.down() }

    private fun state(s: String) { fix.fake.players[fix.pid] = FakeMaServer.player(fix.pid, fix.speaker, volume = 50, state = s) }
    private fun queue(vararg titles: Pair<String, String?>) {
        fix.fake.queueItemLists[fix.pid] = titles.mapIndexed { i, t -> FakeMaServer.queueItem(fix.pid, t.first, t.second, i) }
        fix.fake.queues[fix.pid] = buildJsonObject { put("queue_id", fix.pid); put("items", titles.size); put("current_index", 0) }
    }
    private fun playerState() = fix.fake.players.getValue(fix.pid)["playback_state"]!!.jsonPrimitive.content
    private fun names() = fix.fake.received.map { it["command"]!!.jsonPrimitive.content }
    private fun controller(seed: Long = 7) = ComparisonController(fix.dsp, ComparisonMarker(kv), pause = {}, random = Random(seed), music = MaMusicPort(fix.conn))
    private val a get() = fix.entry("Uncorrected")
    private val b get() = fix.entry("Harman")
    private fun prepared(s: String) { state(s); queue("Song One" to "The Band", "Song Two" to null); fix.fake.resetCounters() }

    @Test fun `a playing queue keeps playing, no test sound is requested and the end leaves it playing`() {
        prepared("playing")
        for (mode in listOf(ComparisonMode.SIGHTED, ComparisonMode.BLIND_ABX)) {
            val c = controller()
            c.start(fix.pid, a, b, mode)
            assertEquals(MusicKind.PLAYING, c.view().music!!.kind); assertEquals("Song One \u2013 The Band", c.view().music!!.label); assertFalse(c.view().canPlay)
            c.pressA(); c.pressB(); if (mode == ComparisonMode.BLIND_ABX) c.pressX()
            c.stop()
            assertEquals("playing", playerState(), "$mode: left playing")
        }
        val n = names()
        for (cmd in listOf("player_queues/play_media", "player_queues/stop", "player_queues/clear", "player_queues/pause", "player_queues/resume")) assertFalse(cmd in n, "no $cmd: $n")
        assertTrue(fix.fake.streamRestartCount(fix.pid) > 0, "every DSP save while playing restarts the stream")
        assertFalse(fix.liveGainOn()); assertTrue(fix.liveEquals(fix.before))
    }

    @Test fun `a paused queue shows what is queued, nothing plays before Play, Play resumes it and it is paused again at the end`() {
        prepared("paused")
        val c = controller()
        c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        val v = c.view()
        assertEquals(MusicKind.QUEUED, v.music!!.kind); assertEquals("The Band", v.music!!.artist)
        assertTrue(v.canPlay); assertFalse(v.canPressA); assertFalse(v.canPressB)
        assertThrows(MusicNotPlayingException::class.java) { c.pressB() }
        assertTrue(c.isRunning, "a refused press does not end the run")
        assertEquals("paused", playerState()); assertFalse("player_queues/resume" in names(), "nothing is resumed before the tap")
        assertEquals(0, fix.fake.streamRestartCount(fix.pid))
        c.playMusic()
        assertEquals(1, names().count { it == "player_queues/resume" }); assertEquals("playing", playerState())
        assertTrue(c.view().canPressA); assertFalse(c.view().canPlay)
        c.pressB(); c.pressA()
        c.stop()
        assertEquals("paused", playerState(), "paused again at the end")
        assertEquals(1, names().count { it == "player_queues/pause" })
        val n = names()
        assertTrue(n.lastIndexOf("player_queues/pause") < n.lastIndexOf("config/players/dsp/save"), "paused before the DSP is put back, so the restore restarts nothing")
        assertEquals(2, fix.fake.streamRestartCount(fix.pid), "only the two switches after Play restarted the stream")
        assertFalse("player_queues/play_media" in n)
        assertFalse(fix.liveGainOn()); assertTrue(fix.liveEquals(fix.before))
    }

    @Test fun `a paused queue that was never played stays paused and untouched at the end`() {
        prepared("idle")
        val c = controller(); c.start(fix.pid, a, b, ComparisonMode.BLIND_ABX)
        assertEquals(MusicKind.QUEUED, c.view().music!!.kind); assertFalse(c.view().canPressX)
        c.stop()
        assertEquals("idle", playerState())
        assertFalse("player_queues/resume" in names()); assertFalse("player_queues/pause" in names())
    }

    @Test fun `an empty queue says to start music first, with no Play button and nothing changed on the speaker`() {
        state("idle"); fix.fake.queues.remove(fix.pid); fix.fake.queueItemLists.remove(fix.pid); fix.fake.resetCounters()
        val c = controller()
        val e = assertThrows(NoMusicException::class.java) { c.start(fix.pid, a, b, ComparisonMode.SIGHTED) }
        assertEquals("Start some music on Living Room in Music Assistant, then come back", e.message)
        assertEquals(0, fix.fake.dspSaveCount(fix.pid)); assertNull(kv.get(ComparisonMarker.key(fix.pid))); assertFalse(c.isRunning)
        assertEquals(MusicKind.EMPTY, MaMusicPort(fix.conn).read(fix.pid).kind)
        assertFalse(names().any { it.startsWith("player_queues/") && it != "player_queues/get" && it != "player_queues/items" })
    }

    @Test fun `the switch sequence is the same for the same and for a different preset`() {
        prepared("playing")
        val c = controller(); c.start(fix.pid, a, b, ComparisonMode.SIGHTED)
        fun seq(press: () -> Unit): List<String> { val from = fix.fake.received.size; press(); return names().drop(from) }
        val same = seq { c.pressA() }        // A is already live
        val other = seq { c.pressB() }       // a different preset
        val back = seq { c.pressA() }
        assertEquals(same, other); assertEquals(same, back)
        assertEquals(1, same.count { it == "config/players/dsp/save" })
        assertFalse(same.any { it == "player_queues/play_media" || it == "player_queues/resume" || it == "player_queues/pause" })
        c.stop()
    }

    @Test fun `title and artist come from the current item, or from the items list when the queue does not carry it`() {
        prepared("paused")
        val s = MaMusicPort(fix.conn).read(fix.pid)
        assertEquals("Song One", s.title); assertEquals("The Band", s.artist); assertEquals(2, s.items)
        fix.fake.queues[fix.pid] = buildJsonObject { put("queue_id", fix.pid); put("items", 2); put("current_index", 1) }
        val t = MaMusicPort(fix.conn).read(fix.pid)
        assertEquals("Song Two", t.title); assertNull(t.artist); assertEquals("Song Two", t.label)
    }
}
