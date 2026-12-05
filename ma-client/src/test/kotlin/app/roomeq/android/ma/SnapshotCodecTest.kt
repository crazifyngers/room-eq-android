package app.roomeq.android.ma

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** The undo entries and the fingerprint history as the phone stores them (pure JSON / lists: the prefs classes only call these). */
class SnapshotCodecTest {
    private val cfg = FakeMaServer.obj(FakeMaServer.LIVING_ROOM_DSP)
    private val pid = "up4e"

    @Test fun anEntryWrittenByV021HasNoOwnershipAndReadsAsUnknown() {
        // exactly the shape v0.2.1's PrefsSnapshotStore wrote: label, t, config
        val legacy = JsonArray(listOf(kotlinx.serialization.json.buildJsonObject {
            put("label", kotlinx.serialization.json.JsonPrimitive("apply Flat (raw)")); put("t", kotlinx.serialization.json.JsonPrimitive(1764800000000L)); put("config", cfg)
        })).toString()
        val l = SnapshotCodec.decode(pid, legacy)
        assertEquals(1, l.size)
        assertEquals("apply Flat (raw)", l[0].label); assertEquals(1764800000000L, l[0].takenAtMillis)
        assertEquals(cfg, l[0].config); assertEquals(pid, l[0].playerId)
        assertFalse(l[0].ownershipKnown); assertNull(l[0].fingerprint)
    }

    @Test fun anEntryWithAFilterOfOursRoundTrips() {
        val s = DspSnapshot(pid, "apply B", 5L, cfg, OurFingerprint(pid, 1, "ab".repeat(32)), ownershipKnown = true)
        val back = SnapshotCodec.decode(pid, SnapshotCodec.encode(listOf(s)))
        assertEquals(listOf(s), back)
    }

    @Test fun anEntryKnownToHaveNoFilterOfOursRoundTripsAsKnownNone() {
        val s = DspSnapshot(pid, "apply A", 5L, cfg, null, ownershipKnown = true)
        val back = SnapshotCodec.decode(pid, SnapshotCodec.encode(listOf(s))).single()
        assertTrue(back.ownershipKnown); assertNull(back.fingerprint)
        // and it is different from "unknown" on disk
        val o = Json.parseToJsonElement(SnapshotCodec.encode(listOf(s))).jsonArray[0].jsonObject
        assertEquals("true", o["own"]!!.jsonPrimitive.content); assertFalse(o.containsKey("fp"))
    }

    @Test fun onlyTheLastTwentyEntriesAreKept() {
        val l = (1..25).map { DspSnapshot(pid, "w$it", it.toLong(), cfg, null, true) }
        val back = SnapshotCodec.decode(pid, SnapshotCodec.encode(l))
        assertEquals(20, back.size)
        assertEquals("w6", back.first().label); assertEquals("w25", back.last().label)
    }

    @Test fun aCorruptFingerprintInAnEntryReadsAsNone() {
        val txt = """[{"label":"x","t":1,"config":{"enabled":true,"filters":[]},"own":true,"fp":{"i":"two","h":null}}]"""
        val e = SnapshotCodec.decode(pid, txt).single()
        assertTrue(e.ownershipKnown); assertNull(e.fingerprint)
    }

    // ------------------------------------------------------------------ the fingerprint history (last 20 per speaker)

    @Test fun theHistoryKeepsUniqueHashesNewestLastAndTwentyAtMost() {
        var h = emptyList<String>()
        for (i in 1..25) h = FingerprintHistory.append(h, "h$i")
        assertEquals(20, h.size); assertEquals("h6", h.first()); assertEquals("h25", h.last())
        h = FingerprintHistory.append(h, "h10")
        assertEquals("h10", h.last()); assertEquals(1, h.count { it == "h10" }); assertEquals(20, h.size)
    }

    @Test fun theHistoryTextRoundTripsAndIgnoresBlanks() {
        val h = listOf("a1", "b2", "c3")
        assertEquals(h, FingerprintHistory.decode(FingerprintHistory.encode(h)))
        assertEquals(emptyList<String>(), FingerprintHistory.decode(null))
        assertEquals(listOf("a1", "c3"), FingerprintHistory.decode("a1,, ,c3"))
    }

    @Test fun everyPutAddsToTheHistoryAndTheCurrentOneIsAlwaysIn() {
        val st = InMemoryFingerprintStore()
        assertTrue(st.history(pid).isEmpty())
        st.put(OurFingerprint(pid, 1, "aa")); st.put(OurFingerprint(pid, 2, "bb")); st.put(OurFingerprint(pid, 1, "aa"))
        assertEquals(listOf("bb", "aa"), st.history(pid))
        assertEquals("aa", st.get(pid)!!.hash)
        st.remove(pid)
        assertEquals(listOf("bb", "aa"), st.history(pid), "removing the fingerprint keeps the record of what was committed")
        for (i in 1..25) st.put(OurFingerprint(pid, 0, "x$i"))
        assertEquals(20, st.history(pid).size)
        assertEquals("x25", st.history(pid).last())
    }
}
