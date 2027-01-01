package app.roomeq.android

import android.content.Context
import android.content.SharedPreferences
import app.roomeq.android.engine.StimulusSet
import app.roomeq.android.engine.StimulusSpec
import app.roomeq.android.engine.UrlSource
import app.roomeq.android.engine.serve.HostedFallback
import app.roomeq.android.engine.serve.StimulusHost
import app.roomeq.android.engine.serve.StimulusStore
import app.roomeq.android.serve.AndroidAddresses
import app.roomeq.android.serve.StimulusService
import app.roomeq.android.core.io.WavIo
import app.roomeq.android.engine.EventLog
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspService
import app.roomeq.android.ma.DspSnapshot
import app.roomeq.android.ma.FingerprintHistory
import app.roomeq.android.ma.FingerprintStore
import app.roomeq.android.ma.MaClient
import app.roomeq.android.ma.MaConnection
import app.roomeq.android.ma.MaServerInfo
import app.roomeq.android.ma.OurFingerprint
import app.roomeq.android.ma.SnapshotCodec
import app.roomeq.android.ma.SnapshotStore

/** App-wide state shared by the screens: settings, the MA connection, persistent fingerprint and undo stores. */
object AppState {
    lateinit var prefs: SharedPreferences; private set

    /** The per-player answer "one speaker" / "left and right pair" (key `speaker_layout.<player id>`). */
    val speakerLayouts: app.roomeq.android.engine.SpeakerLayoutStore = object : app.roomeq.android.engine.SpeakerLayoutStore {
        override fun get(playerId: String): String? = prefs.getString("speaker_layout.$playerId", null)?.takeIf { app.roomeq.android.engine.SpeakerLayout.valid(it) }
        override fun put(playerId: String, layout: String) { require(app.roomeq.android.engine.SpeakerLayout.valid(layout)); prefs.edit().putString("speaker_layout.$playerId", layout).apply() }
    }
    lateinit var secure: SecureStore; private set
    /** The stored level match of each speaker's set and the "comparison running" marker (SharedPreferences, synchronous writes). */
    lateinit var kv: app.roomeq.android.engine.KeyValuePort; private set
    lateinit var presetWatcher: app.roomeq.android.engine.PresetSetWatcher; private set
    lateinit var comparisonMarker: app.roomeq.android.engine.ComparisonMarker; private set
    /** The offsets of meter calibrations (per mic) and the room noise of past sessions (per mic) for the gain-drift note. */
    lateinit var splCalibrations: app.roomeq.android.engine.SplCalibrationStore; private set
    lateinit var micDrift: app.roomeq.android.engine.MicDriftStore; private set
    lateinit var fingerprints: FingerprintStore; private set
    lateinit var snapshots: SnapshotStore; private set
    lateinit var editor: DspEditor; private set
    /** Every session, saved as it goes (one JSON file each, app-private storage). */
    lateinit var sessionStore: app.roomeq.android.engine.FileSessionStore; private set

    /**
     * The one Music Assistant connection. A socket MA (or the network) closed is replaced by [MaConnection.connected] on the
     * next use; nothing keeps a MaClient across calls. Ask it every time.
     */
    lateinit var connection: MaConnection; private set

    /** Every connect / reconnect / lost socket / failed connect since the app started, each stamped HH:mm:ss (goes into the export). */
    val connLog = EventLog(maxEntries = 300)

    /** Counts lost sockets so a step that had to reconnect says so (see [ConnectionDrops]). */
    val drops = app.roomeq.android.engine.ConnectionDrops()

    /**
     * The screens' fire-and-forget work off the main thread (reads from the speaker, file writes, stopping the test-sound server):
     * named daemon threads, reused, as many as there are tasks so a slow one never queues another.
     */
    internal val background: java.util.concurrent.Executor = java.util.concurrent.Executors.newCachedThreadPool(object : java.util.concurrent.ThreadFactory {
        private val n = java.util.concurrent.atomic.AtomicInteger()
        override fun newThread(r: Runnable) = Thread(r, "roomeq-bg-${n.incrementAndGet()}").apply { isDaemon = true }
    })

    /** The open session screen's log, if any: connection and DSP events are copied into it while it is open. */
    @Volatile var sessionLog: EventLog? = null

    private var stimuliCache: StimulusSet? = null
    /** The hosted folder's address (optional fallback only; nothing is fetched from it unless [useHostedFallback] is on). */
    const val DEFAULT_HOSTED_BASE = ""
    private var inited = false

