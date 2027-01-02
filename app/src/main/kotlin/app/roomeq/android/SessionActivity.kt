package app.roomeq.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.capture.AudioInputs
import app.roomeq.android.capture.SessionAudioInput
import app.roomeq.android.capture.displayNameOf
import app.roomeq.android.core.DisplayFmt
import app.roomeq.android.core.analysis.CombineResult
import app.roomeq.android.core.analysis.MicCal
import app.roomeq.android.core.analysis.MicDrift
import app.roomeq.android.core.analysis.SplScale
import app.roomeq.android.engine.SplRecord
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.fit.LegacyRate
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.core.target.CurveImporter
import app.roomeq.android.engine.AppEq
import app.roomeq.android.engine.ApplyFlow
import app.roomeq.android.engine.ChannelMode
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.deleteRefusal
import app.roomeq.android.engine.ensureSpotIds
import app.roomeq.android.engine.holdsCompressionCheck
import app.roomeq.android.engine.nextSpotNumber
import app.roomeq.android.engine.positionsOf
import app.roomeq.android.engine.CalNames
import app.roomeq.android.engine.CompressionCheck
import app.roomeq.android.engine.DroppedSpot
import app.roomeq.android.engine.ConditionCheck
import app.roomeq.android.engine.ConditionMismatch
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.FileSessionStore
import app.roomeq.android.engine.FitChoiceState
import app.roomeq.android.engine.FitOutcome
import app.roomeq.android.engine.FitParams
import app.roomeq.android.engine.FitRun
import app.roomeq.android.engine.LevelCheck
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.MeasureMode
import app.roomeq.android.engine.MeasurementCancelled
import app.roomeq.android.engine.MeasurementEngine
import app.roomeq.android.engine.PlayConfirm
import app.roomeq.android.engine.PositionResult
import app.roomeq.android.engine.PrepareResult
import app.roomeq.android.engine.RefineFlow
import app.roomeq.android.engine.Retune
import app.roomeq.android.engine.SavedCal
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.SessionExport
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionRecorder
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SetSnapshot
import app.roomeq.android.engine.CaptureCutShortException
import app.roomeq.android.engine.QuietSpot
import app.roomeq.android.engine.SpotLevels
import app.roomeq.android.engine.SpotNames
import app.roomeq.android.engine.SpotQuality
import app.roomeq.android.engine.StaleGuard
import app.roomeq.android.engine.StepChecklist
import app.roomeq.android.engine.StepPlan
import app.roomeq.android.engine.StoredFit
import app.roomeq.android.engine.StreamUnconfirmedException
import app.roomeq.android.engine.StreamVerdict
import app.roomeq.android.engine.TargetResolver
import app.roomeq.android.engine.addCurve
import app.roomeq.android.engine.appliedEventOf
import app.roomeq.android.engine.displayName
import app.roomeq.android.engine.eqOf
import app.roomeq.android.engine.renameCurve
import app.roomeq.android.engine.appliedNodeId
import app.roomeq.android.engine.compressionCheckGone
import app.roomeq.android.engine.choose
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.conditions
import app.roomeq.android.engine.curve
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.node
import app.roomeq.android.engine.pass
import app.roomeq.android.engine.rootIsLegacyRefine
import app.roomeq.android.engine.spotCount
import app.roomeq.android.engine.spotIds
import app.roomeq.android.engine.syncTree
import app.roomeq.android.engine.usedIndices
import app.roomeq.android.engine.usedPositions
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ma.DspSetup
import app.roomeq.android.ma.HighPass
import app.roomeq.android.ma.OtherEqMode
import app.roomeq.android.ui.ApplyFacts
import app.roomeq.android.ui.CompareBack
import app.roomeq.android.ui.BarItem
import app.roomeq.android.ui.CurvesScreen
import app.roomeq.android.ui.DialogButton
import app.roomeq.android.ui.DialogRole
import app.roomeq.android.ui.DistortionDefaults
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.FitText
import app.roomeq.android.ui.MeasureInstruction
import app.roomeq.android.ui.SpotCard
import app.roomeq.android.ui.menuItem
import app.roomeq.android.ui.menuSheet
import app.roomeq.android.ui.RefineBlock
import app.roomeq.android.ui.RestoreAction
import app.roomeq.android.ui.ResultsScreen
import app.roomeq.android.ui.Shell
import app.roomeq.android.ui.MeasureTab
import app.roomeq.android.ui.ResultsTab
import app.roomeq.android.ui.EqTab
import app.roomeq.android.ui.Sheet
import app.roomeq.android.ui.Tone
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.UndoFlow
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One session in three tabs with a bottom bar (Measure, Results, EQ; redesign 2026-12), and a curve pushed over the EQ tab. The same tabs open a
 * saved session (extra "id") and a new one (extras "player_id", "name"): a saved session's Measure shows its spots and the "Measured with" line,
 * and its Results and EQ work in full, including Add a curve and Refine. Results and EQ are greyed until the first spot is kept.
 *
 * This class is the shell, the lifecycle and the state the tabs share (the measuring, fitting, apply and undo operations they call). Each tab's
 * screen is its own class: [MeasureTab] (with the "Before you measure" checklist and its sheets), [ResultsTab], [EqTab] (the tree) and
 * [app.roomeq.android.ui.CurveScreen] (the pushed curve). Back goes curve → EQ tab → the speaker's page → the speakers list.
 *
 * The raw sweeps are measured once; curves are added afterwards (each fitted to the same sweeps), and "Refine this curve" puts that curve's EQ
 * on the speaker, measures with it on and adds a pass under it, in the same session ([RefineFlow]).
 */
class SessionActivity : Activity() {
    internal lateinit var ui: Ui
    private lateinit var shell: Shell
    internal lateinit var measureTab: MeasureTab
    internal lateinit var resultsTab: ResultsTab
    internal lateinit var eqTab: EqTab
    internal lateinit var results: ResultsScreen
    internal lateinit var curves: CurvesScreen
    /** The tab shown: "measure", "results" or "eq" (a curve open on the EQ tab is pushed over it, see [openCurveNode]). */
    private var screen = "measure"
    internal var playerId: String = ""
    internal var speaker: String = ""
    /** The id of the saved session this screen opened (null: a new session on the speaker). */
    private var savedId: String? = null
    internal val fromSaved get() = savedId != null
    private lateinit var am: AudioManager
    internal lateinit var input: SessionAudioInput

    // checklist controls (views, hosted in bottom sheets of the Measure tab)
    private lateinit var volumeView: app.roomeq.android.ui.VolumeView
    internal lateinit var highPassView: app.roomeq.android.ui.HighPassView
    internal lateinit var otherEqView: app.roomeq.android.ui.OtherEqView
    internal lateinit var volumeHolder: LinearLayout
    internal lateinit var hpHolder: LinearLayout
    internal lateinit var oeqHolder: LinearLayout

    private val tick = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastKey: Any? = null
    /** Keeps the footer buttons looking usable or disabled as a measurement starts and ends. */
    private val ticker = object : Runnable {
        override fun run() {
            val key = listOf(ui.busy, previewBusy, settingVolume, fitRun != null)
            if (key != lastKey) { lastKey = key; render() }
            tick.postDelayed(this, 400)
        }
    }
    /**
     * Writes the Java heap into the session log every 10 s while the screen is open (the export then shows growth over time), with
     * the Music Assistant socket's traffic; above 80 % of the limit the full heap report goes into the log and a file (Copy diagnostics).
     */
    private val heapWatch = app.roomeq.android.engine.HeapReport.Watch { f -> HeapEvidence.recordHigh(this, f, log) }
    private val heapTick = object : Runnable {
        override fun run() {
            runCatching {
                val ma = AppState.connection.stats()
                log.add("heap: ${app.roomeq.android.engine.HeapReport.heapLine()}" + (ma?.let { "; MA socket $it" } ?: ""))
                heapWatch.check()
            }
            tick.postDelayed(this, HEAP_LOG_MS)
        }
    }
    private val fitTick = object : Runnable { override fun run() { if (fitRun != null) { if (screen == "eq" && !updateFitProgress()) eqTab.bind(); tick.postDelayed(this, 500) } } }

    /**
     * While a fit runs, the progress bar and text of the Curves screen are updated in place: a view tree rebuilt twice a second (each a few
     * hundred views and their lambdas) would add garbage while the fitter is allocating hardest.
     * the screen is rebuilt only when the progress panel is not on screen yet. False: nothing to update, rebuild.
     */
    private fun updateFitProgress(): Boolean {
        val run = fitRun ?: return false
        val bar = shell.root.findViewWithTag<android.widget.ProgressBar>("fit-bar") ?: return false
        val text = shell.root.findViewWithTag<TextView>("fit-progress-text") ?: return false
        val f = run.fraction()
        if (f.isFinite()) { bar.isIndeterminate = false; bar.progress = (f * 1000).toInt() } else bar.isIndeterminate = true
        text.text = run.text() ?: "Fitting…"
        return true
    }
    internal var fitRun: FitRun? = null
    /** The node whose fit runs now (null: none). */
    internal var fittingNode: String? = null
    /** What the user chose when the compression check fired ("kept anyway: ..." / "stopped: ..."), for the export. */
    internal var compressionChoice: String? = null

    internal var devices: List<AudioDeviceInfo> = emptyList()
    internal var deviceIdx = 0
    internal var cal: MicCal? = null
    internal var calName: String? = null
    /** Why the stored calibration file for the chosen input could not be used (null: none stored, or it is fine). */
    internal var calError: String? = null
    /** The speaker volume Music Assistant reported at the last preflight ("?" until the first read worked). */
    private var volume: String = "?"
    /** The volume as Music Assistant last reported it. */
    internal var volumeNow: Double? = null
    internal var settingVolume = false
    private var volumeResult: Pair<Tone, String>? = null
    private var chainConfirmed = false
    internal var chainDialog: AlertDialog? = null
    internal var liveOtherEq: List<app.roomeq.android.ma.OtherEqFilter>? = null
    private var confirmedPlan: app.roomeq.android.ma.SetupPlan? = null
    private var volumeKey: Any? = null

    // Stereo: the Sweeps answer of this session (a left and right pair), the side check dismissed, the Results side (0 left, 1 right, 2 both)
    internal var chosenSweeps: ChannelMode? = null
    internal var sideCheckAck = false
    internal var resultsSide = 0
    internal val verdicts by lazy { ResultsScreen(this, ui) }

    // method
    internal var modeMoving = false
    internal var sweeps = 3
    internal var mmSeconds = 45.0
    internal var nextIsMlp = true

    internal var engine: MeasurementEngine? = null
    internal var level: LevelCheck? = null
    private var confirmed = false
    @Volatile private var prep: PrepareResult? = null
    private var settingsUsed: SessionSettings? = null
    private val choiceState by lazy { FitChoiceState(PrefsChoiceStore(AppState.prefs)) }
    /**
     * The speaker's DSP as it was before this session's first write for a measurement ([keepingSetup]); null before that, and again once a
     * setup the user keeps is on (an Apply, a completed refine pass, an Undo back to it). Leaving puts it back as a whole when the speaker
     * is not as it was ([needsRestore]).
     */
    @Volatile private var setupBefore: DspSetup? = null
    /**
     * This screen has set the speaker up raw, and nothing it did since has written the DSP: the next spot is measured as the speaker is.
     * Cleared before every such write and before a set-up, so one that fails or is stopped leaves it cleared and the next spot sets up again.
     */
    @Volatile private var rawReady = false
    /** The saved record of this session: created when the first spot is kept (new session) or loaded (saved one). */
    private var recorder: SessionRecorder? = null
    internal val session: SavedSession? get() = recorder?.session
    internal val positions: List<PositionResult> get() = session?.positions ?: emptyList()
    /** Every event of this session, each stamped "h:mm:ss AM"; this is the `events` list of the export. Errors land here too. */
    internal val log = EventLog()
    private val openedAtMs = System.currentTimeMillis()
    private val instr = MeasureInstruction()
    private var instruction: String? = null
    internal var spotCard: SpotCard? = null
    /** The screen a Refine pass was started from: the pass runs on the Measure screen (where the spot card is) and goes back when it ends. */
    private var refineReturn: String? = null
    private var steps: StepChecklist? = null

    /** The fits as computed (primary outcome with its alternatives), by fit id; shown option and the refine check by node. */
    internal val outcomes = HashMap<String, FitOutcome>()
    internal val shownOpt = HashMap<String, String>()
    internal var refineBlock: RefineBlock? = null
    private var refineCheck: ConditionCheck? = null
    private var refineCurve: String? = null
    /** The quiet pass the running refine measures again, for the way back from the condition check ([restoreCondition]). */
    private var refineReplaces: String? = null

