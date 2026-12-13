package app.roomeq.android

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.capture.displayNameOf
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionFileException
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.engine.SessionStatus
import app.roomeq.android.engine.SessionSummary
import app.roomeq.android.ui.FitText
import app.roomeq.android.ui.Fmt
import app.roomeq.android.ui.KvList
import app.roomeq.android.ui.PlainError
import app.roomeq.android.ui.Tone
import app.roomeq.android.ui.Ui
import app.roomeq.android.ui.dp
import app.roomeq.android.ui.dpF
import app.roomeq.android.ui.rounded

/** Every saved session, newest first, one card each. Open one to re-fit, compare, export the APO text or apply; import a session file here. */
class SessionsActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var listBox: LinearLayout
    private val log = EventLog()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        ui = Ui(this, log)
        ui.title("Saved sessions", "Every measurement is saved on this phone as it goes. Open one to fit it again without measuring, compare fits, or apply one. Press and hold a session to delete it.")
        ui.section("Import")
        ui.btn("Import a session file") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, REQ_IMPORT)
        }
        ui.caption("Export a session from its screen, then import that file here to keep it across a reinstall or move it to another phone. The file holds the whole session (spots, curves, fits and what was applied). On another phone, also enter the Music Assistant address and token again: they are not in the file.")
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ui.within(ui.col) { ui.add(listBox, top = 0) }
        ui.show()
    }

    override fun onResume() { super.onResume(); if (!intent.getBooleanExtra(HomeActivity.EXTRA_PREVIEW, false)) refresh() }
    override fun onDestroy() { ui.shutdown(); super.onDestroy() }

    private fun refresh() {
        ui.run("Reading saved sessions", { AppState.sessionStore.list() }) { list -> showList(list) }
    }

    /** One card per session (also used by the screenshot test). */
    internal fun showList(list: List<SessionSummary>) {
        ui.status(if (list.isEmpty()) "No saved sessions yet. Measure a speaker, or import a session file." else "${Fmt.count(list.size, "saved session")}, newest first.")
        listBox.removeAllViews()
        list.forEach { s -> listBox.addView(card(s), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }) }
    }

    private fun card(s: SessionSummary) = LinearLayout(this).apply {
        val pal = ui.pal
        orientation = LinearLayout.VERTICAL
        background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(android.graphics.Color.argb(50, 128, 128, 128)), rounded(pal.card, dpF(12), pal.stroke, dp(1)), null)
        setPadding(dp(14), dp(12), dp(14), dp(12)); minimumHeight = dp(48)
        isClickable = true
        setOnClickListener { startActivity(Intent(this@SessionsActivity, SessionActivity::class.java).putExtra("id", s.id)) }
        // v0.3.1: long-press deletes (after a red confirmation); the speaker is not touched
        setOnLongClickListener { askDelete(s); true }
        tag = "session-card-" + s.id
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
            addView(TextView(context).apply { text = s.speakerName; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(context).apply { text = "Open ›"; textSize = 14f; setTextColor(pal.accent) })   // the tap cue
        })
        addView(TextView(context).apply { text = FitText.dateTime(s.createdAtMs); textSize = 14f; setTextColor(pal.text2) })
        addView(KvList(context, pal).apply {
            set(listOf(
                "Type" to s.typeText,
                "Spots" to s.positions.toString(),
                "Target" to s.targetName,
                "Fits" to if (s.fits == 0) "Not fitted yet" else s.fits.toString(),
                "Applied" to FitText.nbUnits(s.appliedText),
            ) + if (s.status == SessionStatus.IN_PROGRESS) listOf("State" to "Stopped partway") else emptyList())
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
    }

    /** Long-press on a card: "Delete this session?" with a red Delete and a quiet Cancel. Returns the dialog (for the tests). */
    internal fun askDelete(s: SessionSummary) = ui.confirmDestructive("Delete this session?", "${s.speakerName}, ${FitText.dateTime(s.createdAtMs)}. This can't be undone. The speaker's EQ is not changed.", "Delete") { delete(s.id) }

    internal fun delete(id: String) {
        ui.run("Deleting the session", { AppState.sessionStore.delete(id) }) { existed ->
            ui.toast(if (existed) "Session deleted." else "That session was already gone.")
            refresh()
        }
    }

    @Deprecated("simple Activity result")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ_IMPORT || res != RESULT_OK) return
        val uri = data?.data ?: return
        val name = displayNameOf(contentResolver, uri)
        ui.run("Importing $name", {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: throw IllegalStateException("the file could not be opened")
            try { AppState.sessionStore.import(text).let { (s, had) -> (if (had) "$name: this phone already has that session (${s.speakerName}); nothing was changed." else "Imported ${s.speakerName}: ${Fmt.count(s.positions.size, "spot")}, ${Fmt.count(s.fits.size, "fit")}.") to (null as SessionFileException?) } }
            catch (e: SessionFileException) { "" to e }
        }) { (msg, err) ->
            if (err != null) {
                // plain words in the banner and the dialog; the file's own error text sits under "Details"
                val say = PlainError.say(err)
                val plain = "$name was not imported and nothing on this phone was changed. ${say.plain}"
                ui.status(plain, Tone.ERROR); ui.showError("Session file", plain, details = say.details)
            } else { refresh(); ui.toast(msg) }
        }
    }

    companion object { const val REQ_IMPORT = 31 }
}