    const val DEFAULT_MA_URL = ""

    /** The last-crash file in app-private storage (works before [init]; the header carries only version and phone model). */
    fun crashes(ctx: Context): app.roomeq.android.engine.CrashStore = app.roomeq.android.engine.CrashStore(
        java.io.File(ctx.applicationContext.filesDir, "last-crash.txt"),
        { "Room EQ ${BuildConfigCompat.version(ctx)}; ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})" },
        recentLog = { sessionLog?.last(app.roomeq.android.engine.CrashStore.RECENT_LINES) ?: connLog.last(app.roomeq.android.engine.CrashStore.RECENT_LINES) },
        onOutOfMemory = { HeapEvidence.dumpNow(ctx) },
    )

    /** For the heap report. */
    fun stimuliMemoryText(): String = stimuliCache?.memoryText() ?: "none made yet"

    @Synchronized fun init(ctx: Context) {
        if (inited) return
        val appCtx = ctx.applicationContext
        prefs = appCtx.getSharedPreferences("roomeq", Context.MODE_PRIVATE)
        secure = SecureStore(appCtx)
        kv = PrefsKeyValue(appCtx.getSharedPreferences("compare", Context.MODE_PRIVATE))
        // level matches and A/B / blind runs started from Home wait on disk (app-private) until a session of that speaker takes them
        CompareBridge.attach(app.roomeq.android.engine.PendingCompareStore(java.io.File(appCtx.filesDir, "pending-compare")))
        presetWatcher = app.roomeq.android.engine.PresetSetWatcher(kv)
        comparisonMarker = app.roomeq.android.engine.ComparisonMarker(kv)
        splCalibrations = app.roomeq.android.engine.SplCalibrationStore(kv)
        micDrift = app.roomeq.android.engine.MicDriftStore(kv)
        fingerprints = PrefsFingerprintStore(appCtx.getSharedPreferences("fingerprints", Context.MODE_PRIVATE))
        snapshots = PrefsSnapshotStore(appCtx.getSharedPreferences("snapshots", Context.MODE_PRIVATE))
        editor = DspEditor(fingerprints)
        sessionStore = app.roomeq.android.engine.FileSessionStore(java.io.File(appCtx.filesDir, "saved-sessions"))
        appContext = appCtx
        connection = MaConnection({ maUrl }, { token() }, onEvent = ::connectionEvent)
        stimulusHost = StimulusHost(
            StimulusStore(java.io.File(appCtx.filesDir, "stimuli"), BuildConfigCompat.version(appCtx).removePrefix("v")),
            AndroidAddresses(appCtx),
            StimulusService.Hooks(appCtx), log = ::dspEvent,
        )
        // the threads that serve the test sounds run at the platform's audio priority (set inside each thread)
        app.roomeq.android.engine.Scheduling.audioHook = {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO); "audio priority" } catch (_: Exception) { "audio priority refused" }
        }
        HeapEvidence.registerProbes()
        inited = true
    }

    /** The stored token; null only when none was ever stored. A stored token that cannot be decrypted is an error, not "no token". */
    private fun token(): String? = secure.token() ?: if (secure.hasToken()) throw IllegalStateException(
        "The stored Music Assistant token could not be decrypted (the Android keystore key may have changed). Enter the token again on the start screen.",
    ) else null

    private fun connectionEvent(msg: String) { drops.onEvent(msg); connLog.add(msg); sessionLog?.add(msg) }
    private fun dspEvent(msg: String) { (sessionLog ?: connLog).add(msg) }
    private lateinit var appContext: Context

    /**
     * Bumped when Settings stores or forgets the Music Assistant address or token: the speakers list connects again (or shows that it is not set
     * up) when it comes back to the front. In memory only.
     */
    @Volatile var credentialsVersion = 0

    /**
     * The saved sessions' summaries, read off the main thread (the speakers list and a speaker's page). [onDone] runs on the main thread, and
     * not at all when [a] is gone by then.
     */
    internal fun loadSessions(a: android.app.Activity, ui: app.roomeq.android.ui.Ui, onDone: (List<app.roomeq.android.engine.SessionSummary>) -> Unit) {
        background.execute {
            val l = runCatching { sessionStore.list() }.getOrDefault(emptyList())
            ui.main.post { if (!a.isDestroyed) onDone(l) }
        }
    }

    /** The speaker opened last (the key the start screen used before the redesign), and its name: Settings' dB SPL calibration plays on it. */
    var lastPlayer: Pair<String, String>?
        get() = prefs.getString("last_player", null)?.let { id -> id to (prefs.getString("last_player_name", null) ?: id) }
        set(v) { prefs.edit().apply { if (v == null) { remove("last_player"); remove("last_player_name") } else { putString("last_player", v.first); putString("last_player_name", v.second) } }.apply() }

    var maUrl: String
        get() = prefs.getString("ma_url", DEFAULT_MA_URL)!!
        set(v) { prefs.edit().putString("ma_url", v.trim()).apply() }
    var stimulusBase: String
        get() = prefs.getString("stim_base", DEFAULT_HOSTED_BASE)!!
        set(v) { prefs.edit().putString("stim_base", v.trim()).apply() }
    /**
     * Settings › Show hidden speakers, off by default: when on, the speakers list also lists the players Music Assistant keeps out of its own
     * lists (disabled, hidden in the UI or private; [app.roomeq.android.ma.MaPlayer.hiddenInMa]), each marked so.
     */
    var showHiddenSpeakers: Boolean
        get() = prefs.getBoolean("show_hidden_speakers", false)
        set(v) { prefs.edit().putBoolean("show_hidden_speakers", v).apply() }
    /** Off by default: when on, Music Assistant is given the hosted https folder's links instead of the phone's. */
    var useHostedFallback: Boolean
        get() = prefs.getBoolean("stim_hosted_fallback", false)
        set(v) { prefs.edit().putBoolean("stim_hosted_fallback", v).apply() }

    /** Blocking: close the current socket and open a new one with the stored token. Throws the MaClient errors. */
    fun connect(): MaServerInfo {
        connection.reconnect("user requested: Save and connect / Reload speakers")
        return connection.serverInfo ?: error("connected without server info")
    }

    /**
     * Blocking: the live client. Reconnects (new socket + auth) when there is none or its socket is no longer open, and logs
     * every connect and reconnect with a timestamp. Never cache the result across steps: call this again.
     */
    fun connected(): MaClient = connection.connected()

    fun dspService() = DspService(connection, editor, snapshots, onEvent = ::dspEvent)

    /**
     * Safety: for each of [playerIds] switches the app's level-match gain off when a comparison left it on (an interrupted run, a dead
     * process) and no comparison runs now. Blocking (one read of each speaker's DSP). The finding goes to the event log and, once, to the
     * screen ([SafetyNotice]). Called when the app connects to Music Assistant and when the Compare screen opens.
     */
    fun safetyCheck(playerIds: Collection<String>) {
        val safety = app.roomeq.android.engine.LevelGainSafety(dspService(), connLog)
        for (id in playerIds) {
            val r = safety.check(id, kv)
            if (r.switchedOff) r.message?.let { SafetyNotice.post(it) }
        }
    }

    /**
     * Stimuli: made by the phone at the speaker's rate (the engine sets it from Music Assistant before the first sound, see
     * MeasurementEngine.preflight); the pink period is read back out of the made file. Starts at the last rate used.
     */
    @Synchronized fun stimuli(): StimulusSet {
        stimuliCache?.let { return it }
        return StimulusSet(lastStimulusRate, { r -> stimulusHost.bundle(r).pinkPeriod }, urlSource).also { stimuliCache = it }
    }

    /**
     * The rate of the last test sounds made (kept so the silent self-check and a new session start there); before any speaker was read,
     * the rate of the microphone check, else the hosted files' rate. Updated by the session when the engine picks the speaker's rate.
     */
    var lastStimulusRate: Int
        get() = prefs.getInt("stim_rate", StimulusSpec.HOSTED_RATE)
        set(v) { prefs.edit().putInt("stim_rate", v).apply() }

    /** The phone makes the test sounds and serves them over plain http on the private network, only while they play; the hosted folder is an optional fallback (off by default). */
    lateinit var stimulusHost: StimulusHost; private set

    private val urlSource = object : UrlSource {
        private fun current(): UrlSource = if (useHostedFallback) HostedFallback(stimulusBase, { r -> stimulusHost.bundle(r) }, { stimulusHost.hashes() }) else stimulusHost
        override fun urls(rate: Int, layout: app.roomeq.android.engine.StimulusLayout) = current().urls(rate, layout).also { if (rate != lastStimulusRate) lastStimulusRate = rate }
        override fun prepare(rate: Int) = current().prepare(rate)
        override fun prepare(rate: Int, layout: app.roomeq.android.engine.StimulusLayout) = current().prepare(rate, layout)
        override fun beginSound() = current().beginSound()
        override fun beginMeasurement() = current().beginMeasurement()
        // the phone's server is the only one there is to close or to name, whatever the setting says by now
        override fun abandon(reason: String) = stimulusHost.abandon(reason)
        override fun <T> idle(reason: String, wait: () -> T): T = stimulusHost.idle(reason, wait)
        override fun ownBaseUrl() = stimulusHost.ownBaseUrl()
        override fun hashes() = current().hashes()
        override fun lastUrls() = current().lastUrls()
        // forwarded, so the per-sweep "perf: served" lines and the slow-delivery warning run in the app
        override fun servedStats() = current().servedStats()
        override fun servedCount() = current().servedCount()
    }

    /** sha256 of the test sound files made so far (empty before the first measurement); never makes anything, safe on the UI thread. */
    fun stimulusHashes(): Map<String, String> = runCatching { stimulusHost.hashes() }.getOrDefault(emptyMap())
}

