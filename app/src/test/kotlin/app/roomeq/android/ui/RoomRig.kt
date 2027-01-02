package app.roomeq.android.ui

import app.roomeq.android.AppState
import app.roomeq.android.SessionActivity
import app.roomeq.android.engine.AudioInput
import app.roomeq.android.engine.FakeRoom
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.MaStimulusPlayer
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.MeasurementEngine
import app.roomeq.android.engine.RoomPlayer
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.StimulusLayout
import app.roomeq.android.engine.StimulusSet
import app.roomeq.android.engine.StimulusSpec
import app.roomeq.android.engine.StimulusUrls
import app.roomeq.android.engine.UrlSource
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.MaConnection
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The session screen [a] on [session], measuring for real: its engine talks to a fake Music Assistant and hears a simulated room
 * ([FakeRoom]). The app's own writes (Apply, refine) go to the same fake server, with the app's own record of which filters are its.
 */
internal class RoomRig(
    val a: SessionActivity, session: SavedSession, outcomes: Map<String, FitOutcome> = emptyMap(),
    /** The microphone the engine records from: the room's, or a test's stand-in around it. */
    input: (FakeRoom) -> AudioInput = { it },
) {
    val pid = session.playerId
    val fake = FakeMaServer()
    private val conn: MaConnection
    val room: FakeRoom
    val engine: MeasurementEngine
    /** Every line the engine reported. */
    val said = CopyOnWriteArrayList<String>()
    private val appConnection = AppState::class.java.getDeclaredField("connection").apply { isAccessible = true }
    private val connectionBefore: Any?

    init {
        forget()
        fake.players[pid] = FakeMaServer.player(pid, session.speakerName, volume = session.volumeText.removeSuffix("%").trim().toInt(), powered = true)
        // Music Assistant's DSP is on, with nothing in it: with it off, Apply and a refine pass first ask whether to turn it on
        fake.dsp[pid] = FakeMaServer.obj(FakeMaServer.EMPTY_DSP.replace("\"enabled\":false", "\"enabled\":true"))
        fake.start()
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 3_000)
        connectionBefore = appConnection.get(AppState)
        appConnection.set(AppState, conn)
        val base = "https://ha.example.invalid/local/room-eq/"
        val stimuli = StimulusSet(48_000, { StimulusSpec.pinkPeriod(it) }, object : UrlSource {
            override fun urls(rate: Int, layout: StimulusLayout): StimulusUrls {
                val sfx = layout.suffix
                return StimulusUrls("${base}roomeq-sweep-48k-5s-ref-v2$sfx.wav", "${base}roomeq-sweep-48k-5s-ref-m6db-v2$sfx.wav", "${base}roomeq-pink-48k-p65536-70s-v1$sfx.wav")
            }
        })
        room = FakeRoom(fake, pid, stimuli, seed = 5)
        a.previewSession(session, outcomes)
        a.modeMoving = session.settings.mode == MeasureMode.MOVING_MIC
        a.sweeps = session.settings.sweepsPerSpot
        a.mmSeconds = session.settings.movingMicSeconds
        a.highPassView.set(session.settings.highPass)
        a.otherEqView.set(session.settings.otherEq)
        engine = MeasurementEngine(conn, DspService(conn, AppState.editor, AppState.snapshots), AppState.editor, input(room), stimuli, room,
            { RoomPlayer(MaStimulusPlayer(conn, it), room) }, { m -> said += m; a.uiView.post { a.progress(m) } })
        a.engine = engine
    }

    private fun filters(config: JsonObject, type: String): List<Boolean> = (config["filters"] as JsonArray).map { it.jsonObject }
        .filter { it["type"]!!.jsonPrimitive.content == type }.map { it["enabled"]!!.jsonPrimitive.content.toBoolean() }

    private fun running(config: JsonObject) = config["enabled"]!!.jsonPrimitive.content.toBoolean()

    /** This app's fit runs in [config] (the only parametric EQ a fake speaker here ever has is the app's). */
    fun fitOn(config: JsonObject = fake.dsp[pid]!!) = running(config) && filters(config, "parametric_eq").any { it }

    /** The high-pass runs in [config]. */
    fun highPassOn(config: JsonObject = fake.dsp[pid]!!) = running(config) && filters(config, "high_low_pass").any { it }

    /** What an earlier test of this JVM recorded about the same speaker id. */
    private fun forget() {
        AppState.fingerprints.remove(pid); AppState.fingerprints.remove(AppState.editor.hpKey(pid))
        AppState.fingerprints.clearPending(pid); AppState.fingerprints.clearPending(AppState.editor.hpKey(pid))
        while (AppState.snapshots.pop(pid) != null) { }
    }

    fun close() {
        engine.cancel()
        appConnection.set(AppState, connectionBefore)
        conn.close(); fake.stop()
        forget()
    }
}
