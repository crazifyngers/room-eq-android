package app.roomeq.android.ui

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/*
 * Layout kit: the pieces of the four-screen session (Setup / Measure / Results / Curves) from the layout mockup
 * Every piece takes the app's [Pal], so light and dark come for free.
 *
 *   Shell     header (speaker, pill, one-line conditions) + the scrolling content + a pinned footer (primary buttons) + the bottom bar
 *   RowCard   a card of one-line rows (title, optional second line, value, chevron); also the tree rows of the Curves screen
 *   Chips     single-select chips (spots)        Tabs   text tabs (Response / Quality / ...)      SegButtons  three fit choices
 *   Sheet     a bottom sheet (title, text, content views, buttons); [Sheet.root] is what the screenshot tests draw
 *   Finding   a status dot with a bold line and a grey line under it
 */

/** One entry of the bottom bar: a short [badge] ("3", "!", "✓") in a tone says the status of that step. [enabled] false greys it and takes no tap (Results and EQ before the first spot). */
class BarItem(val key: String, val label: String, val icon: String, val badge: String? = null, val badgeTone: Tone = Tone.OK, val enabled: Boolean = true)

/** The whole screen of a session: header, content, footer, bottom bar. [content] is the [Ui] column the screens build into. */
class Shell(private val a: Activity, val ui: Ui) {
    val pal = ui.pal
    private val title = TextView(a).apply { textSize = 19f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val pill = TextView(a).apply {
        textSize = 11f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.accent)
        background = rounded(pal.selBg, a.dpF(10)); setPadding(a.dp(8), a.dp(2), a.dp(8), a.dp(2)); visibility = View.GONE
    }
    private val sub = TextView(a).apply { textSize = 12f; setTextColor(pal.text2); maxLines = 2; ellipsize = TextUtils.TruncateAt.END; visibility = View.GONE }
    /** ‹ back to the main screen (hidden until [onBack] is set). */
    private val backButton = TextView(a).apply {
        text = "\u2039"; tag = "header-back"; contentDescription = "Back to the main screen"; textSize = 26f; setTextColor(pal.text); gravity = Gravity.CENTER
        minWidth = a.dp(48); minHeight = a.dp(48); isClickable = true; visibility = View.GONE
        foreground = RippleDrawable(ColorStateList.valueOf(pal.ripple), null, ColorDrawable(Color.WHITE))
    }
    /** The session's ⋯ menu (hidden until [onMenu] is set). */
    private val menuButton = TextView(a).apply {
        text = "\u22EF"; tag = "header-menu"; contentDescription = "More"; textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text2); gravity = Gravity.CENTER
        minWidth = a.dp(48); minHeight = a.dp(48); isClickable = true; visibility = View.GONE
        foreground = RippleDrawable(ColorStateList.valueOf(pal.ripple), null, ColorDrawable(Color.WHITE))
    }
    /** The top-right gear of the speakers list: it opens Settings (hidden until [onSettings] is set). */
    private val settingsButton = TextView(a).apply {
        text = "\u2699"; tag = "header-settings"; contentDescription = "Settings"; textSize = 22f; setTextColor(pal.text2); gravity = Gravity.CENTER
        minWidth = a.dp(48); minHeight = a.dp(48); isClickable = true; visibility = View.GONE
        foreground = RippleDrawable(ColorStateList.valueOf(pal.ripple), null, ColorDrawable(Color.WHITE))
    }
    private val header = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; setPadding(a.dp(16), a.dp(4), a.dp(8), a.dp(10)); setBackgroundColor(pal.bg)
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(backButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = -a.dp(12) })
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(pill)
            addView(menuButton)
            addView(settingsButton)
        })
        addView(sub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(2); marginEnd = a.dp(8) })
    }
    /** Pinned under the content: the primary button(s) of the screen (empty = hidden). */
    val footer = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(8)); setBackgroundColor(pal.bg); visibility = View.GONE }
    private val bar = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(pal.card) }
    /** Whole window content: header, divider, Ui root (banner + scrolling column), footer, divider, bar. */
    val root = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; setBackgroundColor(pal.bg)
        addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(View(a).apply { setBackgroundColor(pal.stroke) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(1)))
        addView(ui.root, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(View(a).apply { setBackgroundColor(pal.stroke) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(1)))
        addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private var items: List<BarItem> = emptyList()
    private var selected = ""
    private var onSelect: (String) -> Unit = {}
    private val buttons = LinkedHashMap<String, View>()

    /** Puts the screen up, clear of the status bar, cut-out, navigation bar and keyboard. */
    fun show() { Insets.pad(root); a.setContentView(root) }

    /** Shows the ‹ back arrow (null hides it). */
    fun onBack(f: (() -> Unit)?) { backButton.visibility = if (f == null) View.GONE else View.VISIBLE; backButton.setOnClickListener { f?.invoke() } }

    /** What a screen reader says for the ‹ button: it goes to the main screen, or one step back inside a session (Back to all curves). */
    fun backDescription(text: String) { backButton.contentDescription = text }

    /** Shows the ⋯ menu button (null hides it). */
    fun onMenu(f: (() -> Unit)?) { menuButton.visibility = if (f == null) View.GONE else View.VISIBLE; menuButton.setOnClickListener { f?.invoke() } }

    /** Shows the top-right gear that opens Settings (null hides it). */
    fun onSettings(f: (() -> Unit)?) { settingsButton.visibility = if (f == null) View.GONE else View.VISIBLE; settingsButton.setOnClickListener { f?.invoke() } }

    fun header(speaker: String, pillText: String?, line: String?) {
        title.text = speaker
        pill.text = pillText ?: ""; pill.visibility = if (pillText.isNullOrEmpty()) View.GONE else View.VISIBLE
        sub.text = line ?: ""; sub.visibility = if (line.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** Draws the bar; [select] is the key of the screen shown. */
    fun bar(list: List<BarItem>, select: String, onSelect: (String) -> Unit) {
        items = list; selected = select; this.onSelect = onSelect
        bar.removeAllViews(); buttons.clear()
        // The main screen has no bar (it only appears inside a session)
        bar.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        (root.getChildAt(root.indexOfChild(bar) - 1))?.visibility = bar.visibility
        list.forEach { item ->
            val on = item.key == select
            val v = FrameLayout(a).apply {
                isClickable = item.enabled; isEnabled = item.enabled; contentDescription = item.label + if (item.enabled) "" else " (after the first spot)"; tag = "bar-${item.key}"
                if (item.enabled) {
                    foreground = RippleDrawable(ColorStateList.valueOf(pal.ripple), null, ColorDrawable(Color.WHITE))
                    setOnClickListener { this@Shell.onSelect(item.key) }
                } else alpha = 0.45f
                addView(View(a).apply { setBackgroundColor(if (on) pal.accent else Color.TRANSPARENT) },
                    FrameLayout.LayoutParams(a.dp(40), a.dp(3), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
                addView(LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, a.dp(8), 0, a.dp(8))
                    addView(TextView(a).apply { text = item.icon; textSize = 18f; gravity = Gravity.CENTER; setTextColor(if (on) pal.accent else pal.text2) })
                    addView(TextView(a).apply {
                        text = item.label; textSize = 12f; gravity = Gravity.CENTER; setTextColor(if (on) pal.accent else pal.text2)
                        if (on) setTypeface(typeface, Typeface.BOLD)
                    })
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                if (item.badge != null) {
                    val (bg, fg) = badgeColors(item.badgeTone)
                    addView(TextView(a).apply {
                        text = item.badge; textSize = 10f; setTypeface(typeface, Typeface.BOLD); setTextColor(fg); gravity = Gravity.CENTER
                        background = rounded(bg, a.dpF(8)); minWidth = a.dp(16); minHeight = a.dp(16); setPadding(a.dp(4), 0, a.dp(4), 0); tag = "badge-${item.key}"
                    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = a.dp(4); marginStart = a.dp(26) })
                }
            }
            buttons[item.key] = v
            bar.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    /** The bar button of [key] (tests tap it). */
    fun barButton(key: String): View? = buttons[key]

    /** Replaces the pinned footer with [views] (none: hidden). */
    fun footer(vararg views: View) {
        footer.removeAllViews()
        views.forEachIndexed { i, v -> footer.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) topMargin = a.dp(8) }) }
        footer.visibility = if (views.isEmpty()) View.GONE else View.VISIBLE
    }

    /** A footer button: filled when [primary], outlined otherwise. */
    fun footerButton(text: String, primary: Boolean = true, onClick: () -> Unit): Button =
        Button(a).apply { this.text = text; Buttons.style(this, pal, primary); setOnClickListener { onClick() } }

    private fun badgeColors(t: Tone): Pair<Int, Int> = when (t) {
        Tone.OK -> pal.okLine to (if (pal.dark) Color.BLACK else Color.WHITE)
        Tone.WARN -> pal.warnLine to Color.BLACK
        Tone.ERROR -> pal.danger to pal.onDanger
        else -> pal.text2 to pal.card
    }
}

/** A card of one-line rows. [row] adds one; a tap runs [onClick]. [indent] > 0 draws a tree branch ("└"). */
class RowCard(private val a: Activity, private val pal: Pal) : LinearLayout(a) {
    init { orientation = VERTICAL; background = rounded(pal.card, a.dpF(12), pal.stroke, a.dp(1)); clipChildren = true }

    class Trailing(val text: String, val tone: Tone = Tone.NEUTRAL, val pill: Boolean = false)

    /**
     * [title] bold, [sub] grey under it, [value] grey on the right (e.g. "85 %"), [pill] a small accent tag ("On speaker"),
     * [chevron] the › at the end. [titleColor] colours the title (the "+ Add a curve" action row).
     */
    fun row(
        title: String, sub: String? = null, value: String? = null, pill: String? = null, chevron: Boolean = true, indent: Int = 0,
        valueTone: Tone = Tone.NEUTRAL, titleColor: Int? = null, tag: String? = null,
        /** A trailing ⋯ button (48 dp) with its own action, e.g. a session's Delete menu. */
        more: (() -> Unit)? = null,
        /** Press and hold (e.g. the same menu as [more]). */
        onLongClick: (() -> Unit)? = null,
        /** False draws the row greyed (nothing to do), with no tap. */
        enabled: Boolean = true,
        onClick: (() -> Unit)? = null,
    ): View {
        val r = LinearLayout(a).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(48)
            setPadding(a.dp(14 + indent * 22), a.dp(8), a.dp(14), a.dp(8))
            if (this@RowCard.childCount > 0) { /* divider is drawn by the previous row's bottom line */ }
            if (tag != null) this.tag = tag
            if (onClick != null && enabled) {
                isClickable = true
                foreground = RippleDrawable(ColorStateList.valueOf(pal.ripple), null, ColorDrawable(Color.WHITE))
                setOnClickListener { onClick() }
            }
            if (onLongClick != null) setOnLongClickListener { onLongClick(); true }
            if (!enabled) alpha = 0.55f
        }
        if (childCount > 0) addView(View(a).apply { setBackgroundColor(pal.stroke) }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(1)))
        r.addView(LinearLayout(a).apply {
            orientation = VERTICAL
            addView(TextView(a).apply {
                text = (if (indent > 0) "└ " else "") + title; textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(titleColor ?: pal.text)
            })
            if (!sub.isNullOrEmpty()) addView(TextView(a).apply { text = sub; textSize = 12f; setTextColor(pal.text2) })
        }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (value != null) r.addView(TextView(a).apply {
            text = value; textSize = 13f; gravity = Gravity.END
            setTextColor(when (valueTone) { Tone.OK -> pal.okFg; Tone.WARN -> pal.warnFg; Tone.ERROR -> pal.red; else -> pal.text2 })
            if (valueTone != Tone.NEUTRAL) setTypeface(typeface, Typeface.BOLD)
            setPadding(a.dp(8), 0, 0, 0); maxWidth = (a.resources.displayMetrics.widthPixels * 0.58).toInt()   // a long value wraps; the title keeps its room
        })
        if (pill != null) r.addView(TextView(a).apply {
            text = pill; textSize = 11f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.accent)
            background = rounded(pal.selBg, a.dpF(10)); setPadding(a.dp(8), a.dp(2), a.dp(8), a.dp(2))
        }, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = a.dp(8) })
        if (more != null) r.addView(TextView(a).apply {
            text = "\u22EF"; textSize = 20f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text2); gravity = Gravity.CENTER
            contentDescription = "More"; this.tag = tag?.let { "$it-more" }; minWidth = a.dp(48); minHeight = a.dp(48); isClickable = true
            foreground = RippleDrawable(ColorStateList.valueOf(pal.ripple), null, ColorDrawable(Color.WHITE))
            setOnClickListener { more() }
        }, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = a.dp(4) })
        if (chevron && onClick != null && enabled) r.addView(TextView(a).apply { text = "›"; textSize = 20f; setTextColor(pal.text2); setPadding(a.dp(8), 0, 0, 0) })
        addView(r, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return r
    }

    /** A setting with − value + buttons (48 dp each); [minus] / [plus] null = that end is reached (greyed). */
    fun stepper(title: String, sub: String?, value: String, tag: String, minus: (() -> Unit)?, plus: (() -> Unit)?): View {
        val r = LinearLayout(a).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(56); setPadding(a.dp(14), a.dp(6), a.dp(8), a.dp(6)); this.tag = tag }
        r.addView(LinearLayout(a).apply {
            orientation = VERTICAL
            addView(TextView(a).apply { text = title; textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) })
            if (!sub.isNullOrEmpty()) addView(TextView(a).apply { text = sub; textSize = 12f; setTextColor(pal.text2) })
        }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun btn(t: String, k: String, f: (() -> Unit)?) = TextView(a).apply {
            text = t; this.tag = "$tag-$k"; textSize = 20f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (f != null) pal.accent else pal.text2); contentDescription = if (k == "minus") "Less" else "More"
            background = rounded(if (f != null) pal.card else pal.disabledBg, a.dpF(10), if (f != null) pal.accent else pal.disabledFg, if (f != null) a.dp(1) else a.dp(1.5))
            isClickable = f != null; isEnabled = f != null; setOnClickListener { f?.invoke() }
        }
        r.addView(btn("\u2212", "minus", minus), LayoutParams(a.dp(48), a.dp(48)))
        r.addView(TextView(a).apply { text = value; this.tag = "$tag-value"; textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text); gravity = Gravity.CENTER; minWidth = a.dp(64) },
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        r.addView(btn("+", "plus", plus), LayoutParams(a.dp(48), a.dp(48)))
        return custom(r)
    }

    /** An on/off setting; tapping the row flips it. */
    fun toggle(title: String, sub: String?, on: Boolean, tag: String, enabled: Boolean = true, onToggle: (Boolean) -> Unit): View {
        val sw = android.widget.Switch(a).apply {
            isChecked = on; isClickable = false; isFocusable = false; this.tag = "$tag-switch"; this.isEnabled = enabled
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(pal.accent, pal.text2))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(pal.selBg, pal.stroke))
        }
        val r = LinearLayout(a).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(56); setPadding(a.dp(14), a.dp(6), a.dp(14), a.dp(6)); this.tag = tag
            if (enabled) { isClickable = true; foreground = RippleDrawable(ColorStateList.valueOf(pal.ripple), null, ColorDrawable(Color.WHITE)); setOnClickListener { onToggle(!on) } } else alpha = 0.55f
        }
        r.addView(LinearLayout(a).apply {
            orientation = VERTICAL
            addView(TextView(a).apply { text = title; textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) })
            if (!sub.isNullOrEmpty()) addView(TextView(a).apply { text = sub; textSize = 12f; setTextColor(pal.text2) })
        }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(sw)
        return custom(r)
    }

    /** A custom view as a row (e.g. a table). */
    fun custom(v: View): View {
        if (childCount > 0) addView(View(a).apply { setBackgroundColor(pal.stroke) }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(1)))
        addView(v, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return v
    }

    /**
     * A finding: a status dot ([tone]: WARN = amber, OK = green, INFO = grey), a bold [title] and a grey [detail] under it.
     * With [onClick] the row looks tappable like [row]: a ripple, a trailing "›" and at least 48 dp of height. Without it the row is plain.
     */
    fun finding(tone: Tone, title: String, detail: String?, tag: String? = null, onClick: (() -> Unit)? = null): View {
        val dot = when (tone) { Tone.WARN -> pal.warnLine; Tone.OK -> pal.okLine; Tone.ERROR -> pal.red; else -> pal.text2 }
        val tappable = onClick != null
        val r = LinearLayout(a).apply {
            orientation = HORIZONTAL; setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10)); if (tag != null) this.tag = tag
            if (onClick != null) {
                isClickable = true; minimumHeight = a.dp(48)
                if (detail.isNullOrEmpty()) gravity = Gravity.CENTER_VERTICAL   // one line: centered in its 48 dp; with a detail line the dot stays on the title
                foreground = RippleDrawable(ColorStateList.valueOf(pal.ripple), null, ColorDrawable(Color.WHITE))
                setOnClickListener { onClick() }
            }
        }
        r.addView(View(a).apply { background = rounded(dot, a.dpF(5)) }, LayoutParams(a.dp(9), a.dp(9)).apply { topMargin = if (tappable && detail.isNullOrEmpty()) 0 else a.dp(5); marginEnd = a.dp(10) })
        r.addView(LinearLayout(a).apply {
            orientation = VERTICAL
            addView(TextView(a).apply { text = title; textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) })
            if (!detail.isNullOrEmpty()) addView(TextView(a).apply { text = detail; textSize = 12f; setTextColor(pal.text2) })
        }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (tappable) r.addView(TextView(a).apply { text = "›"; textSize = 20f; setTextColor(pal.text2); setPadding(a.dp(8), 0, 0, 0); this.tag = tag?.let { "$it-chevron" } },
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_VERTICAL })
        return custom(r)
    }
}