/**
 * player_id -> "index|hash" of our filter, and "pending.<player_id>" -> the same for a save that was sent and not yet confirmed.
 * The pending record is written with commit() (synchronously): it must be on disk before the save leaves the phone, or a killed
 * app would forget a save that landed and the next Apply would add a second filter. "history.<player_id>" -> the hashes of the
 * filters of ours that were committed for that speaker (the last 20, oldest first): used to recognise our filter in a config an
 * undo entry from v0.2.1 or earlier restored.
 */
class PrefsFingerprintStore(private val p: SharedPreferences) : FingerprintStore {
    private fun read(key: String, playerId: String): OurFingerprint? = p.getString(key, null)?.split('|')?.takeIf { it.size == 2 }?.let {
        it[0].toIntOrNull()?.let { idx -> OurFingerprint(playerId, idx, it[1]) }
    }
    override fun get(playerId: String): OurFingerprint? = read(playerId, playerId)
    @Synchronized override fun put(fp: OurFingerprint) {
        val hist = FingerprintHistory.append(FingerprintHistory.decode(p.getString("history.${fp.playerId}", null)), fp.hash)
        p.edit().putString(fp.playerId, "${fp.filterIndex}|${fp.hash}").putString("history.${fp.playerId}", FingerprintHistory.encode(hist)).apply()
    }
    override fun history(playerId: String): List<String> {
        val h = FingerprintHistory.decode(p.getString("history.$playerId", null))
        return get(playerId)?.let { FingerprintHistory.append(h, it.hash) } ?: h
    }
    override fun remove(playerId: String) { p.edit().remove(playerId).apply() }
    override fun getPending(playerId: String): OurFingerprint? = read("pending.$playerId", playerId)
    override fun putPending(fp: OurFingerprint) {
        // synchronous, and a failed write stops the save that was about to go out: without the record a save that lands could be forgotten
        check(p.edit().putString("pending.${fp.playerId}", "${fp.filterIndex}|${fp.hash}").commit()) { "Could not store the pending-save record on the phone; nothing was written to the speaker." }
    }
    override fun clearPending(playerId: String) { p.edit().remove("pending.$playerId").apply() }
}

/**
 * Undo stack per player (last 20 configs before our writes, each with the record of which filter in it was ours), kept across app
 * restarts. The format is [SnapshotCodec]'s: entries written by v0.2.1 or earlier have no ownership record and read as such.
 */
class PrefsSnapshotStore(private val p: SharedPreferences) : SnapshotStore {
    private fun load(id: String): MutableList<DspSnapshot> =
        p.getString(id, null)?.let { s -> SnapshotCodec.decode(id, s).toMutableList() } ?: mutableListOf()

    private fun save(id: String, l: List<DspSnapshot>) {
        p.edit().putString(id, SnapshotCodec.encode(l)).apply()
    }

    @Synchronized override fun push(s: DspSnapshot) { save(s.playerId, load(s.playerId).apply { add(s) }) }
    @Synchronized override fun last(playerId: String) = load(playerId).lastOrNull()
    @Synchronized override fun pop(playerId: String): DspSnapshot? {
        val l = load(playerId); val r = l.removeLastOrNull(); save(playerId, l); return r
    }
    @Synchronized override fun replaceLast(s: DspSnapshot) { save(s.playerId, load(s.playerId).apply { removeLastOrNull(); add(s) }) }
    fun count(playerId: String) = load(playerId).size
}
