package app.roomeq.android.engine

import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.FakeMaServer
import app.roomeq.android.ma.InMemoryFingerprintStore
import app.roomeq.android.ma.InMemorySnapshotStore
import app.roomeq.android.ma.JsonCanon
import app.roomeq.android.ma.MaConnection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Random
import kotlin.math.pow

/**
 * A fake Music Assistant with a speaker "Living Room" and a set of presets that differ in level by a known amount (the preamp of their
 * parametric_eq), a DSP service on it, and a simulated room whose level follows the live chain. Nothing is played.
 */
class LevelMatchFixture(val setPreamps: Map<String, Double> = mapOf("Uncorrected" to 0.0, "Harman" to -2.5, "Warm" to 1.2)) {
    val pid = "up4e"
    val speaker = "Living Room"
    val fake = FakeMaServer()
    lateinit var conn: MaConnection
    val store = InMemoryFingerprintStore()
    val editor = DspEditor(store)
    val events = ArrayList<String>()
    lateinit var dsp: DspService
    val before: JsonObject

    private val tone = """{"enabled":true,"type":"tone_control","bass_level":2.0,"mid_level":0.0,"treble_level":-1.0}"""
    private val limiter = """{"enabled":true,"type":"safety_limiter","ceiling":-1.0}"""

    init {
        before = Json.parseToJsonElement("""{"enabled":true,"filters":[$tone,$limiter],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""").jsonObject
    }

    fun peq(preamp: Double) = """{"enabled":true,"preamp":$preamp,"per_channel_preamp":{},"type":"parametric_eq","bands":[]}"""

    fun presetConfig(preamp: Double, gain: Double = 0.0, gainOn: Boolean = false): JsonObject =
        Json.parseToJsonElement("""{"enabled":true,"filters":[${peq(preamp)},{"enabled":$gainOn,"type":"gain","gain":$gain},$limiter],"input_gain":0.0,"output_gain":0.0,"preset_id":null}""").jsonObject

    fun up() {
        fake.start()
        fake.players[pid] = FakeMaServer.player(pid, speaker, volume = 50)
        fake.dsp[pid] = before
        var n = 0
        for ((curve, pre) in setPreamps) {
            val id = "pre${++n}xxxxx"
            fake.presets[id] = Json.parseToJsonElement(
                """{"name":"$speaker - req - $curve","preset_id":"$id","config":${presetConfig(pre)}}""",
            ).jsonObject
        }
        conn = MaConnection({ fake.url }, { fake.adminToken }, fake.httpClient, timeoutMs = 2_000); conn.connected()
        dsp = DspService(conn, editor, InMemorySnapshotStore(), System::currentTimeMillis) { events += it }
        fake.resetCounters()
    }

    fun down() { runCatching { conn.close() }; fake.stop() }

    fun set() = dsp.listPresetSet(speaker)
    fun entry(curve: String) = set().first { it.curve == curve }

    fun liveGain(): JsonObject? = fake.dsp.getValue(pid)["filters"]!!.jsonArray.map { it.jsonObject }.firstOrNull { it["type"]!!.jsonPrimitive.content == "gain" }
    fun liveGainOn(): Boolean = liveGain()?.get("enabled")?.jsonPrimitive?.booleanOrNull == true

    /** The live config equals [cfg] (the preset id is cleared by every save and ignored). */
    fun liveEquals(cfg: JsonObject) = JsonCanon.equivalent(fake.dsp.getValue(pid), cfg, ignoreTopLevelKeys = setOf("preset_id"))

    fun storedGain(curve: String): JsonObject {
        val p = fake.presets.values.map { it.jsonObject }.first { it["name"]!!.jsonPrimitive.content == "$speaker - req - $curve" }
        return p["config"]!!.jsonObject["filters"]!!.jsonArray.map { it.jsonObject }.first { it["type"]!!.jsonPrimitive.content == "gain" }
    }
    fun storedGainDb(curve: String) = storedGain(curve)["gain"]!!.jsonPrimitive.doubleOrNull!!
    fun storedGainOn(curve: String) = storedGain(curve)["enabled"]!!.jsonPrimitive.booleanOrNull!!
}