/** The colour dot ahead of a chip's label: the colour its series has on the chart below (16 dp across; the label stays, the colour is never the only cue). */
class ChipSwatch(val swatchColor: Int, sizePx: Int, ringColor: Int, ringPx: Int) : android.graphics.drawable.GradientDrawable() {
    init { shape = OVAL; setColor(swatchColor); setStroke(ringPx, ringColor); setSize(sizePx, sizePx); setBounds(0, 0, sizePx, sizePx) }
}

/**
 * Single-select chips ("All spots", "Spot 1" ...), one line that scrolls sideways if it must.
 * [swatches] (same length as the labels, null = none for that chip) puts a colour dot ahead of a label; pass it only when the chart below is coloured by what the chips pick.
 */
class Chips(private val a: Activity, private val pal: Pal) : HorizontalScrollView(a) {
    private val line = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
    init { isHorizontalScrollBarEnabled = false; addView(line) }

    companion object { const val SWATCH_DP = 16 }

    fun set(labels: List<String>, selected: Int, prefix: String = "chip", swatches: List<Int?>? = null, onSelect: (Int) -> Unit) {
        line.removeAllViews()
        labels.forEachIndexed { i, l ->
            val on = i == selected
            line.addView(TextView(a).apply {
                text = l; textSize = 14f; tag = "$prefix-$i"; gravity = Gravity.CENTER; minHeight = a.dp(48)
                setTextColor(if (on) pal.accent else pal.text2); if (on) setTypeface(typeface, Typeface.BOLD)
                background = rounded(if (on) pal.selBg else Color.TRANSPARENT, a.dpF(18), if (on) pal.selBg else pal.stroke, a.dp(1))
                setPadding(a.dp(12), a.dp(6), a.dp(12), a.dp(6)); isClickable = true; setOnClickListener { onSelect(i) }
                swatches?.getOrNull(i)?.let { c ->
                    setCompoundDrawablesRelative(ChipSwatch(c, a.dp(SWATCH_DP), pal.text2, a.dp(1)), null, null, null)
                    compoundDrawablePadding = a.dp(8)
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = a.dp(6) })
        }
    }
}

/** Text tabs with an underline under the selected one. */
class Tabs(private val a: Activity, private val pal: Pal) : LinearLayout(a) {
    init { orientation = VERTICAL }

