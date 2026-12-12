package app.roomeq.android.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.JobRunner
import app.roomeq.android.engine.MeasurementCancelled
import java.util.concurrent.Executors

/**
 * Programmatic views (no XML layouts) and one background worker per screen.
 *
 * A screen is a pinned area at the top (the status [banner], and while measuring the large [instruction] with the latest step
 * under it) above a scrolling column of titled cards ([section]). Content helpers ([body], [caption], [btn], [edit], [table],
 * [kv], [callouts], [graph] ...) add to the current card. [log] is where failures are recorded as
 * "h:mm:ss AM ERROR <label>: <ExceptionClass>: <message>" (the session events).
 */
class Ui(private val a: Activity, private val log: EventLog = EventLog()) {
    val pal = Pal.of(a)
    val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val runner = JobRunner(log, worker, app.roomeq.android.AppState.drops) { main.post(it) }
    val busy: Boolean get() = runner.busy

    /** The scrolling column of cards. */
    val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.dp(16), a.dp(4), a.dp(16), a.dp(24)) }
    val scroll = ScrollView(a).apply { addView(col); isFillViewport = true }
    /** Pinned status banner (neutral / warning / error). */
    val banner = BannerView(a, pal)
    /** Large current instruction while measuring ("Spot 2 of 4 — sweep 1 of 3 — keep the mic still"), and the latest step under it. */
    val instruction = TextView(a).apply { textSize = 20f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text); visibility = View.GONE }
    val step = TextView(a).apply { textSize = 12f; setTextColor(pal.text2); visibility = View.GONE; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val pinned = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; setPadding(a.dp(16), a.dp(8), a.dp(16), a.dp(4))
        addView(instruction); addView(step)
        addView(banner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(4) })
    }
    val root = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; setBackgroundColor(pal.bg)
        addView(pinned, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(View(a).apply { setBackgroundColor(pal.stroke) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(1)))   // where the pinned area ends and the scrolling cards begin
        addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private var target: LinearLayout = col

    /** Puts the screen up: pinned area + scrolling cards, clear of the status bar, cut-out, navigation bar and keyboard. */
    fun show() { Insets.pad(root); a.setContentView(root) }

    /** Shows [msg] in the pinned banner (empty hides it). */
    fun status(msg: CharSequence, tone: Tone = Tone.NEUTRAL) = banner.set(msg, tone)

    /** The large instruction (null hides it) and the latest step under it. */
    fun instruct(text: String?, stepText: String? = null) {
        instruction.text = text ?: ""; instruction.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        step.text = stepText ?: ""; step.visibility = if (stepText.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    // ---------------------------------------------------------------- structure

    /** Screen title and an optional one-line explanation, above the cards. */
    fun title(t: String, sub: String? = null) {
        within(col) {
            add(TextView(a).apply { text = t; textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) }, top = 8)
            if (sub != null) add(TextView(a).apply { text = sub; textSize = 14f; setTextColor(pal.text2) }, top = 4)
        }
    }

    /** A titled card in the column; what follows goes into it. */
    fun section(title: String, subtitle: String? = null): Section = Section(a, pal, title, subtitle = subtitle).also { addCard(it) }

    /** A card that starts closed ("Advanced", "Details"); tap its title to open it. */
    fun collapsible(title: String, subtitle: String? = null, expanded: Boolean = false): Section =
        Section(a, pal, title, collapsible = true, expanded = expanded, subtitle = subtitle).also { addCard(it) }

    /** A closed group inside the current card (no card of its own), e.g. the fit's Advanced settings. Call [resume] after it. */
    fun nestedCollapsible(title: String, subtitle: String? = null): Section {
        val s = Section(a, pal, title, collapsible = true, expanded = false, subtitle = subtitle)
        s.background = rounded(pal.stripe, a.dpF(10), pal.stroke, a.dp(1)); s.setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(14))
        add(s, top = 12)
        target = s.body
        return s
    }

    private fun addCard(s: Section) {
        col.addView(s, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(12) })
        target = s.body
    }

    /** Adds to [box] instead of the current card while [block] runs. */
    fun within(box: LinearLayout, block: () -> Unit) { val t = target; target = box; try { block() } finally { target = t } }

    /** v0.2.9: empties the column for the next screen of the shell (the pinned banner stays). */
    fun reset() { col.removeAllViews(); target = col; scroll.scrollTo(0, 0) }

    fun rowCard(): RowCard = add(RowCard(a, pal))
    fun chips(): Chips = add(Chips(a, pal))
    fun tabs(): Tabs = add(Tabs(a, pal), top = 0)
    fun seg(): SegButtons = add(SegButtons(a, pal))
    fun sheet(): Sheet = Sheet(a, pal)
    /** A small grey heading above a card ("Session", "Measured with"). */
    fun cap(t: String) = add(TextView(a).apply { text = t; textSize = 12f; setTextColor(pal.text2); setPadding(a.dp(4), 0, 0, 0) }, top = 12)

    /** After a nested group: go on in [s]'s body (the card the group sits in). */
    fun resume(s: Section) { target = s.body }

    fun <T : View> add(v: T, top: Int = 8, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT): T {
        target.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height).apply { if (target.childCount > 0) topMargin = a.dp(top) })
        return v
    }

    fun box(): LinearLayout = add(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL })

    // ---------------------------------------------------------------- content

    fun body(t: String = "", selectable: Boolean = true) = add(TextView(a).apply { text = t; textSize = 14f; setTextColor(pal.text); setTextIsSelectable(selectable) })
    fun caption(t: String = "") = add(TextView(a).apply { text = t; textSize = 12f; setTextColor(pal.text2) })
    fun subhead(t: String) = add(TextView(a).apply { text = t; textSize = 16f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) }, top = 16)
    /** Monospace long text (logs, diagnostics, raw JSON): only inside a Details card. */
    fun mono(t: String = "") = add(TextView(a).apply { text = t; textSize = 12f; typeface = Typeface.MONOSPACE; setTextColor(pal.text2); setTextIsSelectable(true) })

    /** A Button whose disabled look (flat grey fill, grey text, see [Buttons]) comes from its state list; no transparency. */
    private class DimButton(c: Context) : Button(c)

    fun btn(t: String, primary: Boolean = false, f: () -> Unit): Button = add(DimButton(a).apply { text = t; Buttons.style(this, pal, primary); setOnClickListener { f() } })

    /** A destructive button (delete): red. Pair its handler with [confirmDestructive]. */
    fun dangerButton(t: String, f: () -> Unit): Button = add(DimButton(a).apply { text = t; Buttons.danger(this, pal); setOnClickListener { f() } })

    private fun label(t: String) = add(TextView(a).apply { text = t; textSize = 12f; setTextColor(pal.text2) }, top = 12)

    /** A field with its label above it (the label stays visible when the field has a value). */
    fun edit(label: String, value: String = "", hint: String = "", password: Boolean = false, number: Boolean = false, signed: Boolean = false): EditText {
        label(label)
        return add(EditText(a).apply {
            this.hint = hint; setText(value); isSingleLine = true; textSize = 16f; setTextColor(pal.text); setHintTextColor(pal.text2)
            minHeight = a.dp(48)
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or (if (signed) InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
        }, top = 0)
    }

    fun check(t: String, v: Boolean = false) = add(CheckBox(a).apply { text = t; isChecked = v; textSize = 14f; setTextColor(pal.text); minHeight = a.dp(48) }, top = 4)

    fun spinner(label: String?, items: List<String>, sel: Int = 0): Spinner {
        if (label != null) label(label)
        return add(Spinner(a).apply { minimumHeight = a.dp(48); setItems(items, sel) }, top = if (label != null) 0 else 8)
    }

    fun Spinner.setItems(items: List<String>, sel: Int = 0) {
        adapter = object : ArrayAdapter<String>(a, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply { textSize = 16f; setTextColor(pal.text); minHeight = a.dp(48); gravity = android.view.Gravity.CENTER_VERTICAL }
        }.apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        if (items.isNotEmpty()) setSelection(sel.coerceIn(0, items.size - 1))
    }

    fun table() = add(TableView(a, pal))
    fun choices() = add(ChoiceList(a, pal))
    fun kv() = add(KvList(a, pal))
    fun callouts() = add(Callouts(a, pal))
    fun graph(): CurveView = add(CurveView(a))

    fun toast(t: String) = main.post { Toast.makeText(a, t, Toast.LENGTH_LONG).show() }

    // ---------------------------------------------------------------- work

    /**
     * Run [work] off the UI thread; [done] on the UI thread with its result. One job at a time. The banner says what is running.
     * A failure is never silent: it goes to the event log (so into the session export), to the banner (red), and into an
     * AlertDialog with the exception class and message (with a Retry button when [retry] is given). A user stop is an amber banner.
     */
    fun <T> run(label: String, work: () -> T, retry: (() -> Unit)? = null, always: (() -> Unit)? = null, failed: ((Throwable) -> Unit)? = null, handled: ((Throwable) -> Boolean)? = null, done: (T) -> Unit) {
        val busyText = "$label…"
        val started = runner.run(
            label, work,
            onStart = { status(busyText) },
            onSuccess = { r -> always?.invoke(); if (banner.text.toString() == busyText) status(""); done(r); runner.lastDropNote?.let { toast(it) } },
            onFailure = { e ->
                always?.invoke(); failed?.invoke(e)
                if (handled?.invoke(e) == true) { if (banner.text.toString() == busyText) status("") }   // the caller shows its own ending dialog
                else if (e is app.roomeq.android.core.fit.FitCancelled) status("Fit canceled. Your measurement is kept.", Tone.WARN)
                else if (e is MeasurementCancelled) status("$label: stopped.", Tone.WARN)
                else {
                    val what = "${EventLog.className(e)}: ${e.message ?: "(no message)"}" + (runner.lastDropNote?.let { "\n\n$it" } ?: "")
                    status("$label failed: $what", Tone.ERROR)
                    showError("$label failed", what, retry)
                }
            },
        )
        if (!started) toast("Still working on the previous step.")
    }

    /** A dialog the user has to dismiss; [retry] adds a Retry button. Skipped (the error is already logged) when the screen is gone. */
    fun showError(title: String, msg: String, retry: (() -> Unit)? = null) {
        if (a.isFinishing || a.isDestroyed) return
        val d = AlertDialog.Builder(a).setTitle(title).setMessage(msg).setCancelable(true)
            .setNegativeButton("Close", null)
            .apply { if (retry != null) setPositiveButton("Retry") { _, _ -> retry() } }
            .show()
        d.window?.setBackgroundDrawable(rounded(pal.card, a.dpF(16), pal.stroke, a.dp(1)))
        d.findViewById<TextView>(android.R.id.message)?.apply { setTextIsSelectable(true); setTextColor(pal.text) }   // so the error text can be copied
        d.findViewById<TextView>(a.resources.getIdentifier("alertTitle", "id", "android"))?.setTextColor(pal.text)
        d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(pal.text2); d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(pal.accent)
    }

    fun confirm(title: String, msg: String, ok: String, onOk: () -> Unit) {
        if (a.isFinishing || a.isDestroyed) return   // a dialog on a finished screen throws BadTokenException
        dialog(title, listOf(textBlock(msg, pal.text)), ok, destructive = false, onOk = onOk)
    }

    /**
     * Ask before replacing something that exists: Cancel is the filled default button (the expected answer), Overwrite is a plain
     * text button. Returns the dialog (screenshots and tests).
     */
    fun confirmOverwrite(title: String, msg: String, ok: String = "Overwrite", cancel: String = "Cancel", onOk: () -> Unit): AlertDialog? {
        if (a.isFinishing || a.isDestroyed) return null
        return dialog(title, listOf(textBlock(msg, pal.text)), ok, destructive = false, onOk = onOk, cancel = cancel, okPrimary = false)
    }

    /**
     * Confirm a destructive action (delete a saved session): the button is red, and "This cannot be undone." closes the text
     * (added when [msg] does not already say it). Cancel is the quiet button.
     */
    fun confirmDestructive(title: String, msg: String, ok: String = "Delete", cancel: String = "Cancel", onOk: () -> Unit): AlertDialog? {
        if (a.isFinishing || a.isDestroyed) return null
        val text = if (msg.contains("cannot be undone", ignoreCase = true) || msg.contains("can't be undone", ignoreCase = true)) msg else "$msg This cannot be undone."
        return dialog(title, listOf(textBlock(text, pal.text)), ok, destructive = true, onOk = onOk, cancel = cancel)
    }

    /**
     * A confirmation with labelled [facts] above the explanation (the Apply dialog). [filters] are extra lines listed under
     * the facts, one per line (\"Peak 63 Hz, +3.0 dB, Q 4.2\"). [ok] is the filled button; Cancel is a low-weight text button.
     * The old call (title, facts, msg, ok, onOk) still works. Returns the dialog (for the screenshots).
     */
    fun confirmFacts(title: String, facts: List<Pair<String, String>>, msg: String, ok: String = "Apply", filters: List<String> = emptyList(), onOk: () -> Unit): AlertDialog? {
        if (a.isFinishing || a.isDestroyed) return null
        val parts = ArrayList<View>()
        // a fact value with several lines (\"7\\nPeak 63 Hz, ...\") keeps its first line in the label/value row; the other lines
        // are filter lines: they go in their own full-width block, one line each, never wrapped
        val perFilter = Regex("Filter \\d+")   // a caller that lists one fact per filter (\"Filter 1\" to \"Peak 285 Hz, ...\") gets the same full-width lines
        val rows = facts.filter { !perFilter.matches(it.first) }.map { (k, v) -> k to Fmt.glue(v.substringBefore('\n')) }
        val lines = filters + facts.flatMap { (k, v) -> if (perFilter.matches(k)) listOf(v) else v.split('\n').drop(1) }
        if (rows.isNotEmpty()) parts += KvList(a, pal).apply { set(rows, labelWeight = 0.45f) }
        if (lines.isNotEmpty()) parts += LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding(0, a.dp(8), 0, 0)
            lines.forEach { addView(TextView(a).apply {
                text = Fmt.glue(it).replace(" ", Fmt.NB); textSize = 14f; setTextColor(pal.text); setPadding(0, a.dp(2), 0, a.dp(2))
                maxLines = 1; isSingleLine = true
            }) }
        }
        if (msg.isNotEmpty()) parts += textBlock(msg, pal.text2, top = 12)
        return dialog(title, parts, ok, destructive = false, onOk = onOk)
    }

    /** A confirmation with a long, scrolling, selectable text in the one dialog look; [onCancel] runs when the user presses [cancel] (the dialog cannot be dismissed any other way). */
    fun confirmLong(title: String, msg: String, ok: String, cancel: String = "Cancel", onCancel: () -> Unit = {}, onOk: () -> Unit): AlertDialog? {
        if (a.isFinishing || a.isDestroyed) return null
        val scroll = ScrollView(a).apply { addView(textBlock(msg, pal.text).apply { setTextIsSelectable(true) }) }
        val d = dialog(title, listOf(scroll), ok, destructive = false, onOk = onOk, cancel = cancel)
        d.setCancelable(false)
        d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener { d.dismiss(); onCancel() }
        return d
    }

    /**
     * A dialog with [intro] text and one tick box per entry of [items] (all ticked at the start); [onOk] gets the ticked positions.
     * The action button is disabled while nothing is ticked. Returns the dialog (screenshots).
     */
    fun pickMany(title: String, intro: String, items: List<String>, ok: String, footer: String = "", onOk: (List<Int>) -> Unit): AlertDialog? {
        if (a.isFinishing || a.isDestroyed) return null
        val boxes = items.map { t -> CheckBox(a).apply { text = t; isChecked = true; textSize = 14f; setTextColor(pal.text); minHeight = a.dp(48) } }
        val parts = ArrayList<View>()
        parts += textBlock(intro, pal.text)
        parts += LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(0, a.dp(8), 0, 0); boxes.forEach { addView(it) } }
        if (footer.isNotEmpty()) parts += textBlock(footer, pal.text2, top = 8)
        val scroll = ScrollView(a).apply {
            addView(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; parts.forEach { addView(it) } })
        }
        val d = dialog(title, listOf(scroll), ok, destructive = false, onOk = { onOk(boxes.indices.filter { boxes[it].isChecked }) })
        fun sync() { d.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = boxes.any { it.isChecked } }
        boxes.forEach { it.setOnCheckedChangeListener { _, _ -> sync() } }
        return d
    }

    /**
     * v0.4: a dialog of the app's look with views of the caller's. [ok] is the positive button, [cancel] the negative one (null: none).
     * [okPrimary] true: [ok] is the filled button (the expected next step); false: [cancel] is (repeat and destructive actions never are the default).
     * Not closed by a tap outside it. Returns null on a finished screen.
     */
    fun dialogOf(title: String, parts: List<View>, ok: String, onOk: () -> Unit, cancel: String? = "Cancel", okPrimary: Boolean = true, onCancel: () -> Unit = {},
                 neutral: String? = null, onNeutral: () -> Unit = {}): AlertDialog? {
        if (a.isFinishing || a.isDestroyed) return null
        return dialog(title, parts, ok, destructive = false, onOk = onOk, cancel = cancel, okPrimary = okPrimary, onCancel = onCancel, neutral = neutral, onNeutral = onNeutral).also { it.setCanceledOnTouchOutside(false) }
    }

    /** A plain paragraph for [dialogOf]. */
    fun dialogText(t: String, color: Int = pal.text, top: Int = 0): TextView = textBlock(t, color, top)

    private fun textBlock(t: String, color: Int, top: Int = 0) = TextView(a).apply { text = t; textSize = 14f; setTextColor(color); setPadding(0, a.dp(top), 0, 0) }

    /**
     * The one dialog look: surface [Pal.card] (#1e2226 in dark), title and body in [Pal.text] / [Pal.text2] (both at least 4.5:1
     * on it), Cancel as a quiet text button and the action as a filled button (accent, or red when [destructive]).
     */
    private fun dialog(title: String, parts: List<View>, ok: String, destructive: Boolean, onOk: () -> Unit, cancel: String? = "Cancel", okPrimary: Boolean = true, onCancel: () -> Unit = {},
                       neutral: String? = null, onNeutral: () -> Unit = {}): AlertDialog {
        val v = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding(a.dp(24), a.dp(20), a.dp(24), a.dp(4))
            addView(TextView(a).apply { text = title; textSize = 20f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text); setPadding(0, 0, 0, a.dp(12)) })
            parts.forEach { addView(it) }
        }
        val d = AlertDialog.Builder(a).setView(v).setPositiveButton(ok) { _, _ -> onOk() }.apply { if (cancel != null) setNegativeButton(cancel) { _, _ -> onCancel() }; if (neutral != null) setNeutralButton(neutral) { _, _ -> onNeutral() } }.create()
        d.window?.setBackgroundDrawable(rounded(pal.card, a.dpF(16), pal.stroke, a.dp(1)))   // before show: the surface never depends on the show listener having run
        d.setOnShowListener {
            d.window?.setBackgroundDrawable(rounded(pal.card, a.dpF(16), pal.stroke, a.dp(1)))
            fun quiet(b: android.widget.Button?) = b?.apply {
                isAllCaps = false; textSize = 15f; minHeight = a.dp(48); background = null
                setTextColor(pal.text2); setTypeface(Typeface.DEFAULT)
            }
            fun filled(b: android.widget.Button?) = b?.apply {
                isAllCaps = false; textSize = 15f; minHeight = a.dp(48); setTypeface(typeface, Typeface.BOLD)
                background = rounded(if (destructive) pal.danger else pal.accent, a.dpF(10))
                setTextColor(if (destructive) pal.onDanger else pal.onAccent)
                setPadding(a.dp(20), a.dp(8), a.dp(20), a.dp(8))
            }
            // the filled button is the likely next step: the action by default, the other button when [okPrimary] is false
            quiet(d.getButton(AlertDialog.BUTTON_NEUTRAL))   // an extra action (e.g. Export details) is never the filled one
            if (okPrimary) { quiet(d.getButton(AlertDialog.BUTTON_NEGATIVE)); filled(d.getButton(AlertDialog.BUTTON_POSITIVE)) }
            else { filled(d.getButton(AlertDialog.BUTTON_NEGATIVE)); quiet(d.getButton(AlertDialog.BUTTON_POSITIVE)) }
        }
        d.show()
        return d
    }

    /** One line of a finished check: [ok] is pass or fail, [what] the check, [detail] the number or the reason. */
    class CheckRow(val ok: Boolean, val what: String, val detail: String, val label: String? = null, val tone: Tone? = null)

    /** How a check ended: the dialog's title, icon and colour (green, amber, red, grey). */
    enum class Outcome(val title: String, val icon: String) {
        PASSED("Mic check passed", "\u2713"), PROBLEMS("Mic check: problems found", "!"),
        STOPPED("Mic check stopped", "\u25A0"), FAILED("Mic check failed to run", "\u2715"),
    }

    /**
     * v0.3.5.4: the one ending of a check (mic level check): a dialog titled [title] that says at once what happened. Each
     * [rows] entry reads "Pass" or "Fail" in words and colour, [note] says what to do next, "Done" closes it and
     * [again] ("Run again") starts the check again. The filled button is the likely next step: Done when it passed or was stopped, Run again when problems were found or it failed to run. Never dismissed by a tap outside it.
     */
    fun resultDialog(outcome: Outcome, summary: String, rows: List<CheckRow>, note: String, again: () -> Unit): AlertDialog? {
        if (a.isFinishing || a.isDestroyed) return null
        val parts = ArrayList<View>()
        val (bg, fg) = when (outcome) {
            Outcome.PASSED -> pal.okBg to pal.okFg; Outcome.PROBLEMS -> pal.warnBg to pal.warnFg
            Outcome.FAILED -> pal.errBg to pal.errFg; Outcome.STOPPED -> pal.bg to pal.text2
        }
        parts += LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; tag = "outcome-banner"
            setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10)); background = rounded(bg, a.dpF(10), fg, a.dp(1))
            addView(TextView(a).apply { text = outcome.icon; textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(fg); setPadding(0, 0, a.dp(12), 0) })
            addView(TextView(a).apply { text = summary; textSize = 15f; setTextColor(fg) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        if (rows.isNotEmpty()) parts += LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding(0, a.dp(8), 0, 0); tag = "check-rows"
            rows.forEach { r ->
                addView(TextView(a).apply {
                    text = (r.label ?: if (r.ok) "Pass" else "Fail") + " · " + r.what; textSize = 15f; setTypeface(typeface, Typeface.BOLD)
                    setTextColor(when (r.tone) { Tone.OK -> pal.okFg; Tone.WARN -> pal.warnFg; Tone.ERROR -> pal.red; else -> if (r.ok) pal.okFg else if (r.label != null) pal.text2 else pal.errFg }); setPadding(0, a.dp(8), 0, 0)
                })
                addView(TextView(a).apply { text = Fmt.glue(r.detail); textSize = 14f; setTextColor(pal.text2) })
            }
        }
        if (note.isNotEmpty()) parts += textBlock(note, pal.text, top = 12)
        val d = dialog(outcome.title, listOf(ScrollView(a).apply { addView(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; parts.forEach { addView(it) } }) }), "Run again", destructive = false, onOk = again, cancel = "Done",
            okPrimary = outcome == Outcome.PROBLEMS || outcome == Outcome.FAILED)   // Done is the filled button unless the user has something to fix and re-check
        d.setCanceledOnTouchOutside(false)
        return d
    }

    /** Shown while a check runs, with a Stop button; the caller dismisses it and shows [resultDialog]. */
    fun runningDialog(title: String, msg: String, onStop: () -> Unit): AlertDialog? {
        if (a.isFinishing || a.isDestroyed) return null
        val v = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding(a.dp(24), a.dp(20), a.dp(24), a.dp(4))
            addView(TextView(a).apply { text = title; textSize = 20f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text); setPadding(0, 0, 0, a.dp(12)) })
            addView(android.widget.ProgressBar(a).apply { isIndeterminate = true })
            addView(textBlock(msg, pal.text2, top = 12))
        }
        val d = AlertDialog.Builder(a).setView(v).setCancelable(false).setNegativeButton("Stop") { _, _ -> onStop() }.create()
        d.window?.setBackgroundDrawable(rounded(pal.card, a.dpF(16), pal.stroke, a.dp(1)))
        d.setOnShowListener { d.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply { isAllCaps = false; textSize = 15f; minHeight = a.dp(48); setTextColor(pal.accent) } }
        d.show()
        return d
    }

    /** Copies [text] to the clipboard; false (with a toast) when Android refuses it, which a session export holding every curve can do (the clipboard is limited to about 1 MB). */
    fun copy(label: String, text: String): Boolean = try {
        (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text))
        toast("$label copied."); true
    } catch (e: Exception) {
        toast("$label is too large to copy."); false
    }

    fun shutdown() = worker.shutdownNow()
}