/**
 * A simulated room, microphone, clock and player in one: when the "player" is told to play, the level at the mic is the base level plus what the
 * speaker's LIVE chain does at that moment. That is how Music Assistant 2.10.15 treats a stream: every stream start reads the player's DSP config
 * afresh (controllers/streams/audio.py get_player_output_plan, called per stream at streams/controller.py:988) and applies only enabled filters
 * when DSP is on (audio.py:1149-1153); a dsp/save while nothing plays only stores it (players/controller.py:2581-2597 restarts PLAYING streams only),
 * so the next play_media uses it (the preamp of its enabled parametric_eq plus its enabled level-match gain, times [gainEffect]).
 * White noise (seeded) at that level, a short silence first (the speaker's start delay), room noise otherwise. Sleeping advances the virtual time.
 */
class LevelRoom(
    private val fix: LevelMatchFixture,
    val rate: Int = 48_000,
    private val baseDbfs: Double = -36.0,
    private val floorDbfs: Double = -75.0,
    /** What an enabled gain really does, relative to what it says (1.0 = exact). */
    var gainEffect: Double = 1.0,
    /** Extra level per play (dB), by play number from 1: for repeatability and drift tests. */
    var drift: (Int) -> Double = { 0.0 },
    seed: Long = 5,
    /** The input this fake records from (what the phone would report as the routed device). */
    var routedInput: InputDeviceId? = USB_MIC,
    /** Extra dB at the mic over the DSP chain, per preset-independent room response (0 = off): see [chainShift]. */
    var flatChain: Boolean = false,
) : AudioInput, Clock, StimulusPlayer {
    override val sampleRate get() = rate
    override val device: InputDeviceId? get() = routedInput
    companion object {
        val USB_MIC = InputDeviceId(12, "USB Mic", "USB_DEVICE", true)
        val BUILTIN_MIC = InputDeviceId(3, "Built-in mic", "BUILTIN_MIC", false)
    }
    private var now = 0L
    private var sink: ((FloatArray, Int) -> Unit)? = null
    private val rnd = Random(seed)
    private var amp = 0.0
    private var playing = false
    private var sincePlay = 0L
    var plays = 0; private set
    var stops = 0; private set
    val urls = ArrayList<String>()
    /** The shift (dB, re base level) the chain caused at each play. */
    val shifts = ArrayList<Double>()
    /** Called at every play (number from 1), after the level was fixed: a test changes the volume or throws here. */
    var onPlay: (Int) -> Unit = {}
    /** Read errors the microphone reports during each play (by play number from 1): a capture gap the level match measures again. */
    var readErrorsAt: (Int) -> Int = { 0 }
    private var errors = 0
    override val readErrors: Int get() = errors

    override fun start(sink: (FloatArray, Int) -> Unit) { this.sink = sink }
    override fun stop() { sink = null }
    override fun nowMs() = now

    private fun chainShift(): Double {
        if (flatChain) return 0.0   // a speaker or a microphone that does not hear the DSP: every preset sounds the same
        val cfg = fix.fake.dsp.getValue(fix.pid)
        if (cfg["enabled"]?.jsonPrimitive?.booleanOrNull != true) return 0.0
        var s = 0.0
        for (f in cfg["filters"]!!.jsonArray.map { it.jsonObject }) {
            if (f["enabled"]?.jsonPrimitive?.booleanOrNull != true) continue
            when (f["type"]!!.jsonPrimitive.content) {
                "parametric_eq" -> s += f["preamp"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                "gain" -> s += (f["gain"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * gainEffect
            }
        }
        return s
    }

    override fun play(url: String) {
        plays++
        urls += url
        val shift = chainShift() + drift(plays)
        shifts += shift
        amp = 10.0.pow((baseDbfs + shift) / 20)
        playing = true; sincePlay = 0
        errors += readErrorsAt(plays)
        onPlay(plays)
    }

    override fun stopAndClear() { playing = false; stops++ }

    override fun sleep(ms: Long) {
        val n = (ms * rate / 1000).toInt()
        val floor = 10.0.pow(floorDbfs / 20)
        val delay = (0.4 * rate).toLong()
        val out = FloatArray(n)
        for (i in 0 until n) {
            val on = playing && sincePlay + i >= delay
            out[i] = (rnd.nextGaussian() * (if (on) amp else floor)).toFloat()
        }
        if (playing) sincePlay += n
        now += ms
        sink?.invoke(out, n)
    }
    override fun blockTimeNanos(): Long = now * 1_000_000L
}

/** The 0 dB filter list as types, for readable failures. */
fun JsonObject.filterTypes(): List<String> = (this["filters"] as JsonArray).map { it.jsonObject["type"]!!.jsonPrimitive.content }
@Suppress("unused") private val keep = JsonPrimitive(0)
