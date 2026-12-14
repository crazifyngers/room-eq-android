package app.roomeq.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.capture.SessionAudioInput
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.loudness.AbxPlan
import app.roomeq.android.engine.ComparisonController
import app.roomeq.android.engine.ComparisonInterruptedException
import app.roomeq.android.engine.ComparisonMode
import app.roomeq.android.engine.ComparisonView
import app.roomeq.android.engine.ComparisonRunRecord
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.LevelMatchCancelled
import app.roomeq.android.engine.LevelGuards
import app.roomeq.android.engine.LevelMatchFlow
import app.roomeq.android.engine.LevelMatchUntrustworthyException
import app.roomeq.android.core.analysis.SplScale
import app.roomeq.android.engine.InputDeviceId
import app.roomeq.android.engine.ExportNaming
import app.roomeq.android.engine.LevelMatchMicException
import app.roomeq.android.engine.LevelMatchOutcome
import app.roomeq.android.engine.LevelMatchRecord
import app.roomeq.android.engine.SessionExport
import app.roomeq.android.engine.addAttempt
import app.roomeq.android.ui.MicPicker
import app.roomeq.android.ui.MicPickerText
import app.roomeq.android.ui.PickerMic
import android.os.Build
import app.roomeq.android.engine.LevelMatchRequest
import app.roomeq.android.engine.LevelMatchResult
import app.roomeq.android.engine.LevelNoiseSpec
import app.roomeq.android.engine.MaMusicPort
import app.roomeq.android.engine.MaStimulusPlayer
import app.roomeq.android.engine.NoMusicException
import app.roomeq.android.engine.MusicKind
import app.roomeq.android.engine.MusicNotPlayingException
import app.roomeq.android.engine.SetSnapshot
import app.roomeq.android.engine.SystemClock
import app.roomeq.android.engine.VolumeReader
import app.roomeq.android.ma.PresetSetEntry
import app.roomeq.android.ui.AbState
import app.roomeq.android.ui.BlindState
import app.roomeq.android.ui.CompareBack
import app.roomeq.android.ui.CompareDialogs
import app.roomeq.android.ui.CompareScreens
import app.roomeq.android.ui.CompareText
import app.roomeq.android.ui.HubActions
import app.roomeq.android.ui.MusicPanel
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.HubState
import app.roomeq.android.ui.HubStatus
import app.roomeq.android.ui.HubViews
import app.roomeq.android.ui.MatchProgressState
import app.roomeq.android.ui.MatchStartInfo
import app.roomeq.android.ui.Shell
import app.roomeq.android.ui.Tone
import app.roomeq.android.ui.Ui
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * v0.4 Compare screen of one speaker: the hub (level match, A/B, blind test), the level-match run with its dialogs, the sighted A/B screen
 * and the blind ABX screen with its result. Opened from the session menu and the main screen; also by the session screen when a curve was
 * applied or a preset deleted (extra [EXTRA_REMATCH]: the start dialog of the automatic re-match opens first; nothing plays without the user's "Start").
 *
 * Whatever the way out (back, home, destroy) a running comparison is ended: the speaker is put back and the level-match gain is off.
 * The records go to [CompareBridge]; the session screen of the same speaker saves them in its session.
 */
class CompareActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var shell: Shell
    private lateinit var am: AudioManager
    private lateinit var input: SessionAudioInput
    private var playerId = ""
    private var speaker = ""
    /** The volume the session screen last showed (0-100; not a value the user confirmed), or what the speaker reports when the screen opened without one. */
    private var volume: Double? = null
    private var hpHz: Double? = null
    private val log: EventLog get() = AppState.sessionLog ?: AppState.connLog

    /** The worker: every call that talks to the speaker runs here, one at a time. Tests run it inline. */
    internal var exec: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "compare-worker").apply { isDaemon = true } }
    internal var runnerFactory: () -> ComparisonRunner = {
        ControllerRunner(ComparisonController(AppState.dspService(), AppState.comparisonMarker, reconnect = { AppState.connected() },
            progress = { msg -> log.add(msg) }, onFinished = { rec -> recordRun(rec) },
            music = MaMusicPort(AppState.connection)))
    }

    private val tick = Handler(Looper.getMainLooper())
    internal var screen = "hub"; private set
    /** The hub's controls (its sheets), for tests and screenshots; null on every other screen. */
    internal var hubViews: HubViews? = null; private set
    internal var hubState: HubState? = null; private set
    internal var entries: List<PresetSetEntry> = emptyList(); private set
    private var runner: ComparisonRunner? = null
    private var mode = ComparisonMode.SIGHTED
    private var nameA = ""; private var nameB = ""
    private var pickA = 0; private var pickB = 1; private var trials = AbxPlan.DEFAULT_TRIALS
    private var lastKey: Any? = null

    // level match
    internal var flow: LevelMatchFlow? = null
    private var micKey: String? = null
    /** Where Compare was opened from ([CompareBack.ORIGIN_HOME], [CompareBack.ORIGIN_SESSION]; null when unknown): the header's back arrow names it. */
    private var origin: String? = null
    private var matchStartedAt = 0L
    private val matchRows = ArrayList<List<String>>()
    private var matchLast: String? = null
    private var matchPresets = 0
    @Volatile private var matching = false
    internal var dialog: AlertDialog? = null; private set
    /** The microphone the level match was started with (cleared when it ends), for the removal check. */
    private var matchMic: InputDeviceId? = null
    private var deviceCallback: android.media.AudioDeviceCallback? = null
    internal var micPicker: MicPicker? = null; private set
    private val preview get() = intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)

    private val ticker = object : Runnable {
        override fun run() {
            when (screen) {
                "ab", "blind" -> runner?.let { r ->
                    val v = r.view()
                    // the queue is read again about once a second (the user may pause or start music in Music Assistant meanwhile)
                    if (v.running && v.music != null && !v.statusText.startsWith("Switching")) exec.execute { runCatching { r.refreshMusic() } }
                    val k = listOf(v.statusText, v.canPressA, v.canPressX, v.canAnswer, v.liveLabel, v.running, v.finished, v.music?.kind, v.music?.title, v.canPlay)
                    if (k != lastKey) { lastKey = k; refreshRun() }
                }
                "match" -> showMatch()
            }
            tick.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)   // the mic stops when the screen sleeps; a level match runs for minutes
        playerId = intent.getStringExtra(EXTRA_PLAYER) ?: ""
        speaker = intent.getStringExtra(EXTRA_NAME) ?: "Speaker 1"
        volume = if (intent.hasExtra(EXTRA_VOLUME)) intent.getDoubleExtra(EXTRA_VOLUME, 0.0) else null
        hpHz = if (intent.hasExtra(EXTRA_HP)) intent.getDoubleExtra(EXTRA_HP, 0.0) else null
        micKey = intent.getStringExtra(EXTRA_MIC)
        origin = intent.getStringExtra(EXTRA_ORIGIN)
        am = getSystemService(AUDIO_SERVICE) as AudioManager
        input = SessionAudioInput(this)
        ui = Ui(this, AppState.connLog)
        shell = Shell(this, ui)
        shell.bar(emptyList(), "") {}   // no bottom bar: Compare is not one of the session's steps
        shell.onBack { goBack() }
        head("Compare presets")
        shell.show(); ui.status("")
        tick.postDelayed(ticker, 1000)
        if (!preview) openHub(rematch = intent.getBooleanExtra(EXTRA_REMATCH, false))
    }

    // ---------------------------------------------------------------- hub

    private fun openHub(rematch: Boolean = false) {
        ui.status("Reading the presets of $speaker\u2026")
        exec.execute {
            runCatching { AppState.safetyCheck(listOf(playerId)) }.onFailure { log.error("Level match gain check", it) }
            if (volume == null) volume = runCatching { AppState.connection.player(playerId).volumeLevel }.getOrNull()
            ui.main.post { showSafetyNotice() }
            loadHub { ui.status(""); if (rematch) hubState?.let { if (it.status == HubStatus.NEEDS_REMATCH) askMatch(auto = true, reason = it.reason) } }
        }
    }

    /** Reads the set and its match status (on the worker), then shows the hub when it is the screen. */
    private fun loadHub(then: (() -> Unit)? = null) {
        exec.execute {
            try {
                val dsp = AppState.dspService()
                val list = dsp.listPresetSet(speaker)
                val status = AppState.presetWatcher.status(playerId, SetSnapshot.of(list))
                val st = CompareText.hub(speaker, list, status, AppState.presetWatcher, dsp.setProblem(playerId, list))
                ui.main.post { entries = list; hubState = st; if (screen == "hub") showHub(); then?.invoke() }
            } catch (e: Exception) {
                log.error("Reading the presets", e)
                // plain words in the banner; the raw text is in the event log (log.error above)
                ui.main.post { ui.status("Could not read the presets of $speaker. ${PlainError.say(e).plain}", Tone.ERROR) }
            }
        }
    }

    /** Hub with a state given (screenshots and tests: nothing is read). */
    internal fun previewHub(st: HubState, list: List<PresetSetEntry> = emptyList()) { hubState = st; entries = list; screen = "hub"; showHub() }

    internal fun showHub() {
        screen = "hub"; lastKey = null
        val st = hubState ?: return
        hubViews = CompareScreens.hub(ui, st, HubActions(
            onMatch = { askMatch(auto = false) },
            onStartAb = { a, b -> beginComparison(a, b, ComparisonMode.SIGHTED, AbxPlan.DEFAULT_TRIALS) },
            onStartBlind = { a, b, n -> beginComparison(a, b, ComparisonMode.BLIND_ABX, n) },
            onPick = { a, b -> pickA = a; pickB = b },
            onTrials = { trials = it },
        ), pickA, pickB.coerceAtMost((st.presets.size - 1).coerceAtLeast(0)), trials, head = ::head)
    }

    /**
     * The session header: the speaker's name, the screen's name under it, the back arrow (what it does depends on the screen: [CompareBack]) and,
     * on the hub only, the one \u22ef menu. The other screens have nothing to put in a menu, so it is hidden there.
     */
    private fun head(sub: String) {
        shell.header(speaker, null, sub)
        shell.backDescription(CompareBack.target(screen, origin).description)
        shell.onMenu(if (screen == "hub") ({ menu() }) else null)
    }

    /** The \u22ef menu: the notes about level matching and about the song restarting (once). */
    internal fun menu() { CompareScreens.menuSheet(ui).show() }

    internal fun showSafetyNotice() {
        val msg = SafetyNotice.take() ?: return
        log.add(msg)
        dialog = CompareDialogs.safety(ui, msg)
    }

    // ---------------------------------------------------------------- level match

    private fun volumeText(): String = volume?.let { DisplayFmt.volume(Math.round(it).toString()) } ?: "the speaker's current volume"

    /** The volume for the start dialog: blank when unknown (the start text then says "the speaker's current volume"). */
    private fun startVolumeText(): String = volume?.let { DisplayFmt.volume(Math.round(it).toString()) } ?: ""

    /** The start dialog: what plays, that it is audible, and that Uncorrected is created when the set lacks it. [Start] is the filled button. */
    internal fun askMatch(auto: Boolean, reason: String? = null, then: (() -> Unit)? = null) {
        val st = hubState ?: run { loadHub { askMatch(auto, reason, then) }; return }
        if (!st.canMatch) { ui.toast(CompareText.APPLY_FIRST); return }
        val count = st.presets.size + if (st.willCreateUncorrected) 1 else 0
        dialog = CompareDialogs.matchStart(ui, MatchStartInfo(speaker, count, startVolumeText(), st.willCreateUncorrected, auto, reason, st.repairsUncorrected),
            onStart = { chooseMic(then) },
            onLater = { if (auto) ui.status("Needs a level match: the new curve has no level match yet.", Tone.WARN) })
    }

    /** The inputs offered on the microphone step: the same list and names as the mic check, each with its calibration state. Tests replace it. */
    internal var micChoices: () -> List<PickerMic> = {   // all inputs; the picker offers those that hear the room (MicPickerText.offered)
        val prefs = getSharedPreferences("cal", MODE_PRIVATE)
        AudioInputs.list(am).map { d ->
            PickerMic(SessionAudioInput.idOf(d), AudioInputs.label(d), MicPickerText.calState(prefs.getString("text." + AudioInputs.key(d), null), prefs.getString("name." + AudioInputs.key(d), null)))
        }
    }

    /** The microphone step: nothing plays before the user has chosen. The session's microphone is preselected when connected; any measuring input may be used. */
    internal fun chooseMic(then: (() -> Unit)?) {
        val picker = MicPicker(ui, this).also { micPicker = it }
        picker.show(micChoices(), micKey, onUse = { mic -> startMatch(then, mic.id) }, onCancel = { micPicker = null })
    }

    private fun micDevice(mic: InputDeviceId): AudioDeviceInfo =
        AudioInputs.list(am).firstOrNull { it.id == mic.id } ?: throw LevelMatchMicException("The microphone ${mic.shortName} is not connected any more. Plug it in and run the level match again. Nothing was played.")

    private fun micCal(d: AudioDeviceInfo?): MicCal? {
        val t = d?.let { getSharedPreferences("cal", MODE_PRIVATE).getString("text." + AudioInputs.key(it), null) } ?: return null
        return runCatching { MicCal.parse(t) }.onFailure { log.error("Stored calibration file", it) }.getOrNull()
    }

    /** Stores an attempt in the bridge (the session takes it when one is open) and says it in the session log; [flow] has already logged a failure itself. */
    private fun storeAttempt(rec: LevelMatchRecord, logIt: Boolean = true) {
        keptOnPhone(CompareBridge.add(rec))
        if (logIt) log.add(rec.logLine())
    }

    /** A record that could not be written to the phone's storage is only in memory: say so, with the reason, instead of letting it be lost silently. */
    private fun keptOnPhone(written: Boolean) {
        if (written) return
        val why = CompareBridge.lastStoreError ?: "unknown error"
        log.add("Compare records: could not write them to the phone's storage ($why)")
        ui.status(CompareText.NOT_STORED_WARNING, Tone.WARN)
    }

    /** The record for an attempt that stopped before [LevelMatchFlow] made one (no microphone, the microphone would not open, ...). */
    private fun earlyAttempt(startedAt: Long, e: Throwable, mic: InputDeviceId?): LevelMatchRecord =
        LevelMatchRecord.stopped(playerId, speaker, startedAt, System.currentTimeMillis(), LevelMatchOutcome.of(e), (e.message ?: e.javaClass.simpleName).trim(), volume,
            requestedMic = mic?.text ?: "none", inputDevice = mic?.text ?: "", micCalName = null)

    private fun startMatch(then: (() -> Unit)?, mic: InputDeviceId) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            ui.status("Allow the microphone, then press Match levels again.", Tone.WARN); return
        }
        val st = hubState ?: return
        matchRows.clear(); matchLast = null; matchStartedAt = System.currentTimeMillis(); matchPresets = st.presets.size + if (st.willCreateUncorrected) 1 else 0
        matching = true; screen = "match"; matchMic = mic; watchMic(mic); showMatch()
        var f: LevelMatchFlow? = null
        exec.execute {
            try {
                val dev = micDevice(mic)
                input.close()   // always open the chosen input afresh: an open one may be another input
                if (!input.open(dev)) throw IllegalStateException(input.error ?: "The microphone could not be opened.")
                val dsp = AppState.dspService()
                if (st.willCreateUncorrected) {
                    log.add("Level match: creating the Uncorrected preset first")
                    dsp.saveUncorrectedPreset(playerId, speaker)
                } else if (st.repairsUncorrected != null) {
                    log.add("Level match: saving the Uncorrected preset again first: ${st.repairsUncorrected}")
                    dsp.saveUncorrectedPreset(playerId, speaker)
                }
                val vol = volume ?: AppState.connection.player(playerId).volumeLevel ?: throw IllegalStateException("The speaker's volume is not reported by Music Assistant.")
                val rate = AppState.lastStimulusRate
                val cal = micCal(dev)
                val (lo, hi) = LevelNoiseSpec.usableBand(rate, hpHz, cal?.maxHz)
                val calName = getSharedPreferences("cal", MODE_PRIVATE).getString("name." + AudioInputs.key(dev), null)
                val spl = SplScale.choose(cal?.sensFactorDb, MeterCalActivity.micIdOf(cal, dev)?.let { AppState.splCalibrations.get(it) })
                val fl = LevelMatchFlow(dsp, input, MaStimulusPlayer(AppState.connection, playerId), AppState.stimulusHost, SystemClock, VolumeReader.of(AppState.connection, playerId),
                    AppState.comparisonMarker, progress = { msg -> log.add(msg); matchLine(msg) })
                f = fl; flow = fl
                val result = fl.run(LevelMatchRequest(playerId, speaker, vol, rate, lo, hi, cal, mic, micCalName = calName, spl = spl))
                // stored at once as "finished": a record exists even if the app is closed before the user decides
                storeAttempt(result.toRecord())
                ui.main.post { matchStopped(); showResult(result, fl, then) }
            } catch (e: Exception) {
                if (e !is LevelMatchCancelled) log.error("Level match", e)
                // the flow made its record (and logged it) when it had started; otherwise make one here
                val rec = f?.attempt ?: earlyAttempt(matchStartedAt, e, mic)
                storeAttempt(rec, logIt = f?.attempt == null)
                ui.main.post {
                    matchStopped(); screen = "hub"; loadHub()
                    when (e) {
                        is LevelMatchUntrustworthyException -> dialog = CompareDialogs.matchRefused(ui, CompareText.refusal(e), onTryAgain = { askMatch(auto = false, then = then) }, onClose = {}, onExport = { exportAttempt(rec) })
                        is LevelMatchCancelled -> matchEnded(true, "The level match was stopped. Nothing was saved and the speaker is back as it was.", then, rec)
                        else -> PlainError.say(e).let { say -> matchEnded(false, say.plain + "\n\nNothing was saved.", then, rec, say.details) }
                    }
                }
            }
        }
    }

    private fun matchStopped() { matching = false; input.close(); matchMic = null; unwatchMic() }

    /** A phone input went away while the level match runs: when it is the chosen microphone the match stops, with a reason, and the attempt is recorded. */
    internal fun micRemoved(id: Int) {
        val m = matchMic ?: return
        if (!matching || m.id != id) return
        flow?.micLost("The microphone ${m.shortName} was disconnected during the level match. The level match was stopped.")
    }

    private fun watchMic(mic: InputDeviceId) {
        unwatchMic()
        val cb = object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { removed.forEach { micRemoved(it.id) } }
        }
        deviceCallback = cb
        runCatching { am.registerAudioDeviceCallback(cb, tick) }.onFailure { log.error("Watching the microphone", it) }
    }

    private fun unwatchMic() { deviceCallback?.let { cb -> runCatching { am.unregisterAudioDeviceCallback(cb) } }; deviceCallback = null }

    /** "Export details": writes the attempt, with the other waiting attempts and the session log, to Downloads/RoomEQ and copies the text. Works with no session. */
    internal fun exportAttempt(rec: LevelMatchRecord) {
        val all = ArrayList<LevelMatchRecord>().also { l -> CompareBridge.pendingFor(playerId).forEach { l.addAttempt(it) }; l.addAttempt(rec) }
        val txt = SessionExport.levelMatchAttempts(
            BuildConfigCompat.version(this), "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})", speaker, all, log.lines.takeLast(400),
            AppState.connection.serverInfo?.let { "Music Assistant ${it.serverVersion} schema ${it.schemaVersion}" } ?: "", AppState.maUrl)
        val name = ExportNaming.fileName("$speaker level match", System.currentTimeMillis())
        val saved = runCatching { ExportSaver.saveToDownloads(this, name, txt) }.onFailure { log.error("Saving the level match details", it) }.getOrNull()
        val copied = ui.copy("Level match details", txt)
        if (saved != null) log.add("level match details saved: ${saved.path}")
        val (text, tone) = CompareText.exportDetailsStatus(saved?.path, copied, txt.length)
        ui.status(text, tone)
    }

    private fun matchLine(msg: String) {
        CompareText.progressRow(msg)?.let { row -> synchronized(matchRows) { matchRows.removeAll { it[0] == row[0] && it[1] == row[1] }; matchRows += row } }
        matchLast = msg.removePrefix("Level match: ")
        ui.main.post { if (screen == "match") showMatch() }
    }

    internal fun showMatch() {
        val rows = synchronized(matchRows) { matchRows.toList() }
        showMatchState(MatchProgressState(speaker, matchPresets, volumeText(), rows.takeLast(6), ((System.currentTimeMillis() - matchStartedAt) / 1000).toInt(), null))
    }

    internal fun showMatchState(p: MatchProgressState) { screen = "match"; CompareScreens.matchProgress(ui, p, onStop = { askStopMatch() }, head = ::head) }

    internal fun askStopMatch() { dialog = CompareDialogs.matchStop(ui) { flow?.cancel() } }

    private fun matchEnded(stopped: Boolean, message: String, then: (() -> Unit)?, rec: LevelMatchRecord? = null, details: String? = null) {
        matchStopped(); screen = "hub"
        loadHub()
        dialog = CompareDialogs.matchEnded(ui, stopped, message, onTryAgain = { askMatch(auto = false, then = then) }, onClose = {}, onExport = if (!stopped && rec != null) ({ exportAttempt(rec) }) else null, details = details)
    }

    private fun showResult(result: LevelMatchResult, f: LevelMatchFlow, then: (() -> Unit)?) {
        screen = "hub"; loadHub()
        dialog = CompareDialogs.matchResult(ui, CompareText.result(result),
            onSave = { saveMatch(result, f, then) },
            onDiscard = { storeAttempt(result.toRecord(outcome = LevelMatchOutcome.DISCARDED)); ui.status("Discarded. The presets are unchanged.") })
    }

    private fun saveMatch(result: LevelMatchResult, f: LevelMatchFlow, then: (() -> Unit)?) {
        ui.status("Saving the gains\u2026")
        exec.execute {
            try {
                val saved = f.save(result, AppState.presetWatcher)
                storeAttempt(result.toRecord(saved = true, savedAtMs = saved.atMs))
                ui.main.post { ui.status("Saved the level match gains of ${saved.presetNames.size} presets.", Tone.OK); loadHub(then) }
            } catch (e: Exception) {
                log.error("Saving the level match", e)
                val say = PlainError.say(e)
                ui.main.post { dialog = CompareDialogs.problem(ui, "The gains were not saved", say.plain, say.details); loadHub() }
            }
        }
    }

    // ---------------------------------------------------------------- A/B and blind

    /** Starts [mode] on presets [a] and [b] of the set. A set that needs a re-match is matched first (the user is asked, never skipped). */
    internal fun beginComparison(a: Int, b: Int, mode: ComparisonMode, n: Int) {
        pickA = a; pickB = b; trials = n
        val st = hubState ?: return
        if (!st.canCompare || !st.canMatch) { ui.toast(CompareText.APPLY_FIRST); return }
        if (a == b) { ui.toast("Choose two different presets."); return }
        // Uncorrected not saved yet (the hub lists it first anyway), or levels need a match: match first, which saves Uncorrected; then start
        if (st.willCreateUncorrected || st.status == HubStatus.NEEDS_REMATCH) { dialog = CompareDialogs.matchFirst(ui) { askMatch(auto = false) { beginComparison(a, b, mode, n) } }; return }
        val ea = entries.getOrNull(a) ?: return; val eb = entries.getOrNull(b) ?: return
        this.mode = mode; nameA = ea.curve; nameB = eb.curve
        ui.status(if (mode == ComparisonMode.BLIND_ABX) "Starting the blind test\u2026" else "Starting the A/B comparison\u2026")
        exec.execute {
            val r = runnerFactory(); runner = r
            try {
                r.start(playerId, ea, eb, mode, n)
                ui.main.post { ui.status(""); lastKey = null; refreshRun() }
            } catch (e: NoMusicException) {
                ui.main.post { runner = null; showNoMusic(a, b, mode, n) }
            } catch (e: Exception) {
                log.error("Comparison", e)
                val say = PlainError.say(e)
                ui.main.post { runner = null; screen = "hub"; dialog = CompareDialogs.problem(ui, "The comparison did not start", say.plain, say.details); showHub() }
            }
        }
    }

    /** The speaker's queue is empty: nothing was changed on the speaker; say what to do, no Play button. */
    internal fun showNoMusic(a: Int, b: Int, mode: ComparisonMode, n: Int) {
        screen = "noMusic"; ui.status("")
        CompareScreens.noMusic(ui, if (mode == ComparisonMode.BLIND_ABX) "Blind test" else "A/B comparison", speaker,
            onCheckAgain = { beginComparison(a, b, mode, n) }, onBack = { screen = "hub"; showHub() }, head = ::head)
    }

    private fun panel(v: ComparisonView): MusicPanel? = v.music?.let { MusicPanel(it.kind, speaker, it.label) }

    internal fun injectRunner(r: ComparisonRunner, m: ComparisonMode, a: String, b: String) { runner = r; mode = m; nameA = a; nameB = b; refreshRun() }

    /** Redraws the A/B or blind screen from the runner's view; ends the screen when the run is over. */
    internal fun refreshRun() {
        val r = runner ?: return
        val v = r.view()
        if (mode == ComparisonMode.BLIND_ABX) {
            if (!v.running) {
                val o = r.outcome()
                if (o != null) showBlindResult(o) else { screen = "hub"; showHub() }
                return
            }
            screen = "blind"
            CompareScreens.blind(ui, BlindState(v.trial ?: 1, v.trials ?: trials, v.answered ?: 0, v.canPressA, v.canPressB, v.canPressX, v.canAnswer, v.statusText.startsWith("Switching"), panel(v)),
                CompareScreens.BlindActions(onA = { press { it.pressA() } }, onB = { press { it.pressB() } }, onX = { press { it.pressX() } },
                    onAnswer = { xIsA -> press { it.answer(xIsA) } }, onStop = { askStopBlind() }, onPlay = { press { it.playMusic() } }), ::head)
        } else {
            if (!v.running) { runner = null; screen = "hub"; loadHub(); showHub(); return }
            screen = "ab"
            CompareScreens.ab(ui, AbState(speaker, nameA, nameB, v.liveLabel, busy = v.statusText.startsWith("Switching"), music = panel(v)),
                CompareScreens.AbActions(onA = { press { it.pressA() } }, onB = { press { it.pressB() } }, onStop = { stopAb() }, onPlay = { press { it.playMusic() } }), ::head)
        }
    }

    /** One press (or answer) on the worker. A failed step already put the speaker back; say so. */
    private fun press(step: (ComparisonRunner) -> Unit) {
        val r = runner ?: return
        val v = r.view()
        if (!v.running) return
        exec.execute {
            try { step(r) } catch (e: MusicNotPlayingException) {
                ui.main.post { dialog = CompareDialogs.problem(ui, "The music is not playing", "Press Play to resume the queue.", e.message) }
            } catch (e: Exception) {
                log.error("Comparison", e)
                val say = PlainError.say(e)
                ui.main.post { dialog = CompareDialogs.problem(ui, "The comparison stopped", say.plain, say.details) }
            }
            ui.main.post { lastKey = null; refreshRun() }
        }
    }

    internal fun stopAb() {
        val r = runner ?: return
        exec.execute { runCatching { r.stop() }.onFailure { log.error("Stopping the comparison", it) }; ui.main.post { runner = null; screen = "hub"; loadHub(); showHub(); ui.status("The speaker is back as it was; the level match gain is off.", Tone.OK) } }
    }

    internal fun askStopBlind() {
        dialog = CompareDialogs.blindStop(ui, onStop = {
            val r = runner ?: return@blindStop
            exec.execute { runCatching { r.stop() }.onFailure { log.error("Stopping the blind test", it) }; ui.main.post { lastKey = null; refreshRun() } }
        })
    }

    private fun showBlindResult(o: app.roomeq.android.engine.ComparisonOutcome) {
        screen = "blindResult"
        CompareScreens.blindResult(ui, CompareText.blindResult(o, nameA, nameB), CompareScreens.ResultActions(
            onDone = { runner = null; screen = "hub"; loadHub(); showHub() },
            onAgain = { runner = null; beginComparison(pickA, pickB, ComparisonMode.BLIND_ABX, trials) },
        ), ::head)
    }

    internal fun previewBlindResult(r: app.roomeq.android.ui.BlindResultState) { screen = "blindResult"; CompareScreens.blindResult(ui, r, CompareScreens.ResultActions({}, {}), ::head) }
    internal fun previewBlind(s: BlindState) { screen = "blind"; CompareScreens.blind(ui, s, CompareScreens.BlindActions({}, {}, {}, {}, { askStopBlind() }), ::head) }
    internal fun previewNoMusic() { showNoMusicPreview() }
    private fun showNoMusicPreview() { screen = "noMusic"; CompareScreens.noMusic(ui, "A/B comparison", speaker, {}, {}, ::head) }
    internal fun previewAb(s: AbState) { screen = "ab"; CompareScreens.ab(ui, s, CompareScreens.AbActions({}, {}, {}), ::head) }
    internal val uiView: Ui get() = ui
    internal val shellView: Shell get() = shell

    private fun recordRun(rec: ComparisonRunRecord) { keptOnPhone(CompareBridge.add(rec)) }

    // ---------------------------------------------------------------- leaving

    /** The system back key and the header's arrow: one function, so both do what [CompareBack.target] says for the screen. */
    internal fun goBack() {
        when (CompareBack.target(screen, origin).action) {
            CompareBack.Action.STOP_AB -> stopAb()
            CompareBack.Action.TO_HUB -> { if (screen == "blindResult") { runner = null; loadHub() }; screen = "hub"; showHub() }
            CompareBack.Action.ASK_STOP_BLIND -> askStopBlind()
            CompareBack.Action.ASK_STOP_MATCH -> askStopMatch()
            CompareBack.Action.LEAVE -> finish()
        }
    }

    @Deprecated("Activity back")
    override fun onBackPressed() { goBack() }

    /** The screen went to the background (home, another app): a running comparison must not go on with the gain on. */
    override fun onStop() {
        endRunInBackground()
        super.onStop()
    }

    private fun endRunInBackground() {
        val r = runner ?: return
        if (r.view().running) exec.execute { runCatching { r.close() }.onFailure { log.error("Ending the comparison", it) }; ui.main.post { if (!isDestroyed) refreshRun() } }
    }

    override fun onDestroy() {
        tick.removeCallbacksAndMessages(null)
        dialog?.dismiss()
        runner?.let { r -> exec.execute { runCatching { r.close() }.onFailure { log.error("Ending the comparison", it) } } }
        flow?.takeIf { matching }?.cancel()
        unwatchMic()
        input.close()
        if (isFinishing) AppState.background.execute { AppState.stimulusHost.stop("the compare screen was closed") }
        ui.shutdown()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PLAYER = "player_id"
        const val EXTRA_NAME = "name"
        const val EXTRA_VOLUME = "volume"
        const val EXTRA_HP = "hp_hz"
        const val EXTRA_REMATCH = "rematch"
        /** Where Compare was opened from: [CompareBack.ORIGIN_HOME] or [CompareBack.ORIGIN_SESSION]. */
        const val EXTRA_ORIGIN = "origin"
        /** The key ("name|type") of the USB microphone the session uses; the level match records from this input only. */
        const val EXTRA_MIC = "mic_key"

        fun intent(ctx: android.content.Context, playerId: String, speaker: String, volume: Double?, hpHz: Double?, rematch: Boolean = false, micKey: String? = null, origin: String? = null): Intent =
            Intent(ctx, CompareActivity::class.java).putExtra(EXTRA_PLAYER, playerId).putExtra(EXTRA_NAME, speaker).putExtra(EXTRA_REMATCH, rematch).also { i ->
                origin?.let { i.putExtra(EXTRA_ORIGIN, it) }
                micKey?.let { i.putExtra(EXTRA_MIC, it) }
                volume?.let { i.putExtra(EXTRA_VOLUME, it) }; hpHz?.let { i.putExtra(EXTRA_HP, it) }
            }
    }
}
