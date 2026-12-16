package app.roomeq.android.ui.kit

import android.app.Activity
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.roomeq.android.ui.Insets
import app.roomeq.android.ui.dp

/** [v] (a button) at its own width inside a full-width column: a sheet body and the screen's column stretch their children. */
fun ownWidth(v: View): LinearLayout = LinearLayout(v.context).apply { orientation = LinearLayout.HORIZONTAL; addView(v) }

/**
 * A whole screen outside a session (the speakers list, a speaker's page, Settings, Listen and compare, the mic check): the top app bar of
 * the mockup (a 44 dp back arrow, the title in 19 sp, or 26 sp when [big], a muted line under it, then up to two icon actions), a
 * scrolling column with 16 dp sides, and an optional [BottomActionBar] pinned under it. Everything sits in [root], a FrameLayout that also
 * hosts the screen's sheets ([BottomSheetView.showIn]) and snackbars, so a screenshot of [root] shows an open sheet too.
 */
class AppScreen(private val a: Activity, big: Boolean = false) {
    val s: Tokens.Scheme = Tokens.of(a)
    /** The window content: the column, plus any sheet or snackbar shown over it. */
    val root = FrameLayout(a).apply { setBackgroundColor(s.bg) }
    private val back: FrameLayout = iconButton(Icon.BACK, "Back", "header-back").apply { visibility = View.GONE }
    private val titleView: TextView = Kit.text(a, "", if (big) Tokens.Type.INSTRUCTION else Tokens.Type.TITLE, s.ink, medium = true).apply {
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END; tag = "header-title"
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }
    private val subView: TextView = Kit.text(a, "", Tokens.Type.CAPTION, s.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; visibility = View.GONE; tag = "header-sub" }
    private val actions = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    val appBar: LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(60)
        setPadding(a.dp(6), a.dp(6), a.dp(6), a.dp(6))
        addView(back, LinearLayout.LayoutParams(a.dp(Tokens.Size.TOUCH), a.dp(Tokens.Size.TOUCH)))
        val texts = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.dp(6), 0, 0, 0); addView(titleView); addView(subView) }
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(actions)
    }
    /** What scrolls: add the screen's groups here ([add], [label]). */
    val content = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(a.dp(16), 0, a.dp(16), a.dp(16)) }
    val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; isFillViewport = true; addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
    private val barSlot = FrameLayout(a)
    private val column = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        addView(appBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(barSlot, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    /** The bottom bar shown now (null: none). */
    var bar: BottomActionBar? = null; private set

    init { root.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }

    /** Puts the screen up, clear of the status bar, cut-out, navigation bar and keyboard (a sheet shown over it is too). */
    fun show() { Insets.pad(root); a.setContentView(root) }

    /** The title and the muted line under it (null hides it). */
    fun title(t: CharSequence, sub: CharSequence? = null) {
        titleView.text = t
        subView.text = sub ?: ""; subView.visibility = if (sub.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** Shows the back arrow, read out as [description] (\"Back to the speakers\"); null [f] hides it. */
    fun onBack(description: String, f: (() -> Unit)?) {
        back.visibility = if (f == null) View.GONE else View.VISIBLE
        back.contentDescription = description
        back.setOnClickListener { f?.invoke() }
    }

    /** Adds an icon action at the top right (the gear, ⋯), [description] read out, tagged [tag]. */
    fun action(icon: Icon, description: String, tag: String, f: () -> Unit): View =
        iconButton(icon, description, tag).also { b -> b.setOnClickListener { f() }; actions.addView(b, LinearLayout.LayoutParams(a.dp(Tokens.Size.TOUCH), a.dp(Tokens.Size.TOUCH))) }

    /** Pins [b] under the scrolling column (null: no bar). */
    fun setBar(b: BottomActionBar?) {
        barSlot.removeAllViews(); bar = b
        if (b != null) barSlot.addView(b, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        barSlot.visibility = if (b == null) View.GONE else View.VISIBLE
    }

    /** Empties the column for a fresh render (the bar and the app bar stay). */
    fun clear() { content.removeAllViews() }

    /** Adds [v] to the column, [topDp] under what is there; the first child sits right under the app bar (its [topDp] is not used). */
    fun <T : View> add(v: T, topDp: Int = 0): T {
        content.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (content.childCount > 0) topMargin = a.dp(topDp) })
        return v
    }

    /** The small uppercase label above a group (\"Sessions\", \"Tools\"). */
    fun label(text: String): SectionLabel = add(SectionLabel(a, text))

    /** A muted line (12 sp) in the column, 4 dp in from the sides as the mockup's captions. */
    fun caption(text: CharSequence, topDp: Int = 12, tag: String? = null): TextView =
        add(Kit.text(a, text, Tokens.Type.CAPTION, s.muted).apply { setPadding(a.dp(4), 0, a.dp(4), 0); this.tag = tag }, topDp)

    /** A 44 dp round icon button inside a 48 dp touch area. */
    private fun iconButton(icon: Icon, description: String, tag: String): FrameLayout = FrameLayout(a).apply {
        contentDescription = description; this.tag = tag; isClickable = true; isFocusable = true
        background = Kit.ripple(null, Kit.inset(Kit.oval(android.graphics.Color.WHITE), a.dp(2), a.dp(2)))
        addView(Kit.icon(a, icon, s.ink), FrameLayout.LayoutParams(a.dp(Tokens.Size.ICON), a.dp(Tokens.Size.ICON), Gravity.CENTER))
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info); info.className = android.widget.Button::class.java.name
            }
        }
    }
}