    private val calPrefs by lazy { getSharedPreferences("cal", MODE_PRIVATE) }
    private val dateFmt get() = SimpleDateFormat("h:mm a", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        // The mic stops delivering audio when the screen sleeps, and a measurement can run for minutes without a touch.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        savedId = intent.getStringExtra("id")
        if (savedId == null) { playerId = intent.getStringExtra("player_id")!!; speaker = intent.getStringExtra("name")!! }
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        input = SessionAudioInput(this)
        ui = Ui(this, log)
        shell = Shell(this, ui)
        AppState.sessionLog = log
        results = ResultsScreen(this, ui); curves = CurvesScreen(this, ui, shell)
        measureTab = MeasureTab(this); resultsTab = ResultsTab(this); eqTab = EqTab(this)
        log.add("session opened: ${if (fromSaved) "saved session $savedId" else "$speaker ($playerId)"}, app ${BuildConfigCompat.version(this)} (code ${BuildConfigCompat.versionCode(this)}), screen kept on")

        // the setting views live in holders until a sheet shows them
        volumeHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hpHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        oeqHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ui.within(volumeHolder) {
            volumeView = app.roomeq.android.ui.VolumeView(ui, onStep = { requestVolume(it, tap = true) }, onSet = { requestVolume(it, tap = false) },
                onBadInput = { msg -> volumeResult = Tone.WARN to msg; refreshVolume(force = true) })
        }
        ui.within(hpHolder) { highPassView = app.roomeq.android.ui.HighPassView(ui, onChange = { settingChanged() }) }
        ui.within(oeqHolder) { otherEqView = app.roomeq.android.ui.OtherEqView(ui, onChange = { settingChanged() }) }
        // the adoption tick box and its note sit under the high-pass they are about (the first two views of the other-EQ view)
        for (i in 0 until 2) oeqHolder.getChildAt(0)?.let { v -> oeqHolder.removeView(v); hpHolder.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }) }

        shell.onBack { headerBack() }
        shell.onMenu { sessionMenu() }
        shell.show()
        ui.status("")
        render()
        ticker.run()
        app.roomeq.android.engine.HeapReport.register("This session") {
            "${recorder?.session?.positions?.size ?: 0} spots kept, ${outcomes.size} fit results, ${log.size} log lines; ${engine?.memoryText() ?: "no measurement running"}"
        }
        tick.postDelayed(heapTick, HEAP_LOG_MS)
        if (!intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)) {
            if (fromSaved) openSaved() else { reloadDevices(); readPlayer() }
            AppState.lastPlayer = intent.getStringExtra("player_id")?.let { id -> id to (intent.getStringExtra("name") ?: id) } ?: AppState.lastPlayer
        }
    }

    // ---------------------------------------------------------------- screens

    /** Shows tab [key] ("measure", "results", "eq"); Results and EQ wait for the first spot. */
    internal fun showScreen(key: String) { screen = key; render() }

    // ---- hooks for the screenshot and UI tests (nothing is measured, saved or sent)
    private var previewMic = false
    internal val screenKey: String get() = screen
    /** The curve pushed over the EQ tab (null: none). */
    internal val openCurveId: String? get() = openCurveNode()
    internal val nextSpotIsMainSpot: Boolean get() = nextIsMlp
    internal val sessionRecord: SavedSession? get() = session
    internal val resultsScreen: ResultsScreen get() = results
    internal val curvesScreen: CurvesScreen get() = curves
    internal val shellView: Shell get() = shell
    internal val uiView: Ui get() = ui
    internal fun previewVolume(now: Double?, result: Pair<Tone, String>? = null) { volumeNow = now; volumeResult = result; refreshVolume(force = true); render() }
    internal fun previewMic(ready: Boolean, calibration: MicCal? = null, calibrationName: String? = null, lc: LevelCheck? = null) { previewMic = ready; cal = calibration ?: cal; calName = calibrationName ?: calName; level = lc ?: level; render() }
    /** A session of this screen with [s] as its saved record (spots and fits as given), still a new session (not a saved one opened from the list). */
    internal fun previewSession(s: SavedSession, precomputed: Map<String, FitOutcome> = emptyMap()) {
        outcomes.putAll(precomputed)
        s.ensureSpotIds()
        playerId = s.playerId; speaker = s.speakerName
        recorder = SessionRecorder(AppState.sessionStore, s, onError = {}, onSaved = { CompareBridge.commit(s.id) })
        cal = s.micCal ?: cal; calName = s.cal?.name ?: calName; level = s.levelCheck ?: level; volume = s.volumeText; volumeNow = s.volumeText.trim().removeSuffix("%").trim().toDoubleOrNull()
        settingsUsed = if (s.positions.isEmpty()) null else s.settings
        s.syncTree(); resultsTab.invalidate(); render()
    }
    internal fun previewOtherEq(filters: List<app.roomeq.android.ma.OtherEqFilter>?, gains: List<String>, adoptable: Pair<Int, HighPass>?, mode: OtherEqMode = OtherEqMode.OFF) {
        otherEqView.set(mode); applyOtherEqRead(OtherEqRead(filters, gains, adoptable)); render()
    }
    internal fun previewLiveOtherEq(filters: List<app.roomeq.android.ma.OtherEqFilter>?) { liveOtherEq = filters; render() }

    /** Redraws the header, the bar and the tab that is shown (the pushed curve, when one is open on the EQ tab). */
    internal fun render() {
        if (!::shell.isInitialized) return
        // Results and EQ are greyed until a spot is kept: a tab that has nothing yet falls back to Measure
        if (positions.isEmpty() && screen != "measure") screen = "measure"
        refreshHeader()
        val rs = resultsTab.state()
        if (rs != null) results.setState(rs, resultsTab.actions())
        when (screen) {
            "measure" -> measureTab.bind()
            "results" -> resultsTab.bind(rs)
            "eq" -> eqTab.bind()
        }
        // inside a pushed curve the bar is gone: Back returns to the EQ tab
        shell.bar(if (openCurveNode() != null) emptyList() else barItems(), screen) { showScreen(it) }
    }

    /** "Fit a curve" (Results): the EQ tab on its tree, with the Add a curve sheet open. */
    internal fun fitACurve() {
        if (ui.busy || previewBusy) return
        showScreen("eq")
        if (curves.openNodeId != null) curves.showTree()
        curves.showAddCurve()
    }

    private fun barItems(): List<BarItem> {
        val has = positions.isNotEmpty()
        val res = if (!has) null else results.badge()
        val cur = session?.curves?.size?.takeIf { it > 0 }
        return listOf(
            BarItem("measure", "Measure", "\u25C9", if (has) "\u2713" else null, Tone.OK),
            BarItem("results", "Results", "\u25A4", res?.first, res?.second ?: Tone.OK, enabled = has),
            BarItem("eq", "EQ", "\u224B", cur?.toString(), Tone.OK, enabled = has),
        )
    }

    /** The curve open on the Curves screen (the header then shows it), or null. */
    private fun openCurveNode(): String? = if (screen == "eq") curves.openNodeId?.takeIf { session?.node(it) != null } else null

    /** The header's ‹: from an open curve one step back to the EQ tab, from any tab back to the speaker's page. */
    private fun headerBack() { if (openCurveNode() != null) curves.showTree() else leaveSession() }

    private fun refreshHeader() {
        val s = session
        val open = openCurveNode()
        shell.backDescription(if (open != null) "Back to all curves" else "Back to the speaker")
        if (open != null) {
            // the curve's name as the title, "<speaker> · session <time>" under it (no pill)
            shell.header(curves.nodeName(open), null, "${speaker.ifEmpty { "Session" }} · session ${FitText.timeShort(s?.createdAtMs ?: openedAtMs)}")
            return
        }
        val title = speaker.ifEmpty { "Session" }
        val pill = "Session ${dateFmt.format(Date(s?.createdAtMs ?: openedAtMs))}"
        val vol = if (s != null && !conditionsEditable() && s.volumeText != "?") DisplayFmt.volume(s.volumeText) else volumeNow?.let { DisplayFmt.volume(Math.round(it).toString()) } ?: DisplayFmt.volume(volume)
        val hp = if (s != null && !conditionsEditable()) s.settings.highPass?.let { hpShort(it) } ?: "none" else runCatching { highPassView.value() }.getOrNull()?.let { hpShort(it) } ?: "none"
        val oeq = if (s != null && !conditionsEditable()) (if (s.settings.otherEq == OtherEqMode.OFF) "off" else "kept") else (if (otherEqView.mode == OtherEqMode.OFF) "off" else "kept")
        // the Measure tab shows the conditions itself (the checklist, then the Measured with line)
        shell.header(title, pill, if (screen == "measure") null else "volume $vol · high-pass $hp · other EQ $oeq")
    }

    internal fun hpShort(h: HighPass) = (if (h.frequencyHz == Math.rint(h.frequencyHz)) h.frequencyHz.toInt().toString() else h.frequencyHz.toString()).let { "$it\u00A0Hz · ${h.slopeDb}\u00A0dB" }
    private fun OtherEqTextHp(h: HighPass) = app.roomeq.android.ui.OtherEqText.hp(h)

    /** "44.1 kHz (from Music Assistant)" (a Setup fact). */
    internal fun rateValue(r: app.roomeq.android.engine.SessionRate): String {
        val how = when (r.source) { app.roomeq.android.engine.SessionRate.MUSIC_ASSISTANT -> "from Music Assistant"; app.roomeq.android.engine.SessionRate.CONFIRMED -> "confirmed by you"; else -> "not confirmed" }
        return app.roomeq.android.ma.NativeRate.khz(r.playHz) + " ($how)" + if (r.resampled == true) ", resampled by Music Assistant" else ""
    }

    /** Volume, high-pass and other EQ can be edited until the first spot is kept (then they are "Measured with"). */
    internal fun conditionsEditable() = fromSaved.not() && positions.isEmpty() && session?.passes.isNullOrEmpty()

    // ---------------------------------------------------------------- setup

    internal fun micReady() = previewMic || (level != null && input.isOpen)

    /** The calibration file's state as one tone and line: green with a check mark when a valid file is loaded, amber when there is none, red with the reason when it cannot be used. */
    internal class CalStatus(val tone: Tone, val value: String, val line: String)
    internal fun calStatus(): CalStatus {
        val c = cal
        if (c != null) {
            val shown = CalNames.shown(calName, c.headerLines.firstOrNull())
            return CalStatus(Tone.OK, "\u2713 Loaded", "\u2713 Calibration file loaded: $shown (${Fmt.hzRange(c.minHz, c.maxHz)}, ${c.freqHz.size} points). The result is corrected for this mic.")
        }
        calError?.let { why -> return CalStatus(Tone.ERROR, "Not usable", "The stored calibration file cannot be used: $why. Load the mic's file again.") }
        return CalStatus(Tone.WARN, "None", "No calibration file for this input: the result is relative to the mic. Load the mic's file for a real result.")
    }

    // ---------------------------------------------------------------- dB SPL

    /** The mic-gain note of this session (set by the mic check when the room noise is over 6 dB from earlier sessions of this mic). */
    private var driftNote: String? = null
    /** The id the meter calibration and the gain history of this mic are kept under (the file's serial number, else the input's key). */
    internal fun currentMicId(): String? = MeterCalActivity.micIdOf(cal, device())

    /**
     * How the dB SPL numbers of this session are made: the one stored with the session when there is one (it never changes afterwards), else a
     * meter calibration of this mic, else the Sens Factor's estimate, else null (dBFS only).
     */
    internal fun splScale(): SplScale? {
        session?.spl?.scale()?.let { return it }
        if (fromSaved) return SplScale.estimate(cal?.sensFactorDb)
        return SplScale.choose(cal?.sensFactorDb, currentMicId()?.let { AppState.splCalibrations.get(it) })
    }
    private fun splRecord(): SplRecord? = splScale()?.let { SplRecord.of(it, currentMicId(), driftNote) }
    internal fun shownDriftNote(): String? = session?.spl?.driftNote ?: driftNote
    /** " (≈ 57 dB SPL, estimate)" after a dBFS number, or "" when dB SPL is not available. */
    private fun splAfter(dbfs: Double): String = splScale()?.takeIf { dbfs.isFinite() && dbfs > -150.0 }?.let { " (${it.text(dbfs)})" } ?: ""

    /** "New session with other conditions": a fresh screen for the same speaker (this session stays saved as it is). */
    /** The Measure tab's "New session with other conditions" and Results' "New session at a lower volume". */
    internal fun startNewSession() = newSessionWithOtherConditions()

    private fun newSessionWithOtherConditions() {
        if (ui.busy) { ui.toast("Wait for the measurement to end."); return }
        val go = { startActivity(Intent(this, SessionActivity::class.java).putExtra("player_id", playerId).putExtra("name", speaker)); finish() }
        if (needsRestore()) askLeave("Leave this session?", then = go) else go()
    }

    /** The setting views' locks (a spot is running); only the high-pass hint is shown now, once a spot exists. */
    internal fun refreshHighPass() {
        if (!::highPassView.isInitialized) return
        val lf = session?.settings?.let { st -> SessionMath.judgedRange(positions, null, st)?.first?.lfMinus6Hz }
        val hint = lf?.takeIf { it.isFinite() }?.let { "Measured low -6 dB point: ${Fmt.hzU(it)} (with the high-pass on, if there is one)." }
        highPassView.bind(app.roomeq.android.engine.HighPassRules.fixedNote(positions.size, ui.busy || previewBusy), hint)
        otherEqView.highPassNow(runCatching { highPassView.value() }.getOrNull())
        otherEqView.bind(app.roomeq.android.engine.OtherEqRules.fixedNote(positions.size, ui.busy || previewBusy), engine?.sessionOtherEq ?: session?.otherEqState)
    }

    /** A setting that the chain depends on changed: the chain question is asked again, the adoption is redrawn. */
    private fun settingChanged() {
        chainConfirmed = false; confirmedPlan = null
        if (::highPassView.isInitialized) refreshHighPass()
        if (::shell.isInitialized) render()
    }

    // ---------------------------------------------------------------- measure screen

    internal fun spotName(name: String) = if (SpotNames.isMain(name)) SpotNames.plain(name) + " · main spot" else name
    internal fun spotName(p: PositionResult) = spotName(p.name)

    /** Why spot [spotId] cannot be deleted here; null when it can. */
    internal fun spotDeleteRefusal(spotId: Int): String? {
        val s = session ?: return null
        if (fromSaved && s.spotIds().size == 1) return "It is the only spot of this saved session. Delete the session instead."
        return s.deleteRefusal(spotId)
    }

    /** "Main spot" or "Spot 3": the spot [spotId] as the lists name it. */
    internal fun spotLabel(spotId: Int): String = positions.firstOrNull { it.spotId == spotId }?.name
        ?.let { if (SpotNames.isMain(it)) "Main spot" else SpotNames.plain(it) } ?: "Spot"

    /** Leaves a spot out of the curve or puts it back. No fit changes and nothing is sent to the speaker. */
    internal fun setSpotLeftOut(spotId: Int, out: Boolean) {
        val rec = recorder ?: return
        if (ui.busy || previewBusy) { ui.toast("Wait for the current step to end."); return }
        val name = spotLabel(spotId)
        runCatching { rec.setSpotLeftOut(spotId, out) }.getOrElse { ui.toast(PlainError.say(it).plain); return }
        log.add("$name ${if (out) "left out of the curve" else "used in the curve again"}")
        resultsTab.invalidate()
        render()
    }

    /** Deletes a spot, its sweeps and results, after the question ([MeasureTab.askDeleteSpot]). Nothing is sent to the speaker. */
    internal fun deleteSpot(spotId: Int) {
        val rec = recorder ?: return
        if (ui.busy || previewBusy) { ui.toast("Wait for the current step to end."); return }
        spotDeleteRefusal(spotId)?.let { ui.toast(it); return }
        val name = spotLabel(spotId)
        // the cached curves of fits made with this spot still draw its sweeps: they are worked out again without them
        val had = rec.session.fits.filter { f -> spotId in f.params.spotIds || f.right?.params?.spotIds?.contains(spotId) == true }.map { it.id }
        val checked = rec.session.holdsCompressionCheck(spotId)
        val wasMain = positions.any { it.spotId == spotId && it.isMlp }
        runCatching { rec.deleteSpot(spotId) }.getOrElse { PlainError.say(it).let { e -> ui.showError("Delete spot", e.plain, details = e.details) }; return }
        keptQuiet.retainAll(positions.map { it.name }.toSet())   // a later spot may get this name: it is asked about like any other
        eqTab.redraw(rec.session, had)
        if (rec.session.sideCheck == null) sideCheckAck = false
        results.spot = 0   // the chosen chip was an index: after a delete it would be another spot
        if (checked) compressionChoice = null
        // the main spot is gone, or nothing is left: the next spot is the main spot again. Another spot's delete keeps the user's choice.
        if (positions.isEmpty() || (wasMain && positions.none { it.isMlp })) nextIsMlp = true
        if (positions.isEmpty()) { session?.compressionCheck = null; settingsUsed = null }
        log.add("$name deleted")
        resultsTab.invalidate()
        render()
    }

    /** "Fit again" of the Spots changed card: opens curve node [nodeId] and fits it from the spots in use. */
    internal fun fitAgainFromSpots(nodeId: String) {
        showScreen("eq")
        curves.openNode(nodeId)
        fitNode(nodeId, curves.settingsOf(nodeId))
    }

    internal fun removeLastSpot() {
        if (ui.busy || positions.isEmpty()) return
        val wasMain = positions.lastOrNull()?.isMlp == true
        recorder?.removeLastSpot()
        keptQuiet.retainAll(positions.map { it.name }.toSet())   // the name is used again by the next spot
        if (positions.isEmpty() || (wasMain && positions.none { it.isMlp })) nextIsMlp = true   // see deleteSpot
        if (positions.isEmpty()) { session?.compressionCheck = null; settingsUsed = null }
        resultsTab.invalidate()
        render()
    }

    // ---------------------------------------------------------------- the speaker (read, volume, other EQ)

    /** [message] is plain words; [details] (the raw text, optional) goes under the dialog's Details expander and into the log. */
    private fun fail(label: String, message: String, details: String? = null) {
        log.error(label, IllegalStateException(if (details != null) "$message ($details)" else message))
        ui.status("$label: $message", Tone.ERROR)
        ui.showError(label, message, details = details)
    }

    /** Informational read of the speaker's volume and other EQ when the screen opens; the real check is the preflight before each spot. */
    private fun readPlayer() {
        log.add("Reading the speaker")
        ui.run("Reading $speaker", {
            val pl = AppState.connection.player(playerId)
            // the speaker's sample rates and output channels (read only), for the Setup rows before the first sweep
            runCatching { engine().readPlaybackRate(playerId) }.onFailure { log.error("Reading the speaker's sample rates", it) }
            Pair(pl, readOtherEq())
        }, retry = { readPlayer() }) { (p, other) ->
            applyOtherEqRead(other)
            volume = p.volumeText; volumeNow = p.volumeLevel
            refreshVolume(force = true); render()
            ui.status("Volume during measurement: ${DisplayFmt.volume(volume)}")
            log.add("${p.name}: ${p.playbackState ?: "state unknown"}, volume ${DisplayFmt.volume(volume)}, available ${p.available}, powered ${p.powered ?: "not reported"}")
        }
    }

    /** What the speaker has now, read-only and silent on failure: its other-EQ filters, the reported gains and the single high-pass it could give. */
    private class OtherEqRead(val filters: List<app.roomeq.android.ma.OtherEqFilter>?, val gains: List<String>, val adoptable: Pair<Int, HighPass>?)

    private fun readOtherEq(): OtherEqRead {
        val dsp = AppState.dspService()
        val filters = runCatching { dsp.otherEqNow(playerId) }.getOrNull()
        val gains = runCatching { dsp.planSetup(playerId, null, false, OtherEqMode.KEEP).gainsReported }.getOrDefault(emptyList())
        val adoptable = runCatching { dsp.adoptableHighPass(playerId) }.getOrNull()
        return OtherEqRead(filters, gains, adoptable)
    }

    private fun applyOtherEqRead(r: OtherEqRead) {
        liveOtherEq = r.filters
        otherEqView.setLive(r.filters, r.gains, r.adoptable)
        if (conditionsEditable() && r.adoptable != null && highPassView.slopeDb == null) {
            highPassView.set(r.adoptable.second)
            log.add("High-pass: the speaker has one of its own (${r.adoptable.second.text().replace('\u00A0', ' ')}); offered as this app's high-pass")
        }
        refreshHighPass()
    }

    private fun volumeLock() = app.roomeq.android.engine.VolumeRules.fixedNote(positions.size, ui.busy || previewBusy)

    internal fun refreshVolume(force: Boolean = false) {
        if (!::volumeView.isInitialized) return
        val lock = if (settingVolume) null else volumeLock()
        val key = listOf(volumeNow, lock, settingVolume, volumeResult)
        if (!force && key == volumeKey) return
        volumeKey = key
        volumeView.bind(volumeNow, lock, settingVolume, volumeResult)
    }

    /** -/+ ([tap]) or the typed / slider value: asks when the rules say so, then writes. */
    internal fun requestVolume(target: Int, tap: Boolean) {
        if (settingVolume || volumeLock() != null) { refreshVolume(force = true); return }
        val cur = volumeNow
        val to = if (tap) app.roomeq.android.engine.VolumeRules.stepped(cur, target) ?: return else target
        if (cur != null && Math.round(cur).toInt() == to) { volumeResult = Tone.OK to "Already at ${DisplayFmt.volume(to.toString())}."; refreshVolume(force = true); return }
        val q = app.roomeq.android.engine.VolumeRules.question(speaker, cur, to, engine?.confirmedVolume)
        if (q == null) writeVolume(to) else ui.confirm(q.first, q.second, "Set ${DisplayFmt.volume(to.toString())}") { writeVolume(to) }
    }

    private fun writeVolume(to: Int) = changeVolume("Setting the volume of $speaker") { engine().setVolume(playerId, to) }

    /**
     * One volume write through the engine, with the result on the volume control. [then] runs only when the speaker reports the new
     * volume; [orElse] runs when the write failed or was refused (so a caller that waits for it can drop what it was holding).
     */
    private fun changeVolume(label: String, orElse: (() -> Unit)? = null, then: ((app.roomeq.android.engine.VolumeChange) -> Unit)? = null, write: () -> app.roomeq.android.engine.VolumeChange) {
        settingVolume = true; volumeResult = null; refreshVolume(force = true)
        ui.run(label, write,
            always = { settingVolume = false },
            failed = { e ->
                (e as? app.roomeq.android.engine.VolumeNotAppliedException)?.let { volumeNow = it.reported; volume = it.reported?.let { r -> Math.round(r).toString() } ?: "?" }
                volumeResult = Tone.ERROR to PlainError.say(e).plain; refreshVolume(force = true); render()
                orElse?.invoke()
            },
        ) { c ->
            volumeNow = c.readBack; volume = Math.round(c.readBack ?: 0.0).toString()
            volumeResult = Tone.OK to "Music Assistant reports ${DisplayFmt.volume(volume)} for $speaker."
            refreshVolume(force = true); render()
            then?.invoke(c)
        }
        render()
    }

    // ---------------------------------------------------------------- stop / leave

    private var stopDialog: AlertDialog? = null
    /** Screenshot test only: pretend a measurement is running (the harness never starts a real job). */
    internal var previewBusy = false
    internal fun previewMeasuring(on: Boolean) { previewBusy = on; render() }

    internal fun askStop(): AlertDialog? {
        if (!((ui.busy && !settingVolume) || previewBusy)) return null
        stopDialog?.let { if (it.isShowing) return it }
        stopDialog = ui.confirmDestructive("Stop measuring?", stopQuestion(), ok = "Stop", cancel = "Keep measuring") {
            stopConfirmed++
            if (ui.busy) { log.add("Stop pressed and confirmed"); engine?.cancel() }
        }
        return stopDialog
    }

    /** While a repeat waits for Ready nothing goes on, so the question does not say that it does. */
    private fun stopQuestion() = "$STOP_LOSES " +
        (if (spotCard?.waiting == true) "Nothing is recorded until you tap Ready." else "Measuring keeps going while you decide.") + " This cannot be undone."

    /** The wait may begin, or end, behind the open Stop question: its words follow. */
    private fun retellStopQuestion() {
        val d = stopDialog?.takeIf { it.isShowing } ?: return
        fun find(v: View): TextView? = (v as? TextView)?.takeIf { it.text.startsWith(STOP_LOSES) }
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        d.window?.decorView?.let(::find)?.text = stopQuestion()
    }

    /** How many times the Stop question was answered Stop (the tests read it; the engine is not running in them). */
    internal var stopConfirmed = 0

    internal fun dismissStopAsk() { stopDialog?.dismiss(); stopDialog = null }

    override fun onDestroy() {
        if (isFinishing) AppState.background.execute { AppState.stimulusHost.stop("the session screen was closed") }
        dismissStopAsk()
        tick.removeCallbacksAndMessages(null)
        app.roomeq.android.engine.HeapReport.unregister("This session")
        spotCard?.close()
        engine?.cancel(); input.close(); ui.shutdown()
        recorder?.save(log.lines)
        session?.let { CompareBridge.release(it.id) }   // records this session took but could not save wait again (they are still on disk)
        if (AppState.sessionLog === log) AppState.sessionLog = null
        super.onDestroy()
    }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        // the card has Back while it is up; this is for a Back that did not go through its views
        spotCard?.takeIf { it.root.isShowing }?.let { it.back(); return }
        // Back goes one level up: a curve to the EQ tab, a tab to the speaker's page (never past it)
        if (openCurveNode() != null) { curves.showTree(); return }
        if (needsRestore()) askLeave("Leave the session?")
        else { input.close(); @Suppress("DEPRECATION") super.onBackPressed() }
    }

    // ---------------------------------------------------------------- mic

    private fun reloadDevices() {
        devices = AudioInputs.list(am)
        // a USB input first: it is the measurement mic
        val usb = devices.indexOfFirst { it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
        deviceIdx = if (usb >= 0) usb else 0
        loadCal(); render()
    }

    internal fun device() = devices.getOrNull(deviceIdx)

    /**
     * The chosen mic as the phone lists it now: unplugged and plugged in again it is the same mic with a new id, and the old entry
     * would record from whatever the phone picks. False when it is not there; no other input is taken in its place.
     */
    private fun findMicAgain(): Boolean {
        val want = device() ?: return true
        val key = AudioInputs.key(want)
        val now = AudioInputs.list(am)
        val same = now.indexOfFirst { it.id == want.id && AudioInputs.key(it) == key }
        val i = if (same >= 0) same else now.indexOfFirst { AudioInputs.key(it) == key }
        if (i < 0) return false
        devices = now; deviceIdx = i
        return true
    }

    internal fun loadCal() {
        val d = device()
        val t = d?.let { calPrefs.getString("text." + AudioInputs.key(it), null) }
        calError = null
        cal = t?.let { try { MicCal.parse(it) } catch (e: Exception) { log.error("Stored calibration file", e); calError = "its frequency and dB lines could not be read"; null } }
        calName = d?.let { calPrefs.getString("name." + AudioInputs.key(it), null) }
    }

    internal fun levelCheck() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        measureTab.closeMicSheet()   // the picker closes when the check starts; whatever the ending, only its result dialog is left on screen
        // looked up on this thread, before the check: it changes what the screen holds
        val micThere = input.isOpen || findMicAgain()
        micRunning = ui.runningDialog("Checking the mic", "Listening for ${Fmt.withUnit("3", "s")}. Stay quiet until this finishes.") { engine?.cancel() }
        ui.run("Checking the mic", {
            if (!micThere) throw MicGoneException("not listed: ${device()?.let { AudioInputs.label(it) }}")
            if (!input.isOpen && !input.open(device())) throw MicOpenException(input.error ?: "could not open the mic")
            engine().levelCheck(3.0)
        }, retry = { levelCheck() }, always = { micRunning?.dismiss(); micRunning = null; measureTab.closeMicSheet() }, handled = { e -> micCheckFailed(e); true }) { l -> micCheckDone(l) }
    }

    /** The mic check ended with a result: every ending closes the picker and shows its own dialog, with nothing left open behind it. */
    internal fun micCheckDone(l: LevelCheck) {
        measureTab.closeMicSheet()
        level = l
        ui.status("")
        log.add("Level check: room noise ${Fmt.dbfsU(l.noiseRmsDbfs)}${splAfter(l.noiseRmsDbfs)}, peak ${Fmt.dbfsU(l.peakDbfs)}${splAfter(l.peakDbfs)}, ${l.clippedSamples} clipped samples, ${Fmt.hzU(l.sampleRate.toDouble())}")
        checkDrift(l)
        render()
        micResult = micResultFinished(l)
        pendingAfterMic?.let { pendingAfterMic = null; it() }
    }

    /** Compares this check's room noise with earlier sessions of the same mic; stores it for the next ones. */
    private fun checkDrift(l: LevelCheck) {
        driftNote = null
        val id = currentMicId() ?: return
        if (l.noiseRmsDbfs < -120.0 || session?.positions?.isNotEmpty() == true) return
        val sc = splScale()
        val entry = MicDrift.Entry(openedAtMs.toString(), id, MicDrift.conditions(l.sampleRate, device()?.let { AudioInputs.key(it) } ?: "?"), System.currentTimeMillis(),
            l.noiseRmsDbfs, sc?.spl(l.noiseRmsDbfs), l.peakDbfs)
        val note = runCatching { AppState.micDrift.recordAndCheck(entry) }.onFailure { log.error("Mic gain history", it) }.getOrNull()
        driftNote = note.takeIf { sc != null }
        if (note != null) log.add("Mic gain: room noise ${Fmt.dbfsU(l.noiseRmsDbfs)} is more than ${Fmt.dbU(MicDrift.LIMIT_DB)} from the median of earlier sessions of this mic. $note")
    }

    /** The mic check was stopped or could not run. */
    internal fun micCheckFailed(e: Throwable) {
        measureTab.closeMicSheet()
        micResult = when {
            e is MeasurementCancelled -> micResultStopped()
            e is MicGoneException -> micResultFailed(app.roomeq.android.ui.SettingsText.MIC_NOT_CONNECTED, "${EventLog.className(e)}: ${e.message}")
            e is MicOpenException -> micResultFailed("The microphone could not be opened. Check that it is plugged in and that no other app is using it.", "${EventLog.className(e)}: ${e.message}")
            else -> PlainError.say(e).let { micResultFailed(it.plain, it.details) }
        }
    }

    /** The mic could not be opened (the input said why in its own words, kept as the raw text for Details). */
    private class MicOpenException(raw: String) : IllegalStateException(raw)
    private class MicGoneException(raw: String) : IllegalStateException(raw)

    private var micRunning: AlertDialog? = null
    /** The mic check's ending dialog (passed, problems found, stopped, failed to run; screenshots and tests read it). */
    internal var micResult: AlertDialog? = null

    internal fun micResultFinished(l: LevelCheck): AlertDialog? {
        val quiet = l.noiseRmsDbfs <= -45.0; val live = l.noiseRmsDbfs >= -120.0; val clean = l.clippedSamples == 0
        val rows = listOf(
            Ui.CheckRow(live, "The mic hears something", if (live) "Room noise ${Fmt.dbfsU(l.noiseRmsDbfs)}${splAfter(l.noiseRmsDbfs)} at ${Fmt.hzU(l.sampleRate.toDouble())}." else "The input is silent (${Fmt.dbfsU(l.noiseRmsDbfs)})."),
            Ui.CheckRow(quiet, "The room is quiet enough", if (quiet) "${Fmt.dbfsU(l.noiseRmsDbfs)}${splAfter(l.noiseRmsDbfs)} is below the limit of ${Fmt.dbfsU(-45.0)}." else "${Fmt.dbfsU(l.noiseRmsDbfs)} is above the limit of ${Fmt.dbfsU(-45.0)}."),
            Ui.CheckRow(clean, "No clipping", if (clean) "Peak ${Fmt.dbfsU(l.peakDbfs)}${splAfter(l.peakDbfs)}, 0 clipped samples." else "${l.clippedSamples} clipped samples with nothing playing."),
        )
        val todo = buildList {
            if (!live) add("Plug in the mic and pick it as the input.")
            if (!quiet) add("Quiet the room or lower the mic gain.")
            if (!clean && quiet) add("Lower the mic gain.")
        }
        val ok = todo.isEmpty()
        val sorted = rows.filter { !it.ok } + rows.filter { it.ok } + calRow() + listOfNotNull(driftRow())   // failed checks first; the calibration file's state last (it does not decide the outcome)
        return ui.resultDialog(if (ok) Ui.Outcome.PASSED else Ui.Outcome.PROBLEMS, if (ok) "All checks passed. The mic is ready." else "${rows.count { !it.ok }} of ${rows.size} checks failed.", sorted,
            if (ok) "Press Done to go on." else todo.joinToString(" ") + " Then press Run again.", again = { levelCheck() })
    }

    /** The mic-gain note as a row of the mic-check dialog (amber; it does not decide the outcome); null when there is none. */
    private fun driftRow(): Ui.CheckRow? = driftNote?.let { Ui.CheckRow(false, "Mic gain", it, label = "Note", tone = Tone.WARN) }

    /** The calibration file's state as a row of the mic-check dialog: green with a check mark when loaded, amber when missing, red with the reason when unusable. */
    private fun calRow(): Ui.CheckRow {
        val cs = calStatus()
        val c = cal
        return when (cs.tone) {
            Tone.OK -> Ui.CheckRow(true, "Calibration file", "${CalNames.shown(calName, c?.headerLines?.firstOrNull())}, ${Fmt.hzRange(c!!.minHz, c.maxHz)}.", label = "\u2713 Loaded", tone = Tone.OK)
            Tone.ERROR -> Ui.CheckRow(false, "Calibration file", cs.line, label = "Not usable", tone = Tone.ERROR)
            else -> Ui.CheckRow(false, "Calibration file", "None for this input: the result is relative to the mic.", label = "None", tone = Tone.WARN)
        }
    }

    /** [what] is the reason in plain words (the row of the dialog); [details] is the raw text, shown only under Details. */
    internal fun micResultFailed(what: String, details: String? = null): AlertDialog? = ui.resultDialog(Ui.Outcome.FAILED, "The check could not run. Reason below.",
        listOf(Ui.CheckRow(false, "The mic opened and recorded", what)),
        "Check that the mic is plugged in and the microphone permission is allowed, then press Run again.", { levelCheck() }, details = details)

    internal fun micResultStopped(reason: String = "You pressed Stop."): AlertDialog? = ui.resultDialog(Ui.Outcome.STOPPED, "The check was stopped before it finished. $reason",
        listOf(Ui.CheckRow(false, "Listening for ${Fmt.withUnit("3", "s")}", "Stopped. Nothing was checked and nothing was saved.", label = "Not done")),
        "Press Run again to check the mic.", again = { levelCheck() })

    /** What to do once the mic is open and checked (a refine started from a saved session before the mic was checked). */
    private var pendingAfterMic: (() -> Unit)? = null

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) levelCheck()
        else { measureTab.closeMicSheet(); micResult = micResultFailed("The microphone permission was not allowed. Allow it in the phone's app settings, then run the check again."); log.error("Microphone permission", IllegalStateException("not allowed")); ui.status("Microphone permission: not allowed", Tone.ERROR) }
    }

    @Synchronized private fun engine(): MeasurementEngine = engine ?: run {
        MeasurementEngine(AppState.connection, AppState.dspService(), AppState.editor, input, AppState.stimuli(), progress = { msg ->
            log.add(msg)
            ui.post { progress(msg) }
        }).also { engine = it }
    }

    /** The large instruction from an engine progress message; messages that are no instruction go to the status banner. */
    internal fun progress(msg: String) {
        val plain = msg.replace(Fmt.NB, " ")   // the instruction patterns match plain spaces
        val next = instr.from(plain)
        if (next != null) instruction = next
        steps?.let { m -> m.onProgress(msg, System.currentTimeMillis()); spotCard?.update(m, instruction) }
        retellStopQuestion()
        // the capture check's own sentence (sample counts) is engine detail: it stays in the event log, and a real capture gap reaches the user through PlainError
        // ... and why an analysis failed is said by the card in plain words
        val technical = msg.startsWith(ENGINE_DETAIL_PREFIX) || (": analyzing sweep " in msg && " failed (" in msg)
        if (next == null && !technical) ui.status(EventLog.plain(msg))
    }

    /**
     * The spot's job is over. The card goes by itself, except after a failure ([keepCard]): then it stays, ended, with
     * the step that failed and why, so it can be read; the user closes it, or it goes when the next spot starts.
     */
    private fun endProgress(keepCard: Boolean = false) {
        instruction = null; instr.reset(); ui.instruct(null); ui.status("")
        if (keepCard && spotCard != null) { spotCard?.endedFailed(); render() } else closeSpotCard()
    }

    /** The spot's card is dropped (a kept, dropped or stopped spot ends it by itself; a failed one is closed by the user or by the next spot): the Measure screen shows the spot as a row. */
    private fun closeSpotCard() {
        val had = spotCard != null
        spotCard?.close(); spotCard = null
        if (had) render()
    }

    // ---------------------------------------------------------------- Stereo: Setup rows, rate confirm, side check, Measure rows

    /** The channel plan of a session not measured yet (from Music Assistant's output_channels, the stored answer and this session's Sweeps). */
    private fun currentPlan(): app.roomeq.android.engine.ChannelPlan =
        app.roomeq.android.engine.ChannelPlan.of(engine?.outputChannels ?: previewOutputChannels, AppState.speakerLayouts.get(playerId), chosenSweeps)
    /** Screenshot / UI tests: Music Assistant's output_channels as if read. */
    internal var previewOutputChannels: String? = null
    internal fun previewChannels(outputChannels: String?, sweeps: ChannelMode? = null) { previewOutputChannels = outputChannels; chosenSweeps = sweeps; render() }
    internal fun channelsRead() = engine?.outputChannels != null || previewOutputChannels != null || ratePick() != null

    /** The mode of the session: its own once measured, else the Setup rows' answer (null = not answered yet). */
    private fun planMode(): ChannelMode? = session?.takeIf { it.positions.isNotEmpty() }?.channelMode ?: currentPlan().mode

    /** Why the first spot cannot start yet (Setup rows not answered, sample rate not confirmed), or null. */
    internal fun setupBlocker(): String? {
        if (fromSaved || positions.isNotEmpty()) return null
        val p = currentPlan()
        if (channelsRead() && p.needsLayout) return "Choose the speaker type first (Before you measure, Speaker type: one speaker, or a left and right pair)."
        if (channelsRead() && p.needsSweeps) return "Choose how the speakers are measured first (Before you measure, Speakers: Individual or Combined)."
        if (ratePick()?.let { it.needsConfirm && !it.userConfirmed } == true && engine?.rateLocked != true) return "Confirm the sample rate first (Before you measure, Sample rate)."
        return null
    }

    /** "Measured with" channel facts of a measured session (nothing for a file from before 0.3.1). */
    private fun channelFacts(s: SavedSession): List<Pair<String, String>> {
        if (s.outputChannels == null && s.speakerLayout == null && s.channelMode != ChannelMode.INDIVIDUAL) return emptyList()
        return app.roomeq.android.engine.ChannelPlan.of(s.outputChannels, s.speakerLayout, s.channelMode).facts().map { f ->
            val k = f.substringBefore(": "); val v = f.substringAfter(": ")
            (if (k == "Speaker") "Speaker type" else k) to v
        }
    }

    /** Screenshot / UI tests: a rate pick as if read from Music Assistant (the Measure tab's Sample rate sheet confirms a real one). */
    internal var previewRatePick: app.roomeq.android.ma.RatePick? = null
    internal fun ratePick() = engine?.ratePick ?: previewRatePick

    /** Music Assistant resampled the test sound: say what it did, and offer its rate (a new set of test sounds), measuring anyway, or stopping. */
    private fun askResampled(name: String, e: app.roomeq.android.engine.StreamResampledException, again: () -> Unit) {
        log.error("Measuring $name", e)
        ui.status("Measuring $name: stopped, Music Assistant changed the test sound's sample rate.", Tone.WARN)
        if (isFinishing || isDestroyed) return
        val sug = e.rate.suggested?.takeIf { engine?.rateLocked != true }
        val buttons = ArrayList<DialogButton>()
        // with a rate to switch to, Use is the expected answer and Stop is the quiet way out; with none, Stop is the safe default (as in "Can't confirm the EQ")
        buttons += DialogButton("Stop", if (sug != null) DialogRole.CANCEL else DialogRole.EXPECTED) { log.add("Resampled: stopped, nothing kept") }
        buttons += DialogButton("Measure anyway", DialogRole.ALTERNATIVE) { engine().acceptUnverifiedStream(e); log.add("Resampled: measured anyway"); again() }
        // the safe fix is the expected answer when it is offered
        if (sug != null) buttons += DialogButton("Use ${app.roomeq.android.ma.NativeRate.khz(sug)}", DialogRole.EXPECTED) {
            runCatching { engine().choosePlaybackRate(sug) }.onSuccess { log.add("Resampled: switched the test sounds to ${app.roomeq.android.ma.NativeRate.khz(sug)}"); again() }
                .onFailure { err -> PlainError.say(err).let { fail("Sample rate", it.plain, it.details) } }
        }
        ui.roleDialog("Music Assistant resampled the test sound",
            listOf(ui.dialogText("Music Assistant changed the sample rate of the test sound on its way to the speaker. A resampled sweep is not what the speaker plays natively, so the measurement would not be exact.").apply { setTextIsSelectable(true) }),
            buttons, details = e.rate.text())
    }

    /** The side-check callout's buttons (design section 3): keep going, or redo / switch (switching discards the spot; nothing is written). */
    internal fun sideCheckAction(i: Int) {
        val c = session?.sideCheck ?: return
        when (c.kind) {
            app.roomeq.android.engine.SideCheck.Kind.SILENT_SIDE -> if (i == 0) { log.add("Side check: redo spot"); removeLastSpot(); measure() }
                else { log.add("Side check: switched to one speaker; the spot was discarded"); removeLastSpot(); AppState.speakerLayouts.put(playerId, app.roomeq.android.engine.SpeakerLayout.ONE); chosenSweeps = null; render() }
            app.roomeq.android.engine.SideCheck.Kind.SAME -> if (i == 0) { log.add("Side check: kept Individual"); sideCheckAck = true; render() }
                else { log.add("Side check: switched to Combined; the spot was discarded"); removeLastSpot(); chosenSweeps = ChannelMode.COMBINED; render() }
            else -> {}
        }
    }

    // ---------------------------------------------------------------- settings

    /** The conditions and the mode as typed now; the target and the fit settings are per curve (a placeholder target here, never fitted). */
    internal fun readSettings(): SessionSettings? = try {
        // a new session starts with the user's default distortion limits (Settings); a session already measured keeps its own
        val base = session?.settings ?: app.roomeq.android.ui.DefaultsStore.of(this).distortion().applyTo(SessionSettings(playerId, speaker, BuiltInTargets.FLAT, eqRateHz = engine?.streamRateHz ?: LegacyRate.HZ))
        base.copy(
            mode = if (modeMoving) MeasureMode.MOVING_MIC else MeasureMode.SWEEP_SPOTS, sweepsPerSpot = sweeps, movingMicSeconds = mmSeconds,
            highPass = highPassView.value(), otherEq = otherEqView.mode, adoptUserHighPass = otherEqView.adopt,
        )
    } catch (e: Exception) { log.error("Settings", e); PlainError.say(e).let { ui.showError("Settings", it.plain, details = it.details) }; null }

    // ---------------------------------------------------------------- measure

    /** [dropped]: the spot dropped for "Turn down 6 dB and measure again", compared with the new one; it lives in this one run and nowhere else. */
    internal fun measure(dropped: DroppedSpot? = null, replace: String? = null) {
        if (fromSaved) return
        // a failed spot's card stays until the user acts; starting the next spot is that act (else it would sit there with no Stop, and its text could be read for the new run)
        if (spotCard?.failedShown == true) closeSpotCard()
        steps = null
        if (!ui.busy) engine?.recoverMic()   // Retry after the chosen mic was lost
        if (!micReady()) { ui.toast("Check the mic level first (Before you measure, Mic level)."); showScreen("measure"); return }
        setupBlocker()?.let { ui.toast(it); showScreen("measure"); return }
        val s = readSettings() ?: run { showScreen("measure"); return }
        val first = settingsUsed
        if (first != null && (first.mode != s.mode || first.sweepsPerSpot != s.sweepsPerSpot)) {
            ui.toast("Mode and sweeps per spot are fixed once the first spot is measured."); return
        }
        preflightThenMeasure(s, dropped, replace)
    }

    private fun preflightThenMeasure(s: SessionSettings, dropped: DroppedSpot? = null, replace: String? = null) {
        ui.run("Checking $speaker", { engine().preflight(playerId) }, retry = { preflightThenMeasure(s, replace = replace) }) { pf ->
            volume = pf.volumeText; volumeNow = pf.player.volumeLevel
            refreshVolume(force = true)
            ui.status("${pf.summary}.")
            if (confirmed) { runPosition(s, dropped, replace); return@run }
            val what = if (s.mode == MeasureMode.SWEEP_SPOTS) "${s.sweepsPerSpot} sweeps of about ${Fmt.withUnit("7", "s")} per spot (each after ${Fmt.withUnit("3", "s")} of listening to the room), with a ${Fmt.withUnit((s.nudgePauseMs / 1000).toString(), "s")} pause between them; " +
                "the first spot starts with three sweeps in a row (the second the same again, the third ${Fmt.dbU(6.0)} quieter, same volume setting: compression check)"
                else "pink noise for about ${Fmt.withUnit((s.movingMicSeconds.toInt() + 6).toString(), "s")} per run"
            ui.confirm(PlayConfirm.title(speaker), PlayConfirm.message(speaker, pf, what, true), "Play test sounds") {
                engine().confirmSession(pf)
                confirmed = true; log.add("Test sounds confirmed at volume ${DisplayFmt.volume(pf.volumeText)}"); runPosition(s, dropped, replace)
            }
        }
        render()
    }

    /** Opens the sheet of steps for the spot that starts now: every step pending, the speaker check done (the preflight just ran). */
    private fun openSteps(s: SessionSettings, name: String, kind: MeasureKind, firstSpot: Boolean, prepares: Boolean) {
        spotCard?.close()
        val title = spotName(name)
        val recordSec = runCatching { MeasurementEngine.recordSecondsAfterReference(AppState.stimuli()) }.getOrDefault(8.4)
        val m = StepChecklist(StepPlan(name, s.mode, kind, s.sweepsPerSpot, s.movingMicSeconds, firstSpot = firstSpot, prepares = prepares, highPass = s.highPass,
            otherEq = s.otherEq, otherEqFilters = app.roomeq.android.ui.OtherEqText.checklistFilters(s.otherEq, confirmedPlan, liveOtherEq, if (s.adoptUserHighPass && s.highPass == otherEqView.adoptableHighPass) otherEqView.adoptableIndex else null), recordSec = recordSec, title = title))
        m.speakerChecked(DisplayFmt.volume(volume))
        steps = m
        spotCard = newSpotCard(m).also { it.start() }
        render()
    }

    /** The popup card of [m], over whatever screen is shown. */
    private fun newSpotCard(m: StepChecklist): SpotCard = SpotCard(this, onClose = { closeSpotCard() }, onReady = { tappedReady() }) { askStop() }.also {
        it.levelSource = { measureTab.liveLevel() }
        it.update(m, instruction)
        it.showIn(findViewById(android.R.id.content))
    }

    /** Ready on the card: the repeat that waits starts. The engine takes one tap per wait. */
    private fun tappedReady() {
        readyTapped++
        if (engine?.ready() == true) log.add("Ready tapped: the repeat starts")
    }

    /** How many times Ready on the card was tapped (the tests read it; the engine is not running in them). */
    internal var readyTapped = 0

    /** Screenshot and unit tests: the card of a spot that runs now, without a job behind it. */
    internal fun previewSpotCard(m: StepChecklist, instruction: String?): SpotCard {
        spotCard?.close()
        steps = m; this.instruction = instruction
        return newSpotCard(m).also { spotCard = it; previewBusy = true; render() }
    }
    internal val spotCardView: SpotCard? get() = spotCard
    /** Tests: the spot ends (kept, dropped or stopped): the card goes by itself. */
    internal fun previewSpotEnds() { previewBusy = false; endProgress() }

    /** A spot card that is not on the screen (the screenshot tests draw its [SpotCard.root] directly). */
    internal fun previewSteps(m: StepChecklist, instruction: String?): SpotCard = SpotCard(this) { askStop() }.also { it.update(m, instruction) }

    private fun positionName(s: SessionSettings) = "${if (s.mode == MeasureMode.SWEEP_SPOTS) "Spot" else "Moving mic"} ${session?.nextSpotNumber() ?: 1}${if (nextIsMlp && positions.none { it.isMlp }) SpotNames.MAIN_SUFFIX else ""}"

    /** [replace]: the name of a kept spot that is measured again and takes its place when the new one is done. */
    private fun runPosition(s: SessionSettings, dropped: DroppedSpot? = null, replace: String? = null) {
        val name = replace ?: positionName(s)
        val isMlp = SpotNames.isMain(name)
        instr.reset()
        val individual = planMode() == ChannelMode.INDIVIDUAL
        if (!individual) openSteps(s, name, MeasureKind.RAW, firstSpot = positions.isEmpty(), prepares = !rawReady)
        ui.run("Measuring $name", {
            try { if (individual) PositionOutcome.Pair(measurePair(s, name, isMlp)) else PositionOutcome.Done(measurePosition(s, name, isMlp)) }
            catch (e: app.roomeq.android.engine.StreamResampledException) { PositionOutcome.Resampled(e) }
            catch (e: StreamUnconfirmedException) { PositionOutcome.Unconfirmed(e) }
            catch (e: app.roomeq.android.engine.HighPassChainNeedsConfirmException) { PositionOutcome.NeedsChain(e) }
        }, retry = { measure(replace = replace) }, handled = { e ->
            if (e !is CaptureCutShortException) false else {
                ui.status("Measuring $name: ${e.message}. ${if (replace == null) "$name was not kept" else "The earlier $name is still kept"}.", Tone.ERROR)
                askCutShort(name, e, earlier = replace) { measure(dropped, replace) }
                true
            }
        }, failed = { e ->
            dismissStopAsk()
            val stoppedByUser = e is MeasurementCancelled
            steps?.let { m -> if (stoppedByUser) m.stopped() else m.failed(PlainError.say(e).plain); spotCard?.update(m, instruction) }
            // a spot the user stopped closes its card (they know why); a failed one keeps it until it is read
            endProgress(keepCard = !stoppedByUser); render()
        }) { outcome ->
            dismissStopAsk()
            endProgress()
            if (outcome is PositionOutcome.Resampled) {
                steps?.let { m -> m.failed("Music Assistant changed the test sound's sample rate; asked what to do"); spotCard?.update(m, instruction) }
                askResampled(name, outcome.e) { runPosition(s, replace = replace) }; return@run
            }
            if (outcome is PositionOutcome.Pair) {
                val pr = outcome.pair
                steps?.let { m -> m.finish(pr.right.warnings, pr.right.analysisMs.values.sum()); spotCard?.update(m, instruction) }
                log.add("$name done: left signal ${Fmt.dbfsU(pr.left.signalRmsDbfs)}, right signal ${Fmt.dbfsU(pr.right.signalRmsDbfs)}")
                val fired = listOf(pr.left, pr.right).firstOrNull { it.compression?.fired == true }
                if (fired != null) { askCompression(s, name, isMlp, fired) { keepPair(s, name, isMlp, pr, dropped, replace) }; return@run }
                keepPair(s, name, isMlp, pr, dropped, replace); return@run
            }
            if (outcome is PositionOutcome.Unconfirmed) {
                steps?.let { m -> m.failed("Music Assistant did not say how it plays the test sound; asked what to do"); spotCard?.update(m, instruction) }
                askMeasureAnyway(name, outcome.e) { runPosition(s, replace = replace) }; return@run
            }
            if (outcome is PositionOutcome.NeedsChain) {
                steps?.let { m -> m.failed("The speaker's DSP is off; asked what to do before anything was written"); spotCard?.update(m, instruction) }
                askChain(outcome.e) { runPosition(s, replace = replace) }; return@run
            }
            val p = (outcome as PositionOutcome.Done).position
            steps?.let { m -> m.finish(p.warnings, p.analysisMs.values.sum()); spotCard?.update(m, instruction) }
            log.add("$name done: signal ${Fmt.dbfsU(p.signalRmsDbfs)}, noise ${Fmt.dbfsU(p.noiseRmsDbfs)}, peak ${Fmt.dbfsU(p.peakDbfs)}, ${p.clippedSamples} clipped samples")
            val comp = p.compression
            if (comp != null && comp.fired) { askCompression(s, name, isMlp, p) { keepPosition(s, name, isMlp, p, dropped, replace) }; return@run }
            keepPosition(s, name, isMlp, p, dropped, replace)
        }
        render()
    }

    private fun askCompression(s: SessionSettings, name: String, isMlp: Boolean, p: PositionResult, keep: () -> Unit) {
        val c = p.compression!!
        val finding = "${c.worstDropText() ?: "its response dropped by ${Fmt.dbU(c.maxAbsDb)} at ${SpotQuality.hz(c.atHz)}"}, between the normal sweep and the one ${Fmt.dbU(c.stepDb)} quieter" + (c.rangeText()?.let { " ($it)" } ?: "")
        val msg = "$speaker compresses at this volume: $finding"   // the log and the event; the dialog title already says the first half
        log.add("Compression check: $msg")
        if (isFinishing || isDestroyed) return
        // offered on the first spot only (the compression check runs only there); the volume it is written from is read again at the tap
        val down = if (positions.isEmpty()) app.roomeq.android.engine.VolumeRules.sixDbDown(volumeNow) else null
        val from = volumeNow?.let { DisplayFmt.volume(Math.round(it).toString()) }
        val turnDown = if (down != null && from != null) "Turn down 6${Fmt.NB}dB and measure again" else null
        val body = "${finding.replaceFirstChar { it.uppercase() }}." + if (turnDown != null) "\n\nTurning down sets $speaker from $from to about ${DisplayFmt.volume(down.toString())} (half of its volume when you tap), an estimate of 6${Fmt.NB}dB lower; the result of the new spot says how much quieter it really was." else
            "\n\nTo measure lower, turn $speaker down in Before you measure, Volume, and measure this spot again."
        val dropped = DroppedSpot(p.signalRmsDbfs, p.side)
        val buttons = ArrayList<DialogButton>()
        buttons += DialogButton("Keep anyway", DialogRole.ALTERNATIVE) {
            compressionChoice = "kept anyway: %.1f dB at %.0f Hz".format(c.maxAbsDb, c.atHz)
            log.add("Compression: kept anyway ($name)")
            keep()
            recorder?.event(SavedSession.EVENT_COMPRESSION, null, "kept anyway: $msg")
        }
        if (turnDown != null && down != null) buttons += DialogButton(turnDown, DialogRole.ALTERNATIVE) {
            // the tap on this button is the user's go: the engine turns the volume down from the volume it reads now (never up), and only
            // when the speaker reports it, this spot is measured again (no play-confirm: the test sounds are confirmed already)
            changeVolume("Turning down $speaker",
                orElse = {
                    compressionChoice = "stopped: %.1f dB at %.0f Hz (turning down was not possible)".format(c.maxAbsDb, c.atHz)
                    log.add("Compression: $name dropped; $speaker was not turned down, nothing was measured again")
                },
                then = { ch ->
                    compressionChoice = "dropped, turned down 6 dB: %.1f dB at %.0f Hz".format(c.maxAbsDb, c.atHz)
                    log.add("Compression: $name dropped; $speaker turned down from ${DisplayFmt.volume(Math.round(ch.before!!).toString())} to ${DisplayFmt.volume(ch.requested.toString())} (about ${Fmt.dbU(6.0)}, assuming the percent follows amplitude) and measured again")
                    measure(dropped)
                },
            ) { engine().turnDownSixDb(playerId) }
        }
        // dropping the spot is the safe default; keeping a compressed measurement is the "do it anyway"
        buttons += DialogButton("Drop this spot", DialogRole.EXPECTED) {
            compressionChoice = "stopped: %.1f dB at %.0f Hz".format(c.maxAbsDb, c.atHz)
            log.add("Compression: stopped, $name dropped; turn $speaker down (Before you measure, Volume) and measure again")
            ui.status("$name not kept: $speaker compresses at this volume. Turn it down in Before you measure, Volume and measure again.", Tone.WARN)
            render()
        }
        ui.roleDialog("$speaker compresses at this volume", listOf(ui.dialogText(body).apply { setTextIsSelectable(true) }), buttons)
    }

    private fun keepPosition(s: SessionSettings, name: String, isMlp: Boolean, p: PositionResult, dropped: DroppedSpot?, replace: String? = null) {
        settingsUsed = settingsUsed ?: s
        recordPosition(s, p, replace)
        if (isMlp) nextIsMlp = false
        resultsTab.invalidate()
        ui.status("$name done. ${droppedNote(dropped, p.signalRmsDbfs, null)}".trimEnd())
        render()
        spotKept(replace)
    }

    // ---------------------------------------------------------------- a spot cut short, a spot much quieter than the others

    /** Spots the user chose to keep although they are much quieter than the others: not asked about again. */
    private val keptQuiet = HashSet<String>()

    internal fun spotKept(replaced: String?) {
        if (replaced != null) keptQuiet.remove(replaced)
        SpotLevels.quiet(positions).firstOrNull { it.name !in keptQuiet }?.let { q ->
            log.add("Level check: ${quietText(q)}")
            val curves = if (session?.fits.isNullOrEmpty()) "" else " Your curves and the speaker's EQ stay as they are until you fit and apply again."
            askQuiet(q, "To measure it again, put the mic back where it was for this spot.$curves", keep = { keptQuiet += q.name; spotKept(null) },
                again = { measure(replace = q.name) })
        }
    }

    private fun quietText(q: QuietSpot) = "${spotName(q.name)}${q.side?.let { " (${it.word})" } ?: ""} is ${Fmt.dbU(q.belowDb)} quieter than the other spots"

    /** After a kept spot (or refine pass): [again] (null: not offered) measures it once more, [keep] leaves it; [note] says what measuring again does, or why not. */
    private fun askQuiet(q: QuietSpot, note: String, keep: () -> Unit, again: (() -> Unit)?) {
        if (isFinishing || isDestroyed) return
        val body = "${quietText(q)}. The speaker may have turned itself down while it was measured, or the mic was much farther from it.\n\n${CaptureCutShortException.HINT}\n\n$note"
        ui.roleDialog("A spot is much quieter", listOf(ui.dialogText(body).apply { setTextIsSelectable(true) }), listOfNotNull(
            DialogButton("Keep", DialogRole.CANCEL) { log.add("Level check: ${q.name} kept"); keep() },
            again?.let { DialogButton("Measure again", DialogRole.ALTERNATIVE) { log.add("Level check: ${q.name} measured again"); it() } },
        ))
    }

    /** The speaker cut the test sound short on every try: nothing of [what] was kept; [earlier]: what it was to replace, still there. */
    private fun askCutShort(what: String, e: CaptureCutShortException, earlier: String? = null, again: () -> Unit) {
        if (isFinishing || isDestroyed) return
        val body = "${e.message}. It was tried ${MeasurementEngine.MAX_CUT_SHORT_REPEATS + 1} times, so ${if (earlier == null) "$what was not kept." else "the new measurement was not kept. The earlier $earlier is still kept."}\n\n${CaptureCutShortException.HINT}"
        ui.roleDialog("The speaker stopped too early", listOf(ui.dialogText(body).apply { setTextIsSelectable(true) }), listOf(
            DialogButton("Stop", DialogRole.CANCEL) { closeSpotCard() },
            // the failed card goes first: a refine pass sets the speaker up again before its next card, and that wait needs the Stop
            DialogButton("Try again", DialogRole.ALTERNATIVE) { closeSpotCard(); again() },
        ))
    }

    /** After "Turn down 6 dB and measure again": how much quieter the new spot really is than the one that was dropped (measured, not assumed). */
    private fun droppedNote(dropped: DroppedSpot?, leftDbfs: Double, rightDbfs: Double?): String {
        val change = dropped?.changeDb(leftDbfs, rightDbfs) ?: return ""
        if (!change.isFinite()) return ""
        log.add("Level of the spot measured again: ${Fmt.dbSignedU(change)} against the dropped spot (aimed for ${Fmt.dbSignedU(-6.0)})")
        return "It is ${Fmt.dbU(Math.abs(change))} ${if (change <= 0) "quieter" else "louder"} than the spot that was dropped (aimed for ${Fmt.dbU(6.0)} quieter). "
    }

    private sealed class PositionOutcome {
        class Done(val position: PositionResult) : PositionOutcome()
        class Pair(val pair: MeasurementEngine.SidePair) : PositionOutcome()
        class Resampled(val e: app.roomeq.android.engine.StreamResampledException) : PositionOutcome()
        class Unconfirmed(val e: StreamUnconfirmedException) : PositionOutcome()
        class NeedsChain(val e: app.roomeq.android.engine.HighPassChainNeedsConfirmException) : PositionOutcome()
    }

    private fun askChain(e: app.roomeq.android.engine.HighPassChainNeedsConfirmException, again: () -> Unit) {
        val plan = e.plan
        log.add("Chain: ${e.message}")
        if (isFinishing || isDestroyed) return
        val t = app.roomeq.android.ui.OtherEqText
        chainDialog = ui.confirmChain(t.chainTitle(plan, speaker), t.chainConfirm(plan, speaker), t.chainButton(plan),
            onCancel = { log.add("Chain: stopped at the chain question; nothing was written") }) {
            chainConfirmed = true; confirmedPlan = plan; log.add("Chain: confirmed by the user (${t.chainButton(plan)})"); again()
        }
    }

    private fun askMeasureAnyway(name: String, e: StreamUnconfirmedException, again: () -> Unit) {
        log.error("Measuring $name", e)
        ui.status("Measuring $name: stopped, $speaker's EQ could not be confirmed.", Tone.WARN)
        if (isFinishing || isDestroyed) return
        ui.roleDialog("Can't confirm $speaker's EQ",
            listOf(ui.dialogText("Music Assistant did not say how it processed the test sound, so the app cannot confirm that $speaker's EQ was in place. Nothing was measured. Measuring anyway may give a result without the speaker's EQ in the path.").apply { setTextIsSelectable(true) }),
            listOf(
                DialogButton("Stop", DialogRole.EXPECTED) { log.add("Stop chosen: $name was not measured, $speaker's EQ could not be confirmed") },
                DialogButton("Measure anyway", DialogRole.ALTERNATIVE) { engine().acceptUnverifiedStream(e); again() },
            ), details = e.message)
    }

    private fun recordedOtherEq() = engine?.sessionOtherEq ?: session?.otherEqState

    /** Runs [write], which sets the speaker up for a measurement, and keeps how it was before the first such write ([setupBefore]). Worker thread. */
    private fun <T> keepingSetup(write: () -> T): T {
        val dsp = AppState.dspService()
        if (setupBefore == null) setupBefore = dsp.currentSetup(playerId)
        try { return write() }
        finally { setupBefore?.let { if (!dsp.writtenSince(it)) setupBefore = null } }   // nothing was written: the next write reads the speaker again
    }

    /** Sets the speaker up for a raw measurement, unless it still is ([rawReady]). */
    private fun setUpRaw(s: SessionSettings) {
        if (rawReady) return
        val before = prep
        val p = keepingSetup {
            engine().prepare(playerId, MeasureKind.RAW, highPass = s.highPass, chainConfirmed = chainConfirmed, otherEq = s.otherEq, adoptHighPass = s.adoptUserHighPass, recordedOtherEq = recordedOtherEq())
        }
        // switched off by an earlier set-up and still off: the session record still says so
        prep = if (before?.disabledOurs == true && !p.disabledOurs) PrepareResult(p.kind, true, p.reenabledOurs, p.dspDuring, p.stoppedPlayback) else p
        rawReady = true
    }

    private fun measurePosition(s: SessionSettings, name: String, isMlp: Boolean): PositionResult {
        // no other spot kept: only then the compression check, "turn down 6 dB" would leave the others at another volume
        val first = positions.isEmpty()
        val e = engine()
        setUpRaw(s)
        return if (s.mode == MeasureMode.SWEEP_SPOTS) e.measureSpot(playerId, name, isMlp, s.sweepsPerSpot, cal, s.nudgePauseMs,
            compressionCheck = first, fitRangeHz = SessionMath.rangeHz(cal))
        else e.measureMovingMic(playerId, name, isMlp, s.movingMicSeconds, cal) { sec -> ui.post { progress("$name: %.0f of %.0f s integrated".format(sec, s.movingMicSeconds)) } }
    }

    /** Creates the saved record when the first position is done (what the measurement ran through is known by then) and adds [p]. */
    private fun recordPosition(s: SessionSettings, p: PositionResult, replace: String? = null) {
        val rec = ensureRecorder(s)
        SpotQuality.rangesLine(p.name, SpotQuality.ranges(p, s.distortionLimits, s.highPass, includeNotes = true))?.let { log.add(it) }
        if (replace == null) rec.addPosition(p) else replaceRecorded(rec, replace, listOf(p))
        // the compression check belongs to the session (the first spot's sweeps 1, 1b, 1c), not to the spot
        if (rec.session.compressionCheck == null) p.compression?.let { c -> rec.update { it.compressionCheck = CompressionCheck(c, p.quietSweep, p.repeatSweep) } }
    }

    /** An Individual spot (left then right), with the side check after the first one. */
    private fun recordPair(s: SessionSettings, pr: MeasurementEngine.SidePair, replace: String? = null) {
        val rec = ensureRecorder(s)
        for (p in listOf(pr.left, pr.right)) SpotQuality.rangesLine("${p.name} ${p.side?.word ?: ""}".trim(), SpotQuality.ranges(p, s.distortionLimits, s.highPass, includeNotes = true))?.let { log.add(it) }
        if (replace == null) rec.addSidePair(pr) else replaceRecorded(rec, replace, listOf(pr.left, pr.right))
        rec.session.sideCheck?.takeIf { rec.session.positions.size == 2 }?.let { c -> log.add("Side check: ${c.kind.key}${c.text()?.let { t -> ": $t" } ?: ""}") }
    }

    /** [fresh] takes the place of the spot [name]; the cached curves that drew its old recording are worked out again without it. */
    private fun replaceRecorded(rec: SessionRecorder, name: String, fresh: List<PositionResult>) {
        val old = rec.session.positions.firstOrNull { it.name == name }?.spotId
        val had = rec.session.fits.filter { f -> old != null && (old in f.params.spotIds || f.right?.params?.spotIds?.contains(old) == true) }.map { it.id }
        val checked = old != null && rec.session.holdsCompressionCheck(old)
        rec.replaceSpot(name, fresh)
        if (checked) compressionChoice = null
        eqTab.redraw(rec.session, had)
        if (rec.session.sideCheck == null) sideCheckAck = false
    }

    private fun keepPair(s: SessionSettings, name: String, isMlp: Boolean, pr: MeasurementEngine.SidePair, dropped: DroppedSpot?, replace: String? = null) {
        settingsUsed = settingsUsed ?: s
        recordPair(s, pr, replace)
        if (isMlp) nextIsMlp = false
        resultsTab.invalidate()
        ui.status("$name done (left and right). ${droppedNote(dropped, pr.left.signalRmsDbfs, pr.right.signalRmsDbfs)}".trimEnd())
        render()
        spotKept(replace)
    }

    /** Individual: one spot = the left block, then the right block, mic held still between them. */
    private fun measurePair(s: SessionSettings, name: String, isMlp: Boolean): MeasurementEngine.SidePair {
        val e = engine()
        setUpRaw(s)
        val first = positions.isEmpty()
        val before: (Side) -> Unit = { side -> ui.post { instr.reset(); openSteps(s, "$name · ${side.word}", MeasureKind.RAW, firstSpot = first, prepares = false) } }
        if (s.mode == MeasureMode.SWEEP_SPOTS) return e.measureSpotSides(playerId, name, isMlp, s.sweepsPerSpot, cal, s.nudgePauseMs,
            compressionCheckSides = if (first) Side.entries.toSet() else emptySet(),
            fitRangeHz = SessionMath.rangeHz(cal), beforeSide = before)
        val out = Side.entries.associateWith { side ->
            before(side)
            e.measureMovingMic(playerId, name, isMlp, s.movingMicSeconds, cal, side) { sec -> ui.post { progress("$name · ${side.word}: %.0f of %.0f s integrated".format(sec, s.movingMicSeconds)) } }
        }
        return MeasurementEngine.SidePair(out[Side.L]!!, out[Side.R]!!)
    }

    /** The saved record of this session: created when the first spot is kept, with the channel facts of the session. */
    private fun ensureRecorder(s: SessionSettings): SessionRecorder {
        val rec = recorder ?: run {
            val now = System.currentTimeMillis()
            val dspDuring = prep?.dspDuring
            val ss = SavedSession(
                FileSessionStore.newId(openedAtMs, playerId), openedAtMs, now, BuildConfigCompat.version(this), BuildConfigCompat.versionCode(this),
                playerId, speaker, volume, MeasureKind.RAW, SessionStatus.IN_PROGRESS, s,
                cal = cal?.let { SavedCal.of(it, calName) },
                dspDuring = dspDuring,
                ourIndexDuring = dspDuring?.let { runCatching { AppState.editor.locate(playerId, it, resolve = false) }.getOrNull() },
                ourFilterSwitchedOff = prep?.disabledOurs == true,
                levelCheck = level,
                spl = splRecord(),
                otherEqState = engine?.sessionOtherEq,
            )
            ss.phone = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
            ss.captureInfo = input.info?.let { "${it.routed}; ${Fmt.hzU(it.deliveredRate.toDouble())} ${it.encoding}; source ${it.requestedSource}; ${it.deviceFormat}; effects ${it.effects}" } ?: "not opened"
            ss.maServer = AppState.connection.serverInfo?.let { "Music Assistant ${it.serverVersion} schema ${it.schemaVersion}" } ?: "?"
            ss.stimuliSha256 = AppState.stimulusHashes()
            CompareBridge.pendingFor(playerId).also { waiting -> if (CompareBridge.drainInto(ss)) waiting.forEach { log.add(it.logLine()) } }   // attempts made before the first spot belong to this session
            SessionRecorder(AppState.sessionStore, ss, onError = { e -> log.error("Saving the session on the phone", e) }, logSource = { log.lines }, onSaved = { CompareBridge.commit(ss.id) }).also { recorder = it }
        }
        rec.update {
            // the channel facts of the session, from the Setup rows (fixed once the first spot is kept)
            if (it.positions.isEmpty()) {
                it.outputChannels = engine?.outputChannels
                it.speakerLayout = AppState.speakerLayouts.get(playerId)
                it.channelMode = planMode() ?: if (app.roomeq.android.ma.PlayerChannels.isStereo(engine?.outputChannels)) ChannelMode.COMBINED else ChannelMode.MONO
            }
            it.otherEqState = engine?.sessionOtherEq ?: it.otherEqState; it.volumeText = volume; it.measureAnyway = engine?.measureAnyway; it.streamLine = streamLine(); it.sampleRate = engine?.sessionRate() ?: it.sampleRate; it.log = log.lines
        }
        return rec
    }

    private fun streamLine(): String? {
        val r = engine?.streamCheck
        val anyway = engine?.measureAnyway
        if (r == null && anyway == null) return null
        return buildString {
            if (r != null) {
                append("Stream check: ").append(r.line())
                if (r.verdict == StreamVerdict.UNVERIFIED) append("\nUNVERIFIED: what Music Assistant does to the test sound could not be seen, so this result is not confirmed to be free of normalization or a wrong DSP plan.")
            }
            if (anyway != null) {
                if (isNotEmpty()) append('\n')
                append("MEASURED ANYWAY: you chose to go on although Music Assistant did not report how it processed the test sound, so $speaker's EQ may not have been in the path. Treat this result as unconfirmed.")
            }
        }
    }

    // ---------------------------------------------------------------- a saved session

    private fun openSaved() {
        ui.run("Opening the session", { AppState.sessionStore.load(savedId!!) ?: throw IllegalStateException("this session is no longer on the phone") }) { s -> adopt(s) }
    }

    /** Screenshot tests: opens [s] as a saved session without the phone's store. */
    internal fun previewSaved(s: SavedSession, precomputed: Map<String, FitOutcome> = emptyMap()) { outcomes.putAll(precomputed); s.ensureSpotIds(); adopt(s) }

    private fun adopt(s: SavedSession) {
        playerId = s.playerId; speaker = s.speakerName
        recorder = SessionRecorder(AppState.sessionStore, s, onError = { e -> log.error("Saving the session on the phone", e) }, priorLog = s.log, onSaved = { CompareBridge.commit(s.id) })
        cal = s.micCal; calName = s.cal?.name; level = s.levelCheck; volume = s.volumeText; volumeNow = s.volumeText.trim().removeSuffix("%").trim().toDoubleOrNull()
        settingsUsed = s.settings
        compressionChoice = if (s.compressionCheckGone()) null else s.events.lastOrNull { it.type == SavedSession.EVENT_COMPRESSION }?.detail
        highPassView.set(s.settings.highPass); otherEqView.set(s.settings.otherEq)
        s.syncTree()
        resultsTab.invalidate()
        screen = if (s.fits.isNotEmpty()) "eq" else if (s.positions.isNotEmpty()) "results" else "measure"
        render()
        // Export from the speaker page's session menu: the session opens and saves its export once (Downloads/RoomEQ)
        if (intent.getStringExtra(EXTRA_THEN) == THEN_EXPORT) { intent.removeExtra(EXTRA_THEN); export() }
        if (!intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)) {
            reloadDevices()
            // what the speaker has now (silently; the re-enable offer needs it)
            AppState.background.execute { val r = runCatching { readOtherEq() }.getOrNull(); ui.post { if (r != null) { liveOtherEq = r.filters; render() } } }
        }
    }

    // ---------------------------------------------------------------- curves screen

    private fun otherEqState() = engine?.sessionOtherEq ?: session?.otherEq

    /** The filters this app switched off in this session and that are still off (all of them when the speaker's state could not be read). */
    internal fun remainingOff(): List<app.roomeq.android.ma.SwitchedOffFilter> {
        val st = otherEqState() ?: return emptyList()
        val live = liveOtherEq
        return st.switchedOff.filter { sw -> live == null || live.any { it.type == sw.type && it.hash == sw.hash && !it.enabled } }
    }

    internal fun otherEqLine(): String? {
        val st = otherEqState() ?: return null
        val chain = st.activeChain.any { it.contains("limiter", ignoreCase = true) }
        val base = when {
            st.mode == OtherEqMode.KEEP -> "Other EQ: kept"
            st.switchedOff.isEmpty() -> "Other EQ: nothing was on"
            remainingOff().isEmpty() -> "Other EQ: switched back on"
            else -> "Other EQ: switched off (${Fmt.count(remainingOff().size, "filter")})"
        }
        return base + if (chain) " · limiter kept" else ""
    }

    internal fun applyFacts(nodeId: String): ApplyFacts {
        val s = session
        val st = otherEqState()
        val hp = s?.settings?.highPass?.let { OtherEqTextHp(it) }
        val off = remainingOff()
        return ApplyFacts(
            highPass = hp, highPassState = "kept",
            otherEq = when { st == null -> null; st.mode == OtherEqMode.KEEP -> st.kept.size.takeIf { it > 0 }?.let { "Other EQ (${Fmt.count(it, "filter")})" }; else -> off.size.takeIf { it > 0 }?.let { "Other EQ (${Fmt.count(it, "filter")})" } },
            otherEqState = if (st?.mode == OtherEqMode.KEEP) "kept" else "off",
            limiterState = if (st?.activeChain?.any { it.contains("limiter", ignoreCase = true) } == true) "kept" else null,
            removes = off.map { it.description },
        )
    }

    // ---------------------------------------------------------------- fits

    internal fun addCurve(targetName: String, importText: String?) {
        val rec = recorder ?: run { ui.toast("Measure a spot first."); return }
        if (ui.busy) { ui.toast("Still working on the previous step."); return }
        val s = rec.session
        val target = try { TargetResolver.resolve(targetName, importText, session?.settings?.eqRateHz ?: engine?.streamRateHz ?: LegacyRate.HZ) } catch (e: Exception) { log.error("Target curve", e); PlainError.say(e).let { ui.showError("Could not read the curve", it.plain, details = it.details) }; return }
        // a new curve branches from the measurement: its fit settings start from the user's fit defaults (Settings; the built-in values until saved)
        val st = app.roomeq.android.ui.DefaultsStore.of(this).fit().applyTo(s.settings).copy(target = target, targetImportText = importText)
        val c = try { rec.session.addCurve(st, System.currentTimeMillis()) } catch (e: Exception) { PlainError.say(e).let { ui.showError("Add a curve", it.plain, details = it.details) }; return }
        rec.save()
        log.add("curve added: ${rec.session.displayName(c)}")
        curves.openNode(c.id)
        // adding a curve never starts a fit; the curve opens with its settings and "Fit now"
        ui.status("Curve added.")
        render()
    }

    /** Fits [nodeId] (a curve: from the raw sweeps; a refine pass: its EQ refined on the pass's spots) with [settings]. */
    internal fun fitNode(nodeId: String, settings: SessionSettings) {
        val rec = recorder ?: return
        val s = rec.session
        if (ui.busy) { ui.toast("Still working on the previous step."); return }
        val pass = s.pass(nodeId)
        val curveId = s.curveOf(nodeId)?.id ?: return
        // the fit carries the session's own distortion limits (Results › Distortion › Limits), not the copy the curve took when it was added:
        // a stored fit's settings become the session's (SavedSession.addFit), so an older copy would undo a change made there. No fit reads them.
        val st = DistortionDefaults.of(s.settings).applyTo(settings.copy(eqRateHz = engine?.streamRateHz ?: s.settings.eqRateHz))
        val idx = s.usedIndices(pass?.id)
        if (idx.isEmpty()) { ui.toast("No spot of this measurement is in use. Put a spot back, or measure a new refine pass."); return }
        val params = FitParams(st, idx, passId = pass?.id)
        val run = FitRun(log, st, idx.size, persist = { rec.event(SavedSession.EVENT_FIT, null, it) })
        fitRun = run; fittingNode = nodeId; run.started(); tick.postDelayed(fitTick, 500)
        eqTab.bind()
        // an Individual session fits each side to its own spots (left, then right) and stores them as one fit
        val stereo = s.channelMode == ChannelMode.INDIVIDUAL && s.positionsOf(params).any { it.side != null }
        ui.run("Fitting", {
            if (!stereo) Retune.fit(s, params, run.control, run.onProgress) to null
            else Retune.fitSides(s, params, run.control) { sp -> run.sideIndex = sp.index; run.sideTotal = sp.total; run.sideWord = sp.side.word; run.onProgress(sp.progress) }.let { it.left to it }
        }, always = { fitRun = null; fittingNode = null; tick.removeCallbacks(fitTick) }, failed = { render() }) { (o, so) ->
            run.finished(o)
            val f = synchronized(s) { if (so != null) rec.addStereoFit(so, if (pass == null) curveId else null) else rec.addFit(params, o, if (pass == null) curveId else null) }
            outcomes[f.id] = o
            so?.let { outcomes[f.id + RIGHT] = it.right }
            curves.drafts.remove(nodeId)
            runCatching { s.choose(f.id, choiceState.last()) }
            shownOpt.remove(nodeId)
            rec.save()
            log.add("fit ${f.id}: ${o.bands.size} filters${if (o.structureLabel.isNotEmpty()) " (${o.structureLabel})" else ""}, goal +-${Fmt.dbU(o.flatnessDb)}, target level ${Fmt.dbU(o.targetLevelDb)}, ${o.usedPositionCount} spot(s)")
            AppState.prefs.edit().putString("target.$playerId", st.target.name).apply()
            ui.status(if (so == null) "Fit ready: ${Fmt.count(o.bands.size, "filter")}, predicted average error ${Fmt.dbU(o.residualRmsDb)}."
                else "Fit ready: left ${Fmt.count(so.left.bands.size, "filter")}, right ${Fmt.count(so.right.bands.size, "filter")}.")
            render()
        }
        render()
    }

    internal fun chooseOption(nodeId: String, key: String) {
        val s = session ?: return
        val f = s.chosenFit(nodeId) ?: return
        shownOpt[nodeId] = key
        choiceState.remember(key)
        runCatching { s.choose(f.id, key) }
        recorder?.save()
        log.add("showing ${key} for ${f.id}")
        eqTab.bind()
    }

    /** The choice [key] of a stored fit as the stored fit it is (a row picked from the table is rebuilt from the outcome). */
    private fun fitForKey(f: StoredFit, key: String): StoredFit {
        if (SessionMath.pickedN(key) != null) outcomes[f.id]?.choice(key)?.let { return Retune.toStored(f.id, f.atMs, f.params, it) }
        return f.optionFit(key)
    }

    // ---------------------------------------------------------------- apply / preset / undo / re-enable

    private fun optionName(f: StoredFit) = f.params.settings.let { SessionMath.optionText(f.option, f.bands.size, it.peakAllowDb, it.peakAllowGoal) }

    /**
     * Apply also saves the speaker's preset "<speaker> - req - <curve>". When one with that name exists the user is asked first
     * ([Ui.confirmOverwrite]): Overwrite goes on and replaces it; Cancel aborts the whole Apply, so the speaker and its presets stay as they are.
     */
    internal fun applyNode(nodeId: String, key: String) {
        val s = session ?: return
        val curve = s.curveOf(nodeId)?.let { s.displayName(it) } ?: run { applyNodeChecked(nodeId, key); return }
        ui.run("Checking $speaker's presets", { AppState.dspService().findPreset(speaker, curve) }, retry = { applyNode(nodeId, key) }) { existing ->
            if (existing == null) applyNodeChecked(nodeId, key)
            else ui.confirmOverwrite("Overwrite the preset?", "A preset named ${existing.name} already exists on this speaker. Overwrite it?") { applyNodeChecked(nodeId, key) }
        }
    }

    private fun applyNodeChecked(nodeId: String, key: String) {
        val s = session ?: return
        val f = s.chosenFit(nodeId) ?: run { ui.toast("Fit first."); return }
        val sf = fitForKey(f, key)
        ApplyFlow.check(sf.bands, sf.summedEqMaxDb, f.params.settings.eqRateHz)?.let { fail("Apply refused", it); return }
        // an Individual curve writes both sides; each side is checked against 0 dB
        if (f.right != null) ApplyFlow.check(f.eqFor(key), f.params.settings.eqRateHz)?.let { fail("Apply refused", it); return }
        val cond = appliedView(nodeId, key)?.state?.takeIf { it.needsConditions }?.let { app.roomeq.android.engine.ApplyConditions(s.settings.highPass, s.settings.otherEq) }
        if (!fromSaved || s.positions.isEmpty()) { writeApply(f, sf, null, cond); return }
        ui.run("Reading $speaker's DSP chain", {
            StaleGuard.check(AppState.editor, s.playerId, s.dspDuring, s.ourIndexDuring, AppState.connection.getDsp(s.playerId))
        }, retry = { applyNode(nodeId, key) }) { st ->
            if (!st.stale) { writeApply(f, sf, null, cond); return@run }
            if (isFinishing || isDestroyed) return@run
            ui.roleDialog("The speaker's other EQ changed",
                listOf(ui.dialogText("$speaker's other EQ changed since this measurement, so the result may be wrong. Measure again, or apply anyway.").apply { setTextIsSelectable(true) }),
                listOf(
                    DialogButton("Measure again", DialogRole.EXPECTED) {
                        recorder?.event(SavedSession.EVENT_STALE, f.id, "warned (${st.diffs.joinToString("; ")}); chose: measure again, nothing written")
                        ui.status("Not applied: $speaker's other EQ changed since this measurement. Measure again (new session).", Tone.WARN)
                    },
                    DialogButton("Apply anyway", DialogRole.ALTERNATIVE) { writeApply(f, sf, "warned (${st.diffs.joinToString("; ")}); chose: apply anyway", cond) },
                ), details = st.diffs.joinToString("\n").ifEmpty { null })
        }
    }

    private fun writeApply(f: StoredFit, sf: StoredFit, staleNote: String?, conditions: app.roomeq.android.engine.ApplyConditions? = null) {
        val s = session ?: return
        val curveName = s.curveOf(f.nodeId)?.let { s.displayName(it) } ?: sf.params.settings.target.name
        // the exact bands of the chosen choice (both sides for an Individual curve)
        val eq = if (f.right != null) f.eqFor(sf.option.ifEmpty { f.option }) else AppEq(sf.bands)
        // Apply turns the speaker's DSP on when it is off; that also starts every other filter in the chain, so the user is asked first
        ui.run("Checking $speaker's DSP", { ApplyFlow.planDsp(AppState.dspService(), playerId, eq, conditions, remainingOff()) }, retry = { writeApply(f, sf, staleNote, conditions) }) { plan ->
            if (plan.othersSwitchedOn.isEmpty()) { writeApplyNow(f, sf, staleNote, conditions, eq, curveName); return@run }
            ui.confirmOverwrite("Turn on Music Assistant's DSP?",
                "Music Assistant's DSP is off for this speaker. Applying turns it on, which also turns on: ${plan.othersSwitchedOn.joinToString("; ")}.",
                ok = "Apply and turn them on", cancel = "Cancel") {
                recorder?.event(SavedSession.EVENT_APPLY, f.id, "DSP was off; chose: apply and turn on ${plan.othersSwitchedOn.joinToString("; ")}")
                writeApplyNow(f, sf, staleNote, conditions, eq, curveName)
            }
        }
    }

    private fun writeApplyNow(f: StoredFit, sf: StoredFit, staleNote: String?, conditions: app.roomeq.android.engine.ApplyConditions?, eq: AppEq, curveName: String) {
        val s = session ?: return
        rawReady = false
        ui.run("Applying to $speaker", {
            staleNote?.let { recorder?.event(SavedSession.EVENT_STALE, f.id, it) }
            ApplyFlow.apply(AppState.connection, AppState.dspService(), AppState.editor, playerId, speaker, eq, "apply $curveName (${if (fromSaved) "saved session" else sf.kind.name.lowercase()})", f.params.settings.eqRateHz, conditions,
                remove = remainingOff(), presetCurve = curveName)
        }, failed = { e -> if (e !is MeasurementCancelled && e !is app.roomeq.android.engine.ApplyRefused) settleAfterFailedApply(eq) }) { rb ->
            setupBefore = null
            rb.ratesNote?.let { log.add("Apply: $it"); recorder?.event(SavedSession.EVENT_APPLY, f.id, it) }
            val optKey = SessionMath.appliedOption(sf.kind, sf.option)
            val detail = SessionMath.appliedDetail(SessionMath.appliedLabel(sf.kind, optionName(sf)), rb.stored.size, rb.filterIndex + 1, rb.maxSummedDb, s.isReapply(f.id, optKey))
            log.add(detail)
            recorder?.event(SavedSession.EVENT_APPLY, f.id, detail, optKey)
            val extra = (if (rb.dspTurnedOn) " Music Assistant's DSP was off and is now on." else "") + (if (rb.removed.isNotEmpty()) " Removed ${Fmt.count(rb.removed.size, "other EQ filter")} this app had switched off." else "") +
                (rb.preset?.let { " Preset \"${it.name}\" saved." } ?: rb.presetError?.let { " The preset was NOT saved: ${PlainError.sayText(it).plain}" } ?: "")
            rb.presetError?.let { log.add("Apply: the preset was not saved: $it") }
            rb.preset?.let { p -> recorder?.event(SavedSession.EVENT_PRESET, f.id, "preset \"${p.name}\" (id ${p.presetId})") }
            ui.status("Read back from $speaker: ${Fmt.count(rb.stored.size, "band")} in filter ${rb.filterIndex + 1} of the chain, highest combined boost ${Fmt.dbSignedU(rb.maxSummedDb)}.$extra", if (rb.presetError != null) Tone.WARN else Tone.OK)
            render(); readLiveDsp(force = true)
            curves.appliedSnack()
        }
    }

    /** An apply ended in an error: read the speaker again and say plainly whether the filter landed (reads only). */
    private fun settleAfterFailedApply(eq: AppEq) {
        val pid = playerId; val name = speaker
        AppState.background.execute {
            val r = runCatching { ApplyFlow.settle(AppState.connection, AppState.editor, pid, name, eq) }.getOrElse { log.error("Reading the speaker again after the failed apply", it); ApplyFlow.SettleResult(ApplyFlow.Settled.UNREADABLE, "The speaker could not be read again.") }
            log.add("apply interrupted: ${r.text}")
            ui.post {
                if (r.state == ApplyFlow.Settled.LANDED) setupBefore = null
                ui.status(r.text, if (r.state == ApplyFlow.Settled.LANDED) Tone.OK else Tone.WARN); render() }
        }
    }

    internal fun savePreset(nodeId: String) {
        val s = session ?: return
        val curve = s.curveOf(nodeId)?.let { s.displayName(it) } ?: return
        fun go() {
            ui.run("Saving the preset", {
                // the set before and after, so a curve added to it (or one replaced) starts the automatic re-match
                val dsp = AppState.dspService()
                val before = SetSnapshot.of(dsp.listPresetSet(speaker))
                val p = dsp.savePreset(playerId, speaker, curve)
                Triple(p, before, SetSnapshot.of(dsp.listPresetSet(speaker)))
            }) { (p, before, after) ->
                ui.status(if (p == null) "This app has no fit on $speaker yet: apply a fit first." else "Preset saved: \"${p.name}\" (id ${p.presetId}).", if (p == null) Tone.WARN else Tone.OK)
                log.add("preset ${p?.name}")
                if (p != null) recorder?.event(SavedSession.EVENT_PRESET, s.chosenFit(nodeId)?.id, "preset \"${p.name}\" (id ${p.presetId})")
                if (p != null) setChanged(before, after)
            }
        }
        // the preset is read first: with a same-named one the user is asked (Cancel is the filled default)
        ui.run("Checking $speaker's presets", { AppState.dspService().findPreset(speaker, curve) }) { existing ->
            if (existing == null) ui.confirm("Save preset?", "Saves $speaker's whole current sound-processing chain (with this app's fit on) as the Music Assistant preset \"${DspEditor.presetName(speaker, curve)}\".", "Save") { go() }
            else ui.confirmOverwrite("Overwrite the preset?", "A preset named ${existing.name} already exists on this speaker. Overwrite it?") { go() }
        }
    }

    /** A curve was added to the speaker's set or a set preset was deleted: when the set's levels no longer match, the re-match is offered (its start dialog asks first: the noise is audible). */
    internal fun setChanged(before: SetSnapshot, after: SetSnapshot) {
        AppState.presetWatcher.onSetChanged(playerId, before, after) { openCompare(rematch = true) }
    }

    internal fun undo() {
        val snap = AppState.snapshots.last(playerId) ?: run { ui.toast("Nothing to undo."); return }
        runUndo(snap, force = false)   // the button says what it restores; the only confirm is "the speaker changed since" (in runUndo)
    }

    private fun runUndo(snap: app.roomeq.android.ma.DspSnapshot, force: Boolean) {
        rawReady = false
        ui.run("Undoing", { AppState.dspService().undoChecked(playerId, force) }, retry = { runUndo(snap, force) }) { res -> undoResult(snap, res, force) }
    }

    /** What an undo came back with: done, nothing to undo, or (the one question) the speaker's DSP changed after this app wrote it. */
    internal fun undoResult(snap: app.roomeq.android.ma.DspSnapshot, res: app.roomeq.android.ma.UndoResult, force: Boolean) {
        UndoFlow.handle(ui, res, undoForced = { runUndo(snap, force = true) },
            onLiveChanged = { d -> log.add("undo ${snap.label}: not done, the speaker's DSP changed after the apply ($d)") },
            onNothing = {
                ui.status("Nothing was restored: no undo entry was left for $speaker.", Tone.WARN)
                log.add("undo ${snap.label}: no undo entry was left")
                render()
            },
            onRestored = {
                ui.status("Restored the setup from before \"${snap.label}\".", Tone.OK)
                log.add("undo ${snap.label}" + if (force) " (after later changes in Music Assistant, confirmed)" else "")
                recorder?.event(SavedSession.EVENT_UNDO, null, "undo of \"${snap.label}\"")
                setupBefore?.let { if (!AppState.dspService().changedSince(it)) setupBefore = null }   // the undo brought it all back
                readLiveDsp(force = true)
                if (snap.label.startsWith("disable ours")) prep = prep?.let { PrepareResult(it.kind, false, it.reenabledOurs, it.dspDuring, it.stoppedPlayback) }
                render()
            },
        )
    }

    /** The multi-choice question of the filters this app switched off and that are still off (screenshots: returns the dialog). */
    internal fun reenableDialog(list: List<app.roomeq.android.ma.SwitchedOffFilter>): AlertDialog? {
        val t = app.roomeq.android.ui.OtherEqText
        return ui.pickMany(t.REENABLE_TITLE, t.reenableIntro(speaker), t.reenableItems(list), "Switch on", t.REENABLE_FOOTER) { chosen ->
            if (ui.busy || previewBusy) { ui.toast("Wait for the measurement to end."); return@pickMany }
            log.add("Other EQ: switching back on ${chosen.size} of ${list.size} filters")
            rawReady = false
            ui.run("Switching other EQ back on", { AppState.dspService().reenableOtherEq(playerId, list, chosen) }, retry = { reenableOtherEq() }) { r ->
                ui.status(r.summary(), if (r.reenabled.isEmpty() || r.notFound.isNotEmpty() || r.dspOff) Tone.WARN else Tone.OK)
                log.add(t.reenableEventDetail(r))
                recorder?.event(SavedSession.EVENT_OTHER_EQ_ON, null, t.reenableEventDetail(r))
                // what the speaker has now decides whether the offer stays
                AppState.background.execute { val o = runCatching { readOtherEq() }.getOrNull(); ui.post { if (o != null) liveOtherEq = o.filters; render() } }
                render()
            }
        }
    }

    internal fun reenableOtherEq() {
        if (ui.busy || previewBusy) { ui.toast("Not while a spot is being measured."); return }
        val list = remainingOff().takeIf { it.isNotEmpty() } ?: run { ui.toast("Everything this app switched off is back on."); return }
        reenableDialog(list)
    }

    private fun needsRestore() = setupBefore?.let { AppState.dspService().changedSince(it) } == true
    private fun restoreText() = "This session changed $speaker's sound settings for a measurement and nothing new was applied. " +
        "Put them back as they were before this session measured? Changes made since are overwritten.\n\n" +
        "\"Leave as it is\" changes nothing: the speaker stays as it is now, so the EQ from before this session may stay off."

    /** The one question of the three ways out of a session that left the speaker changed ([needsRestore]). [then] stands in for closing the screen. */
    private fun askLeave(title: String, then: (() -> Unit)? = null) {
        // scrolls: with very large text the words and three stacked buttons are taller than a small screen
        ui.roleDialog(title, listOf(ScrollView(this).apply { addView(ui.dialogText(restoreText())) }), listOf(
            DialogButton("Cancel", DialogRole.CANCEL),
            DialogButton("Leave as it is", DialogRole.ALTERNATIVE) { log.add("left the speaker's sound settings as they are"); endSession(putBack = false, then = then) },
            DialogButton("Put them back and leave", DialogRole.EXPECTED) { endSession(then = then) },
        ))
    }

    /** Closes the session. Without [putBack] nothing is written to the speaker, and the undo entries stay. */
    private fun endSession(putBack: Boolean = true, then: (() -> Unit)? = null) {
        engine?.cancel()
        val leave = { recorder?.end(log.lines); input.close(); if (then != null) then() else finish() }
        val before = setupBefore
        if (putBack && before != null && needsRestore()) {
            rawReady = false
            ui.run("Putting $speaker's sound settings back", { AppState.dspService().restoreSetup(before) }, retry = { endSession(then = then) }) {
                setupBefore = null
                leave()
            }
        } else leave()
    }

    // ---------------------------------------------------------------- refine a curve (a pass inside this session)

    /** "Start refine" in the curve's Refine sheet: with its settings ([choice]). */
    internal fun startRefine(curveId: String, choice: app.roomeq.android.ui.RefineChoice) { refineChoice = choice; refineCurve(curveId) }

    private fun refineCurve(curveId: String, replaces: String? = null) {
        // a failed spot's card goes when the user starts again (Retry, or a new refine), as in measure()
        if (spotCard?.failedShown == true) closeSpotCard()
        val s = session ?: return
        if (ui.busy) { ui.toast("Still working on the previous step."); return }
        if (s.rootIsLegacyRefine) { ui.toast(app.roomeq.android.engine.SessionTree.LEGACY_REFINE_MESSAGE); return }
        refineCurve = curveId
        refineReplaces = replaces
        engine?.recoverMic()
        if (!micReady()) {
            ui.toast("Check the mic first: the refine measures with it.")
            pendingAfterMic = { refineCurve(curveId, replaces) }
            if (devices.isEmpty()) reloadDevices()
            measureTab.micSheet(); return
        }
        val flow = RefineFlow(AppState.connection, engine(), AppState.dspService(), AppState.editor)
        ui.run("Reading $speaker", { flow.readLive(playerId) }, retry = { refineCurve(curveId, replaces) }) { live ->
            val check = flow.check(s, live)
            refineCheck = check
            if (!check.ok) {
                refineBlock = RefineBlock(check.message() ?: "The speaker is not as it was measured.", check.mismatches.map { RestoreAction(it.what.name, restoreLabel(it)) })
                eqTab.bind(); curves.showRefine(curveId)
                return@run
            }
            refineBlock = null; eqTab.bind()
            preflightThenRefine(flow, curveId, replaces)
        }
        render()
    }

    private fun restoreLabel(m: ConditionMismatch): String = when (val r = m.restore) {
        is ConditionMismatch.Restore.Volume -> "Set the volume back to ${DisplayFmt.volume(r.percent.toString())}"
        is ConditionMismatch.Restore.HighPassSetting -> r.highPass.let { h -> if (h == null) "Remove the high-pass" else "Put the high-pass back: ${OtherEqTextHp(h)}" }
        ConditionMismatch.Restore.OtherEqOff -> "Switch the other EQ off again"
    }

    /** A "Restore" button of the refine condition check (the Refine sheet). */
    internal fun restoreCondition(kind: String) {
        val m = refineCheck?.mismatches?.firstOrNull { it.what.name == kind } ?: return
        val curveId = refineCurve ?: return
        val flow = RefineFlow(AppState.connection, engine(), AppState.dspService(), AppState.editor)
        ui.confirm("Restore the session's conditions?", "${m.text}\n\n${restoreLabel(m)}. Nothing plays.", "Restore") {
            rawReady = false
            ui.run("Restoring", { keepingSetup { flow.restore(playerId, m) } }, retry = { restoreCondition(kind) }) { r ->
                log.add("refine condition restored: ${r.log}")
                refineCurve(curveId, refineReplaces)
            }
        }
    }

    private fun preflightThenRefine(flow: RefineFlow, curveId: String, replaces: String? = null) {
        val s = session ?: return
        ui.run("Checking $speaker", { engine().preflight(playerId) }, retry = { preflightThenRefine(flow, curveId, replaces) }) { pf ->
            volume = pf.volumeText; volumeNow = pf.player.volumeLevel
            val name = s.curve(curveId)?.name ?: curveId
            val what = "this curve's fit ($name) is put on $speaker first, then every spot is measured again with it on: ${if (s.settings.mode == MeasureMode.SWEEP_SPOTS) "${s.settings.sweepsPerSpot} sweeps per spot" else "pink noise"}, no compression check"
            ui.confirm(PlayConfirm.title(speaker), PlayConfirm.message(speaker, pf, what, false), "Play test sounds") {
                engine().confirmSession(pf); confirmed = true
                log.add("Test sounds confirmed at volume ${DisplayFmt.volume(pf.volumeText)} (refine of $name${refineChoice?.let { c -> ", up to ${c.maxNewFilters} new filters, " + if (c.mainSeatOnly) "main spot only" else "all spots" } ?: ""})")
                runPass(flow, curveId, replaces)
            }
        }
        render()
    }

    /** [replaces]: a quiet pass that is measured again; it is deleted only once the new one is done. */
    private fun runPass(flow: RefineFlow, curveId: String, replaces: String? = null) {
        val rec = recorder ?: return
        val s = rec.session
        val name = s.curve(curveId)?.name ?: curveId
        refineReplaces = replaces
        rawReady = false   // the pass puts the curve's EQ on the speaker, also when it is then stopped or fails
        instr.reset()
        // the spots so far are on the Measure screen: the pass runs there and goes back to where it was started when it ends
        if (screen != "measure") { refineReturn = screen; screen = "measure" }
        ui.run("Measuring with $name on", {
            val spots = s.usedPositions().map { it.name to it.isMlp }.distinct().let { all -> if (refineChoice?.mainSeatOnly == true) all.filter { it.second }.ifEmpty { all } else all }
            try { PassOutcome.Done(keepingSetup { flow.measurePass(s, curveId, chainConfirmed = chainConfirmed, spots = spots,
                replaces = replaces,
                beforeSpot = { i, spot -> ui.post { instr.reset(); openSteps(s.settings, spot, MeasureKind.REFINE, firstSpot = false, prepares = i == 0) } },
                onSpot = { _, p -> ui.post { steps?.let { m -> m.finish(p.warnings, p.analysisMs.values.sum()); spotCard?.update(m, instruction) } } }) }) }
            catch (e: app.roomeq.android.engine.HighPassChainNeedsConfirmException) { PassOutcome.NeedsChain(e) }
            catch (e: StreamUnconfirmedException) { PassOutcome.Unconfirmed(e) }
            catch (e: RefineFlow.ConditionsDifferException) { PassOutcome.Differs(e) }
        }, retry = { refineCurve(curveId, replaces) }, handled = { e ->
            if (e !is CaptureCutShortException) false else {
                ui.status("Measuring with $name on: ${e.message}. ${if (replaces == null) "The pass was not kept" else "The earlier refine pass is still kept"}.", Tone.ERROR)
                askCutShort("this refine pass", e, earlier = replaces?.let { "refine pass" }) { runPass(flow, curveId, replaces) }
                true
            }
        }, failed = { e ->
            dismissStopAsk()
            steps?.let { m -> if (e is MeasurementCancelled) m.stopped() else m.failed(PlainError.say(e).plain); spotCard?.update(m, instruction) }
            endProgress(keepCard = e !is MeasurementCancelled); leaveMeasureScreen(); render()
        }) { out ->
            dismissStopAsk(); endProgress(); leaveMeasureScreen()
            when (out) {
                is PassOutcome.NeedsChain -> { steps?.let { m -> m.failed("The speaker's DSP is off; asked what to do before anything was written"); spotCard?.update(m, instruction) }; askChain(out.e) { runPass(flow, curveId, replaces) } }
                is PassOutcome.Unconfirmed -> { steps?.let { m -> m.failed("Music Assistant did not say how it plays the test sound; asked what to do"); spotCard?.update(m, instruction) }; askMeasureAnyway(name, out.e) { runPass(flow, curveId, replaces) } }
                is PassOutcome.Differs -> { refineCheck = out.e.check; refineBlock = RefineBlock(out.e.check.message() ?: "The speaker is not as it was measured.", out.e.check.mismatches.map { RestoreAction(it.what.name, restoreLabel(it)) }); showScreen("eq"); curves.showRefine(curveId) }
                is PassOutcome.Done -> passMeasured(flow, curveId, out.m, replaces)
            }
        }
        render()
    }

    private fun leaveMeasureScreen() { refineReturn?.let { screen = it }; refineReturn = null }

    private sealed class PassOutcome {
        class Done(val m: RefineFlow.PassMeasurement) : PassOutcome()
        class NeedsChain(val e: app.roomeq.android.engine.HighPassChainNeedsConfirmException) : PassOutcome()
        class Unconfirmed(val e: StreamUnconfirmedException) : PassOutcome()
        class Differs(val e: RefineFlow.ConditionsDifferException) : PassOutcome()
    }

    private fun passMeasured(flow: RefineFlow, curveId: String, m: RefineFlow.PassMeasurement, replaces: String? = null) {
        val rec = recorder ?: return
        val s = rec.session
        val now = System.currentTimeMillis()
        // the curve's EQ was written for the pass: that is an Apply of its node (so the tree says what is on the speaker)
        if (m.put.written) rec.update { it.events += m.put.event(now) }
        setupBefore = null   // a completed pass: the curve's EQ stays on
        // the quiet pass that was measured again goes only now that the new one exists
        val old = replaces?.let { s.pass(it) }
        val pass = flow.recordPass(s, curveId, m.positions, now, m.appliedBands, rec, appliedEq = m.appliedEq, replaces = replaces)
        // a replacement takes the old pass's id, so look for the old pass itself
        if (old != null && s.passes.none { it === old }) log.add("Level check: refine pass $replaces replaced")
        // the refine sheet's "max new filters" is the pass's fit setting (shown, editable, before Fit this pass)
        refineChoice?.let { c -> curves.drafts[pass.id] = (s.curve(curveId)?.settings ?: s.settings).copy(refineMaxNewFilters = c.maxNewFilters) }
        log.add("refine pass ${pass.id} added under ${s.curve(curveId)?.name}: ${m.positions.size} spot(s)")
        steps?.let { st -> spotCard?.update(st, instruction) }
        // measuring a pass never starts the refit by itself; the pass opens with its settings and "Fit now"
        showScreen("eq"); curves.openNode(pass.id)
        ui.status("Refine pass measured: check its fit settings, then tap Fit this refine pass.")
        render()
        SpotLevels.quiet(m.positions).firstOrNull()?.let { q ->
            log.add("Level check: ${quietText(q)} (refine pass ${pass.id})")
            askQuiet(q, "Measure again repeats the whole refine pass. The new one takes this one's place when it is done.", keep = {}) { runPass(flow, curveId, pass.id) }
        }
    }

    /** "Measured with": volume, high-pass, other EQ, the channel facts and the sample rate. */
    internal fun measuredFacts(s: SavedSession): List<Pair<String, String>> = buildList {
        add("Volume" to DisplayFmt.volume(s.volumeText))
        add("High-pass" to (s.settings.highPass?.let { hpShort(it) + if (s.settings.adoptUserHighPass) " (the speaker's own filter)" else "" } ?: "None"))
        add("Other EQ" to when {
            !s.otherEqRecorded -> "Left on (saved before 0.2.8)"
            s.settings.otherEq == OtherEqMode.KEEP -> "Kept"
            else -> (s.otherEq?.switchedOff?.size ?: 0).let { n -> if (n == 0) "Switched off: nothing was on" else "Switched off: $n filter${if (n == 1) "" else "s"}" }
        })
        channelFacts(s).forEach { add(it) }
        // sessions saved before 0.3.1 were measured at 48 kHz (the only rate those versions had)
        add("Sample rate" to (s.sampleRate?.let { rateValue(it) } ?: "48\u00A0kHz (before 0.3.1)"))
    }

    // ---------------------------------------------------------------- Applied state, rename, delete, session menu

    /** The speaker's DSP as last read (for the Applied state), when, and why the last read failed. */
    @Volatile internal var liveDsp: JsonObject? = null
    private var liveDspAt: Long? = null
    private var liveDspError: String? = null
    internal var liveDspTried: Long? = null
    private var readingDsp = false
    private val appliedCache = HashMap<String, app.roomeq.android.ui.AppliedView>()
    /** Screenshot and UI tests: the Applied state of a node as given (nothing is read from a speaker). */
    internal var previewApplied: ((nodeId: String, key: String, want: AppEq) -> app.roomeq.android.ui.AppliedView?)? = null
    /** The refine sheet's settings for the refine that runs now. */
    private var refineChoice: app.roomeq.android.ui.RefineChoice? = null

    /** Reads the speaker's DSP in the background (read only) and redraws the Curves screen with the Applied state. */
    internal fun readLiveDsp(force: Boolean = false) {
        if (intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false) || playerId.isEmpty() || readingDsp) return
        if (!force && liveDspTried != null && System.currentTimeMillis() - liveDspTried!! < 5_000) return
        readingDsp = true; liveDspTried = System.currentTimeMillis()
        AppState.background.execute {
            val r = runCatching { AppState.connection.getDsp(playerId) }
            ui.post {
                readingDsp = false
                r.onSuccess { liveDsp = it; liveDspAt = System.currentTimeMillis(); liveDspError = null; appliedCache.clear() }
                    .onFailure { liveDspError = PlainError.say(it).plain; log.error("Applied state: the speaker could not be read", it) }
                if (!isDestroyed && screen == "eq") eqTab.bind()
            }
        }
    }

    /** The Applied state of [nodeId] with the choice [key]: compares what the speaker has with what that choice writes. */
    internal fun appliedView(nodeId: String, key: String): app.roomeq.android.ui.AppliedView? {
        val s = session ?: return null
        val want = runCatching { s.eqOf(nodeId, key.ifEmpty { null }) }.getOrNull() ?: return null
        previewApplied?.let { return it(nodeId, key, want) }
        val live = liveDsp ?: return app.roomeq.android.ui.AppliedView(null, null, want, null, liveDspError)
        val ck = "$nodeId|$key|$liveDspAt|${s.events.size}"
        appliedCache[ck]?.let { return it }
        val st = runCatching { app.roomeq.android.engine.AppliedState.compare(AppState.editor, playerId, live, want, s.settings.highPass, s.settings.otherEq, s.appliedEventOf(nodeId)?.atMs) }
            .onFailure { log.error("Applied state", it) }.getOrNull()
        val have = runCatching { AppState.editor.locate(playerId, live)?.let { AppState.editor.filters(live)[it] as? JsonObject }?.let { AppEq.fromFilter(it) } }.getOrNull()
        return app.roomeq.android.ui.AppliedView(st, have, want, liveDspAt, null).also { appliedCache[ck] = it }
    }

    /** A fit setting of an unfitted curve changed: kept with the curve (its shown name may change with it). */
    internal fun saveCurveSettings(nodeId: String, st: SessionSettings) {
        val rec = recorder ?: return
        rec.session.curve(nodeId)?.let { c -> c.settings = st; rec.save() }
    }

    /**
     * Results › Distortion › Limits › Save: [lim] become this session's own distortion limits. They go into the session's settings and its
     * file, so they last and reach the export, and Results judges the spots with them from this redraw on. Only the warnings change: the spots,
     * curves, fits and applied state stay as they are (no fit reads the limits). Refused, changing nothing: a limit outside 0.1 % to 30 %
     * (IllegalArgumentException, the SessionSettings check) or a step still running (IllegalStateException).
     */
    internal fun saveSessionLimits(lim: DistortionDefaults) {
        val rec = recorder ?: throw IllegalStateException("Measure a spot first.")
        if (ui.busy || previewBusy) throw IllegalStateException("Still working on the previous step. Save the limits when it has finished.")
        val was = DistortionDefaults.of(rec.session.settings)
        val next = lim.applyTo(rec.session.settings)
        if (lim == was) return
        val written = synchronized(rec) { rec.session.settings = next; rec.save() }
        log.add("distortion limits of this session: H2 ${Fmt.pctU(was.h2Pct)}, H3 ${Fmt.pctU(was.h3Pct)}, H4-H5 ${Fmt.pctU(was.h45Pct)} -> " +
            "H2 ${Fmt.pctU(lim.h2Pct)}, H3 ${Fmt.pctU(lim.h3Pct)}, H4-H5 ${Fmt.pctU(lim.h45Pct)} (warnings only; measurements and fits unchanged)")
        render()
        if (written) curves.snack("Distortion limits saved for this session.")
        else curves.snack("The new limits are shown, but the session could not be saved on the phone.", null)
    }

    internal fun renameCurve(curveId: String, name: String?) {
        val rec = recorder ?: return
        runCatching { rec.session.renameCurve(curveId, name) }.onFailure { PlainError.say(it).let { s -> ui.showError("Rename curve", s.plain, details = s.details) }; return }
        rec.save()
        log.add("curve renamed: ${rec.session.curve(curveId)?.let { rec.session.displayName(it) }}")
        render()
    }

    /** Both confirms answered Delete: the curve, its passes, their fits and measurements go; nothing is sent to the speaker. */
    internal fun deleteCurve(curveId: String) {
        val rec = recorder ?: return
        if (ui.busy) { ui.toast("Wait for the current step to end."); return }
        val name = rec.session.curve(curveId)?.let { rec.session.displayName(it) } ?: curveId
        val r = runCatching { rec.removeCurve(curveId) }.getOrElse { PlainError.say(it).let { s -> ui.showError("Delete curve", s.plain, details = s.details) }; return }
        log.add("curve deleted: $name (${Fmt.count(r.passIds.size, "refine pass", "refine passes")}, ${Fmt.count(r.fits, "fit")})${if (r.wasOnSpeaker) "; it was on the speaker, which was not changed" else ""}; nothing was sent to the speaker")
        ui.status("Deleted $name. The speaker's EQ is not changed.", Tone.OK)
        curves.showTree(); render()
    }

    internal fun deletePass(passId: String) {
        val rec = recorder ?: return
        if (ui.busy) { ui.toast("Wait for the current step to end."); return }
        val curveId = rec.session.pass(passId)?.curveId ?: return
        val r = runCatching { rec.removeLastPass(curveId) }.getOrElse { PlainError.say(it).let { s -> ui.showError("Delete refine pass", s.plain, details = s.details) }; return }
        log.add("refine pass deleted: $passId (${Fmt.count(r.fits, "fit")})${if (r.wasOnSpeaker) "; it was on the speaker, which was not changed" else ""}; nothing was sent to the speaker")
        ui.status("Refine pass deleted. The speaker's EQ is not changed.", Tone.OK)
        curves.openNode(curveId); render()
    }

    /**
     * The header's ⋯ menu. On every tab it is the session's: Export session (Downloads/RoomEQ), Export to…, Session details and a red Delete
     * session. While a curve is open it is ONE sheet: the curve's items, then these session items, then the red deletes last.
     */
    internal fun sessionMenu(): Sheet {
        val open = openCurveNode()
        if (open != null) {
            val sh = curves.menuSheet(open, sessionItems = { addSessionItems(it) }, sessionDanger = { addSessionDelete(it) }).show()
            curves.lastSheet = sh
            return sh
        }
        val sh = ui.sheet().title("Session")
        sh.root.tag = "sheet-session-menu"
        addSessionItems(sh); addSessionDelete(sh)
        sh.secondary("Close").tag = "close"
        return sh.show()
    }

    private fun addSessionItems(sh: Sheet) {
        menuItem(this, ui.pal, sh, "Export session", "menu-export", "Saves to Downloads/RoomEQ on this phone") { export() }
        menuItem(this, ui.pal, sh, "Export to\u2026", "menu-export-to", "Choose another place") { exportTo() }
        menuItem(this, ui.pal, sh, "Session details", "menu-session-details", "Speaker, microphone, method and what it was measured with") { sessionDetails() }
    }

    private fun addSessionDelete(sh: Sheet) {
        menuItem(this, ui.pal, sh, "Delete session", "menu-delete-session", "Removes it from this phone.", ui.pal.danger) { deleteSession() }
    }

    /** "Session details": the facts of this session, read only (what the Setup screen's Session card and Measured with list showed). */
    internal fun sessionDetails(): Sheet {
        val sh = ui.sheet().title("Session details")
        sh.root.tag = "sheet-session-details"
        val s = session
        val facts = ArrayList<Pair<String, String>>()
        facts += "Speaker" to speaker.ifEmpty { "-" }
        facts += "Started" to FitText.dateTime(s?.createdAtMs ?: openedAtMs)
        facts += "Microphone" to (device()?.let { AudioInputs.label(it) } ?: s?.captureInfo?.takeIf { it.isNotEmpty() && it != "not opened" }?.substringBefore(";") ?: "-")
        facts += "Calibration file" to (cal?.let { c -> CalNames.shown(calName, c.headerLines.firstOrNull()) } ?: "None")
        val st = s?.settings
        facts += "Method" to if ((st?.mode ?: if (modeMoving) MeasureMode.MOVING_MIC else MeasureMode.SWEEP_SPOTS) == MeasureMode.MOVING_MIC) "Moving mic" else "Spots, ${st?.sweepsPerSpot ?: sweeps} sweeps each"
        facts += "Spots" to (s?.spotCount()?.let { (used, total) -> if (used == total) "$total" else "$used of $total used" } ?: "0")
        facts += "Curves" to (s?.curves?.size ?: 0).toString()
        if (s != null && s.positions.isNotEmpty()) facts += measuredFacts(s)
        s?.appVersion?.let { facts += "Measured with the app" to it }
        ui.within(sh.body) { ui.kv().set(facts) }
        sh.secondary("Close").tag = "close"
        return sh.show()
    }

    /** The Compare screen of this speaker (the mic is closed here first: the Compare screen opens its own). */
    internal fun openCompare(rematch: Boolean = false, reason: String? = null) {
        if (playerId.isEmpty()) { ui.toast("Open a speaker first."); return }
        val hp = runCatching { highPassView.value() }.getOrNull()?.frequencyHz
        input.close()
        rawReady = false   // the Compare screen writes the speaker's DSP
        startActivity(CompareActivity.intent(this, playerId, speaker, volumeNow, hp, rematch, device()?.let { AudioInputs.key(it) }, CompareBack.ORIGIN_SESSION))
    }

    override fun onResume() {
        super.onResume()
        // records the Compare screen made (level matches, A/B and blind runs) belong to this session
        session?.let { s ->
            val waiting = CompareBridge.pendingFor(s.playerId)
            if (CompareBridge.drainInto(s)) {
                waiting.forEach { log.add(it.logLine()) }   // each attempt in the session log, in plain words
                recorder?.save(log.lines); log.add("session: the Compare screen's records were added")
            }
        }
    }

    /** The header's ‹ on a tab: back to the speaker's page (asks first when a measurement changed the speaker's sound settings and nothing was applied). */
    private fun leaveSession() {
        if (needsRestore()) askLeave("Leave the session?")
        else { input.close(); finish() }
    }

    // ---------------------------------------------------------------- export

    /** The export text of what is open (null when there is nothing to export yet). */
    internal fun exportText(): String? {
        log.add("session export requested")
        val s = session?.settings ?: settingsUsed ?: readSettings() ?: return null
        val i = input.info
        val st = AppState.stimuli()
        val c = cal
        val ctx = SessionExport.Context(
            BuildConfigCompat.version(this),
            "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            i?.let { "${it.routed}; ${Fmt.hzU(it.deliveredRate.toDouble())} ${it.encoding}; source ${it.requestedSource}; ${it.deviceFormat}; effects ${it.effects}" } ?: (session?.captureInfo?.takeIf { it.isNotEmpty() } ?: "not opened"),
            c?.let { CalNames.shown(calName, it.headerLines.firstOrNull()) + " " + "%.2f-%.0f Hz".format(it.minHz, it.maxHz) },
            AppState.connection.serverInfo?.let { "Music Assistant ${it.serverVersion} schema ${it.schemaVersion}" } ?: (session?.maServer ?: "?"),
            st.lastSweepUrl() ?: NOT_PLAYED, st.lastPinkUrl() ?: NOT_PLAYED,
            appVersionCode = BuildConfigCompat.versionCode(this),
            calFile = c?.let { SessionExport.CalFileInfo(calName, it.headerLines.firstOrNull(), it.freqHz.size, it.minHz, it.maxHz, it.sensFactorDb) },
            lastError = log.lastError ?: AppState.connLog.lastError,
            connectionEvents = AppState.connLog.lines,
            stream = engine?.streamCheck,
            measureAnyway = engine?.measureAnyway,
            stimulusSweepM6Url = st.lastSweepM6Url() ?: "",
            rangeHz = SessionMath.rangeHz(c),
            compressionChoice = compressionChoice,
            stimulusSha256 = AppState.stimulusHashes(),
            sampleRate = engine?.sessionRate(),
            reopened = fromSaved,
            maUrl = AppState.maUrl,
        )
        // a reopened saved session's events are the log of its measurement, then a marker, then this opening's lines
        val events = recorder?.fullLog(log.lines) ?: log.lines
        // the result is the choice that is chosen (and Apply writes), not the fit's first choice
        val node = curves.openNodeId?.let { id -> session?.node(id) }
        val f0 = node?.let { session?.chosenFit(it.id) } ?: session?.fits?.lastOrNull()
        val key = node?.chosenOption ?: f0?.option ?: ""
        // a curve not drawn yet (the screen has not shown it) is worked out here, so the export always carries the fit
        val shown = f0?.let { f -> outcomes[f.id] ?: runCatching { Retune.show(session!!, f) }.onFailure { log.error("Showing ${f.id} for the export", it) }.getOrNull() }?.let { o -> o.choice(key) ?: o }
        val sideFits = f0?.right?.let { r -> runCatching { mapOf(Side.L to (shown ?: Retune.show(session!!, f0)), Side.R to Retune.show(session!!, r.optionFit(key))) }.getOrNull() }
        // level-match attempts of the Compare screen that no session holds yet are exported too: a failed attempt is never "nothing to export"
        return SessionExport.build(ctx, s, level, prep, positions, shown, events, session, sideFits, pendingLevelMatches = CompareBridge.pendingFor(playerId))
    }

    /** "Export session": saves the file to the phone's Downloads folder (Download/RoomEQ/) and copies the text; the message says where it went. */
    internal fun export() {
        val txt = exportText() ?: return
        val name = app.roomeq.android.engine.ExportNaming.fileName(speaker, System.currentTimeMillis())
        val saved = runCatching { ExportSaver.saveToDownloads(this, name, txt) }.onFailure { log.error("Saving the export to Downloads", it) }.getOrNull()
        val copied = ui.copy("Session export", txt)
        if (saved != null) {
            log.add("session export saved: ${saved.path}")
            ui.status(saved.message(if (copied) txt.length else null) + if (copied) "" else " It is too large for the clipboard, so it was not copied.", Tone.OK)
        } else if (copied) ui.status("Session export copied (${txt.length} characters). It could NOT be saved to Downloads: use Export to... and pick a folder.", Tone.WARN)
        else ui.status("The session export could NOT be saved to Downloads and is too large to copy: use Export to... and pick a folder.", Tone.ERROR)
    }

    private var pendingExport: String? = null

    /**
     * "Delete session": asks first (red button), then removes this session's file from the phone and leaves the screen. The speaker is not
     * touched (nothing is sent to Music Assistant) and Undo history stays valid: it is kept on the phone by speaker, not by session.
     */
    internal fun deleteSession() {
        val rec = recorder
        if (rec == null) { ui.toast("Nothing to delete: this session has not been saved yet."); return }
        ui.confirmDestructive("Delete this session?", "This can't be undone. The speaker's EQ is not changed.", "Delete", cancel = "Keep") {
            val existed = rec.deleteSession()
            log.add("session deleted from this phone (the speaker was not touched)")
            ui.toast(if (existed) "Session deleted." else "Session was already gone.")
            finish()
        }
    }

    /** "Export to...": the save-as picker, for any other folder or app. */
    internal fun exportTo() {
        val txt = exportText() ?: return
        pendingExport = txt
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = app.roomeq.android.engine.ExportNaming.MIME
            putExtra(Intent.EXTRA_TITLE, app.roomeq.android.engine.ExportNaming.fileName(speaker, System.currentTimeMillis()))
        }, REQ_EXPORT)
    }

    // ---------------------------------------------------------------- files

    internal fun pickFile(req: Int) {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, req)
    }

    @Deprecated("simple Activity result")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == REQ_EXPORT) {
            val txt = pendingExport; pendingExport = null
            val uri = data?.data
            if (res != RESULT_OK || uri == null || txt == null) { ui.status("Export canceled; nothing was saved.", Tone.NEUTRAL); return }
            val shownName = displayNameOf(contentResolver, uri)
            runCatching { ExportSaver.writeTo(this, uri, txt) }
                .onSuccess { log.add("session export saved to the picked place: $shownName"); ui.status("Session export saved as $shownName in the place you picked.", Tone.OK) }
                .onFailure { log.error("Saving the export to the picked place", it); ui.status("The export could not be saved there. Pick another place.", Tone.WARN) }
            return
        }
        if (res != RESULT_OK) return
        val uri = data?.data ?: return
        val name = displayNameOf(contentResolver, uri)
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: throw IllegalStateException("the file could not be opened")
        } catch (e: Exception) {
            log.error("Reading $name", e); PlainError.say(e).let { ui.showError("Could not read $name", it.plain, details = it.details) }; return
        }
        when (req) {
            REQ_CAL -> {
                val parsed = try { MicCal.parse(text) } catch (e: Exception) {
                    log.error("Calibration file $name", e)
                    ui.showError("Not a calibration file", "$name has no readable calibration lines. Expected lines of \"frequency dB\".", details = PlainError.say(e).details); return
                }
                device()?.let { calPrefs.edit().putString("text." + AudioInputs.key(it), text).putString("name." + AudioInputs.key(it), name).apply() }
                cal = parsed; calName = name; loadCal()
                log.add("calibration file loaded: $name, ${parsed.freqHz.size} points, header: ${parsed.headerLines.firstOrNull()?.take(120) ?: "(none)"}")
                measureTab.refreshMicSheet(); render()
            }
            REQ_CURVE -> {
                val c = runCatching { CurveImporter.parse(text, name.substringBeforeLast('.')) }
                c.onFailure { log.error("Target curve file $name", it); ui.showError("Could not read the curve", "$name could not be read as a target curve. Expected lines of \"frequency dB\".", details = PlainError.say(it).details) }
                c.onSuccess { ic ->
                    log.add("target curve imported: $name (${ic.format}), ${ic.curve.name}")
                    ui.toast("Imported ${ic.curve.name} (${ic.format})")
                    curves.curveImported(ic.curve.name, text)
                }
            }
        }
    }

    companion object {
        /** A progress line that starts like this is engine detail (sample counts): the event log keeps it, the status banner does not show it. */
        internal const val ENGINE_DETAIL_PREFIX = "Capture check:"
        /** What Stop costs: the first sentence of the Stop question. */
        private const val STOP_LOSES = "This spot's sweeps are thrown away, including the compression check if it has run."
        /** Advice, not a rule. The line quotes the Audyssey guidance only (later positions at ear height, within about 2 ft (60 cm) of the first); the back-wall part is general placement advice. Dirac's own rule (at least 30 cm between positions) is not quoted in it. */
        internal val NEXT_SPOT_ADVICE = "Next spot: put the mic at ear height, within about ${Fmt.withUnit("2", "ft")} (${Fmt.withUnit("60", "cm")}) of the main spot, and away from the back wall."
        internal const val HEAP_LOG_MS = 10_000L; internal const val RIGHT = ":R"; const val REQ_EXPORT = 13; const val REQ_CAL = 12; const val REQ_CURVE = 11; const val NOT_PLAYED = "(no test sound played yet in this session)"
        /** What to do once a saved session is open (extra): [THEN_EXPORT] saves its export (the speaker page's Export). */
        const val EXTRA_THEN = "then"
        const val THEN_EXPORT = "export"
    }
}