    fun set(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        removeAllViews()
        val line = LinearLayout(a).apply { orientation = HORIZONTAL }
        labels.forEachIndexed { i, l ->
            val on = i == selected
            line.addView(TextView(a).apply {
                text = l; textSize = 13f; tag = "tab-$i"; gravity = Gravity.CENTER; minHeight = a.dp(44)
                setTextColor(if (on) pal.accent else pal.text2); if (on) setTypeface(typeface, Typeface.BOLD)
                isClickable = true; setOnClickListener { onSelect(i) }
            }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        addView(line, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val under = LinearLayout(a).apply { orientation = HORIZONTAL; setBackgroundColor(pal.stroke) }
        labels.forEachIndexed { i, _ -> under.addView(View(a).apply { setBackgroundColor(if (i == selected) pal.accent else Color.TRANSPARENT) }, LayoutParams(0, a.dp(2), 1f)) }
        addView(under, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.dp(2)))
    }
}

/** Three (or any few) side-by-side choice buttons, each a bold line and a grey line ("Most accurate" / "10 filters · 1.76 dB"). */
class SegButtons(private val a: Activity, private val pal: Pal) : LinearLayout(a) {
    init { orientation = HORIZONTAL }

    fun set(items: List<Pair<String, String>>, selected: Int, onSelect: (Int) -> Unit) {
        removeAllViews()
        items.forEachIndexed { i, (t, s) ->
            val on = i == selected
            addView(LinearLayout(a).apply {
                orientation = VERTICAL; gravity = Gravity.CENTER; tag = "seg-$i"; minimumHeight = a.dp(52)
                background = rounded(if (on) pal.selBg else pal.card, a.dpF(10), if (on) pal.accent else pal.stroke, a.dp(if (on) 2 else 1))
                setPadding(a.dp(4), a.dp(7), a.dp(4), a.dp(7)); isClickable = true; setOnClickListener { onSelect(i) }
                addView(TextView(a).apply { text = t; textSize = 13f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD); setTextColor(if (on) pal.accent else pal.text) })
                addView(TextView(a).apply { text = s; textSize = 11f; gravity = Gravity.CENTER; setTextColor(pal.text2) })
            }, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (i > 0) marginStart = a.dp(6) })
        }
    }
}

/**
 * A bottom sheet: a grab handle, [title], an optional [text], then whatever you add to [body]; buttons through [primary] / [secondary].
 * [root] is the sheet's whole view (the screenshot tests draw it without a dialog); [show] puts it at the bottom of the window.
 */
class Sheet(private val a: Activity, private val pal: Pal) {
    // A little room on the right so right-aligned values never sit under the scroll bar
    val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, a.dp(6), 0) }
    private val scroll = ScrollView(a).apply { addView(body); isFillViewport = false }
    private val buttons = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val titleView = TextView(a).apply { textSize = 17f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text) }
    private val textView = TextView(a).apply { textSize = 13f; setTextColor(pal.text2); visibility = View.GONE; setPadding(0, a.dp(4), 0, 0) }
    val root = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; tag = "sheet"
        background = rounded(pal.card, a.dpF(18)).also { it.cornerRadii = floatArrayOf(a.dpF(18), a.dpF(18), a.dpF(18), a.dpF(18), 0f, 0f, 0f, 0f) }
        setPadding(a.dp(16), a.dp(10), a.dp(16), a.dp(16))
        addView(View(a).apply { background = rounded(pal.stroke, a.dpF(2)) }, LinearLayout.LayoutParams(a.dp(36), a.dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = a.dp(10) })
        addView(titleView)
        addView(textView)
        addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = a.dp(6) })
        addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(10) })
    }
    private var dialog: Dialog? = null
    val isShowing: Boolean get() = dialog?.isShowing == true

    fun title(t: String): Sheet { titleView.text = t; return this }
    fun text(t: String?): Sheet { textView.text = t ?: ""; textView.visibility = if (t.isNullOrEmpty()) View.GONE else View.VISIBLE; return this }
    fun <T : View> add(v: T, top: Int = 8): T { body.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (body.childCount > 0) topMargin = a.dp(top) }); return v }

    /** A radio row: filled dot when [on]; tapping runs [onClick]. [sub] is a grey second line. */
    fun option(title: String, sub: String? = null, on: Boolean, tag: String? = null, onClick: () -> Unit): View = add(LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(48); setPadding(a.dp(2), a.dp(6), a.dp(2), a.dp(6))
        if (tag != null) this.tag = tag
        addView(View(a).apply {
            background = rounded(if (on) pal.accent else Color.TRANSPARENT, a.dpF(10), if (on) pal.accent else pal.text2, a.dp(2))
        }, LinearLayout.LayoutParams(a.dp(20), a.dp(20)).apply { marginEnd = a.dp(12) })
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(a).apply { text = title; textSize = 14f; setTextColor(pal.text); if (on) setTypeface(typeface, Typeface.BOLD) })
            if (!sub.isNullOrEmpty()) addView(TextView(a).apply { text = sub; textSize = 12f; setTextColor(pal.text2) })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        isClickable = true; setOnClickListener { onClick() }
    }, top = 0)

    /** A label above [v]'s input row (e.g. "Max filters"). */
    fun note(t: String, top: Int = 8): TextView = add(TextView(a).apply { text = t; textSize = 13f; setTextColor(pal.text2) }, top = top)

    fun primary(text: String, enabled: Boolean = true, onClick: () -> Unit): Button = button(text, true, enabled, onClick)
    fun secondary(text: String, onClick: () -> Unit = { dismiss() }): Button = button(text, false, true, onClick)
    fun danger(text: String, onClick: () -> Unit): Button = Button(a).also { Buttons.danger(it, pal); it.text = text; it.setOnClickListener { onClick() }; addButton(it) }
    private fun button(text: String, primary: Boolean, enabled: Boolean, onClick: () -> Unit): Button =
        Button(a).also { it.text = text; Buttons.style(it, pal, primary); it.isEnabled = enabled; it.setOnClickListener { onClick() }; addButton(it) }
    private fun addButton(b: Button) { buttons.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (buttons.childCount > 0) topMargin = a.dp(8) }) }

    fun show(): Sheet {
        if (a.isFinishing || a.isDestroyed) return this
        dismiss()
        val d = Dialog(a, android.R.style.Theme_DeviceDefault_NoActionBar)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM); setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); setDimAmount(0.45f)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        d.setCanceledOnTouchOutside(true)
        d.setOnDismissListener { onDismiss?.invoke(); dialog = null }
        dialog = d; d.show()
        return this
    }

    var onDismiss: (() -> Unit)? = null
    fun dismiss() { dialog?.dismiss(); dialog = null }
}
