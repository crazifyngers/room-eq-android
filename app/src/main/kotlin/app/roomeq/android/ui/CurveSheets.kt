package app.roomeq.android.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.core.fit.ApoExport
import app.roomeq.android.core.fit.Band
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.ApplyChange
import app.roomeq.android.engine.FitChoices
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.appliedEventOf
import app.roomeq.android.engine.appliedNodeId
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curve
import app.roomeq.android.engine.curveOf
import app.roomeq.android.engine.currentEqOf
import app.roomeq.android.engine.displayName
import app.roomeq.android.engine.eqOf
import app.roomeq.android.engine.isNewestPass
import app.roomeq.android.engine.pass
import app.roomeq.android.engine.passesOf
import app.roomeq.android.engine.rootIsLegacyRefine
import app.roomeq.android.ma.DspEditor
import app.roomeq.android.ui.kit.AttentionCard
import app.roomeq.android.ui.kit.ChartKit
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.Icon
import app.roomeq.android.ui.kit.Kit
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.KitCard
import app.roomeq.android.ui.kit.MeasuredWithStrip
import app.roomeq.android.ui.kit.OkLine
import app.roomeq.android.ui.kit.OptionCard
import app.roomeq.android.ui.kit.RowList
import app.roomeq.android.ui.kit.SectionLabel
import app.roomeq.android.ui.kit.SeriesSwatch
import app.roomeq.android.ui.kit.Stepper
import app.roomeq.android.ui.kit.Tokens
import app.roomeq.android.ui.kit.Trailing
import app.roomeq.android.ui.kit.ValueRow

/*
 * The sheets of the EQ tab and the Curve screen (redesign 2026-12): kit bottom sheets, each returned unshown (the screenshot tests draw it;
 * the screen shows it with [CurvesScreen.present]). The curve's ⋯ menu stays the session's shared menu sheet ([menuSheet]), because the
 * session's own items (export, details, delete session) are listed in it too. Deleting asks first with a role dialog.
 */

/** "Add a curve": the built-in targets, curves imported before, "Import a curve file…"; filled "Add curve" (it is NOT fitted until Fit is tapped). */
internal fun CurvesScreen.addCurveSheet(selected: String? = null): BottomSheetView {
    val sheet = BottomSheetView(a, "Add a curve", "A new curve is fitted to the same sweeps. Nothing is fitted until you tap Fit this curve.").apply { tag = "sheet-add-curve" }
    val importedHere = LinkedHashMap<String, String>()
    session.curves.forEach { c -> c.settings.targetImportText?.let { importedHere[c.settings.target.name] = it } }
    importedHere.putAll(imported)
    var pick: String? = selected
    val cards = LinkedHashMap<String, OptionCard>()
    lateinit var go: KitButton
    fun pickIt(n: String) { pick = n; cards.forEach { (k, v) -> v.setPicked(k == n) }; go.isEnabled = true }
    sheet.add(SectionLabel(a, "Built-in targets"))
    BuiltInTargets.NAMES.forEachIndexed { i, n ->
        cards[n] = sheet.add(OptionCard(a, n, null, pick == n) { pickIt(n) }.apply { tag = "opt-$n" }, topDp = if (i == 0) 0 else 8)
    }
    if (importedHere.isNotEmpty()) {
        sheet.add(SectionLabel(a, "Your imported curves"))
        importedHere.keys.forEachIndexed { i, n ->
            cards[n] = sheet.add(OptionCard(a, n, "Imported curve", pick == n) { pickIt(n) }.apply { tag = "opt-$n" }, topDp = if (i == 0) 0 else 8)
        }
    }
    sheet.add(View(a), topDp = 8)
    sheet.row(ValueRow(a, "Import a curve file…", "Frequency and dB per line, as REW writes them", icon = Icon.FILE, trailing = Trailing.Chevron, inSheet = true) {
        sheet.dismiss(); act.pickCurveFile()
    }.apply { tag = "opt-import" })
    sheet.bar.button("Cancel", KitButton.Kind.TEXT) { sheet.dismiss() }.tag = "cancel"
    go = sheet.bar.button("Add curve", KitButton.Kind.FILLED, fill = true) {
        val p = pick ?: return@button
        sheet.dismiss(); act.addCurve(p, importedHere[p])
    }.apply { tag = "add-curve-confirm"; isEnabled = pick != null }
    return sheet
}

/** "Compare curves": the latest fit of each curve on one chart (how far its prediction is from its own target), then one row of numbers per curve. */
internal fun CurvesScreen.compareSheet(): BottomSheetView {
    val sheet = BottomSheetView(a, "Compare curves", "Each curve's latest fit: how far the predicted response is from its own target.").apply { tag = "sheet-compare" }
    val k = Tokens.of(a)
    class Row(val label: String, val id: String, val curveId: String)
    val rows = session.curves.mapNotNull { c ->
        val passes = session.passesOf(c.id)
        val lastPass = passes.lastOrNull { shownStored(it.id) != null }
        when {
            lastPass != null -> Row("${curveName(c)} · refine pass ${passes.indexOf(lastPass) + 1}", lastPass.id, c.id)
            shownStored(c.id) != null -> Row(curveName(c), c.id, c.id)
            else -> null
        }
    }
    val series = rows.mapNotNull { r ->
        val o = outcomeOf(r.id)?.second ?: return@mapNotNull null
        CurveView.Series(r.label, o.freqHz, DoubleArray(o.freqHz.size) { i -> o.predictedDb[i] - o.targetDb[i] }, curveColor(r.curveId), 2.5f)
    }
    if (series.isNotEmpty()) {
        val g = CurveView(a)
        ChartKit.style(g, "From target (dB)")
        g.tag = "compare-chart"; g.series = series
        outcomeOf(rows.first().id)?.second?.let { o -> if (o.fitLowHz.isFinite() && o.fitHighHz.isFinite()) g.fitRange = o.fitLowHz to o.fitHighHz }
        sheet.add(g, topDp = 4)
    }
    val list = RowList(a).apply { tag = "compare-table" }
    if (rows.isEmpty()) list.put(Kit.text(a, "No fitted curves yet.", Tokens.Type.BODY, k.muted))
    rows.forEach { r ->
        val f = shownStored(r.id)!!
        val n = f.bands.size + (f.right?.bands?.size ?: 0)
        val row = ValueRow(a, r.label, "${Fmt.count(n, "filter")} · RMS error ${db2(f.residualRmsDb)} · largest peak ${Fmt.withUnit(Fmt.plainDb(f.residualMaxDb), "dB")}", inSheet = true)
        val sw = SeriesSwatch(curveColor(r.curveId), false, a.dp(14), a.dp(3)).also { it.setBounds(0, 0, it.intrinsicWidth, it.intrinsicHeight) }
        row.labelView.setCompoundDrawablesRelative(sw, null, null, null); row.labelView.compoundDrawablePadding = a.dp(8)
        row.tag = "compare-row-${r.curveId}"
        list.row(row)
    }
    sheet.add(list, topDp = 8)
    sheet.bar.row.addView(View(a), LinearLayout.LayoutParams(0, 0, 1f))   // 0 dp tall: bar.add() and bar.spacer() measure a bare View as WRAP_CONTENT, which takes the sheet's free height
    sheet.bar.button("Close", KitButton.Kind.TEXT) { sheet.dismiss() }.tag = "close"
    return sheet
}

/**
 * "Refine this curve", settings first: max new filters (0 to 5), which spots are measured again, the session's conditions as facts, what
 * happens on Start (the EQ is put on the speaker first unless it is already there), the condition check's answer (with Restore buttons);
 * filled "Start refine". Nothing is applied or measured before that tap.
 */
internal fun CurvesScreen.refineSheet(curveId: String): BottomSheetView {
    val name = session.curve(curveId)?.let { curveName(it) } ?: curveId
    val sheet = BottomSheetView(a, "Refine this curve", "$name. Nothing starts until you tap Start refine.").apply { tag = "sheet-refine" }
    val eq = session.currentEqOf(curveId)
    val has = eq?.bandCount ?: 0
    var n = (session.curve(curveId)?.settings?.refineMaxNewFilters ?: 0).coerceIn(0, 5)
    val mlp = session.positions.indexOfFirst { it.isMlp }
    var mainOnly = false
    val latest = session.passesOf(curveId).lastOrNull()?.id ?: curveId
    val onSpeaker = session.appliedNodeId == latest
    val block = state.refineBlock
    lateinit var st: Stepper
    st = Stepper(a, n.toString(), "Max new filters", { if (n > 0) { n--; st.setValue(n.toString()); st.setLimits(n > 0, n < 5) } }, { if (n < 5) { n++; st.setValue(n.toString()); st.setLimits(n > 0, n < 5) } })
    st.setLimits(n > 0, n < 5)
    st.valueView.tag = "refine-new-filters-value"
    sheet.row(ValueRow(a, "Max new filters", "Added on top of the ${Fmt.count(has, "filter")} it has · 0${Fmt.NB}to${Fmt.NB}5", trailing = Trailing.Control(st), inSheet = true).apply { tag = "refine-new-filters" })
    sheet.add(SectionLabel(a, "Spots to measure again, with this fit on"))
    val all = OptionCard(a, "All spots of this session", null, true).apply { tag = "refine-all" }
    val main = OptionCard(a, "Main spot only", null, false).apply { tag = "refine-main" }
    all.setOnClickListener { mainOnly = false; all.setPicked(true); main.setPicked(false) }
    main.setOnClickListener { mainOnly = true; all.setPicked(false); main.setPicked(true) }
    sheet.add(all)
    if (mlp >= 0) sheet.add(main, topDp = 8)
    if (state.measuredWith.isNotEmpty()) sheet.add(MeasuredWithStrip(a, state.measuredWith.map { (k, v) -> "$k $v" }, lead = "Same as this session").apply { tag = "refine-facts" }, topDp = 12)
    sheet.add(Kit2.body(a, if (onSpeaker) "This fit is already applied, so refine goes straight to measuring."
        else "Start refine puts this fit (${Fmt.count(has, "filter")}) on ${state.speaker} first, then asks you to measure.").apply { tag = "refine-what" }, topDp = 12)
    if (block != null) {
        sheet.add(AttentionCard(a, "Refine can't start yet", block.message).apply { tag = "refine-block" }, topDp = 12)
        block.restores.forEach { r -> sheet.add(KitButton(a, r.label, KitButton.Kind.OUTLINE, small = true).apply { tag = "restore-${r.kind}"; setOnClickListener { sheet.dismiss(); act.restoreCondition(r.kind) } }, topDp = 6) }
    }
    sheet.bar.button("Cancel", KitButton.Kind.TEXT) { sheet.dismiss() }.tag = "cancel"
    sheet.bar.button("Start refine", KitButton.Kind.FILLED, fill = true) { sheet.dismiss(); act.refine(curveId, RefineChoice(n, mainOnly)) }.apply { tag = "start-refine"; isEnabled = block == null && !state.busy }
    return sheet
}

/**
 * "Apply to <speaker>?" (mockup screen 12): what it replaces, the filters on the speaker now against after (low to high, per side for a pair),
 * the speaker chain while playing as numbered steps, and the checks the app runs as ticks; then Cancel and "Apply N filters". When the speaker
 * could not be read the sheet says so and lists what Apply writes. The refusals (total boost above 0 dB) and the preset question stay dialogs.
 */
internal fun CurvesScreen.applySheet(nodeId: String): BottomSheetView {
    val k = Tokens.of(a)
    val key = shownKey(nodeId) ?: ""
    val av = state.applied(nodeId, key)
    val want = av?.want ?: session.eqOf(nodeId, key.ifEmpty { null })
    val facts = state.applyFacts(nodeId)
    val st = av?.state
    val have = av?.have
    val onNow = session.appliedNodeId
    val haveN = have?.bandCount
    val sub = when {
        st == null -> "${state.speaker} could not be read just now${av?.readError?.let { " ($it)" } ?: ""}, so this lists what Apply writes."
        have == null -> "Nothing from this app is on ${state.speaker} now."
        onNow != null -> "Replaces the ${haveN}-filter ${if (onNow == nodeId) "fit of this curve" else "${nodeName(onNow)} fit"}" +
            (session.appliedEventOf(onNow)?.let { " applied at ${FitText.timeShort(it.atMs)}" } ?: "")
        else -> "Replaces the ${haveN ?: 0}-filter fit from this app on ${state.speaker} now"
    }
    val sheet = BottomSheetView(a, "Apply to ${state.speaker}?", sub, maxHeightFraction = 0.94f).apply { tag = "sheet-apply" }
    sheet.body.tag = "apply-diff"
    // how many spots the curve was fitted from; under 3 a warning, and Apply stays enabled
    val spots = spotCounts(nodeId)
    if (spots.isNotEmpty()) {
        sheet.add(Kit2.caption(a, fromSpotsLine(spots)).apply { tag = "apply-from-spots" })
        if (spots.any { it < FEW_SPOTS }) sheet.add(AttentionCard(a, fromSpotsLine(spots), FEW_SPOTS_WARNING).apply { tag = "apply-few-spots" }, topDp = 8)
    }
    // filter by filter: on the speaker now → after
    if (want != null) {
        sheet.add(SectionLabel(a, "Filters: on the speaker now → after"))
        val table = RowList(a).apply { tag = "apply-bands" }
        val sides: List<Side?> = if (want.stereo) Side.entries else listOf(null)
        sides.forEach { sd ->
            val w = if (sd == null) want.bands else want.side(sd)
            val h: List<Band> = when {
                have == null -> emptyList()
                sd == null -> if (have.stereo) emptyList() else have.bands
                else -> if (have.stereo) have.side(sd) else emptyList()
            }
            if (sd != null) table.put(Kit.text(a, "${sd.word} side", Tokens.Type.VALUE, k.muted, medium = true).apply { setPadding(0, a.dp(8), 0, a.dp(2)) })
            table.row(diffRow("#", "Now (${if (st == null) "not read" else h.size.toString()})", "After (${w.size})", header = true))
            ApplyDiff.rows(h, w).forEachIndexed { i, r ->
                table.row(diffRow((i + 1).toString(), if (st == null) "—" else ApplyDiff.cell(r.now), ApplyDiff.cell(r.after), same = r.same))
            }
        }
        sheet.add(table)
    }
    // the speaker chain while playing, as numbered steps
    sheet.add(SectionLabel(a, "Speaker chain while playing"))
    val chain = KitCard(a).apply { tag = "apply-chain"; setPadding(a.dp(12), a.dp(4), a.dp(12), a.dp(4)) }
    val changes = st?.changes ?: emptyList()
    var step = 0
    fun line(title: String, value: String, changed: Boolean, tag: String, numbered: Boolean = true) {
        val t = if (numbered) "${++step} · $title" else title
        chain.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(40); this.tag = tag
            addView(Kit.text(a, t, Tokens.Type.BODY, k.ink), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Kit.text(a, value, Tokens.Type.BODY, if (changed) k.accent else k.muted, medium = changed).apply { gravity = Gravity.END },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = a.dp(8) })
        })
    }
    fun after(ch: ApplyChange, title: String) = Fmt.glue(ch.text.removePrefix("$title: ").removeSuffix(".").replace("(as measured)", "(as this session was measured)"))
    val hpChange = changes.firstOrNull { it.kind == ApplyChange.Kind.HIGH_PASS }
    if (hpChange != null) line("High-pass", after(hpChange, "High-pass"), true, "apply-row-hp")
    else facts.highPass?.let { line("High-pass ${Fmt.glue(it)}", "unchanged", false, "apply-row-hp") }
    if (want != null) {
        val roomEq = if (want.stereo) Side.entries.joinToString(" · ") { sd ->
            val w = want.side(sd).size; val h = have?.takeIf { it.stereo }?.side(sd)?.size
            "${sd.word.first()} ${if (h != null && st != null) "$h → $w" else "$w"}"
        } else {
            val h = have?.takeIf { !it.stereo }?.bands?.size
            if (h != null && st != null) "$h → ${Fmt.count(want.bands.size, "filter")}" else Fmt.count(want.bands.size, "filter")
        }
        val same = st != null && changes.none { it.kind == ApplyChange.Kind.BANDS || it.kind == ApplyChange.Kind.NOT_ON_SPEAKER }
        line("Room EQ", if (same) "unchanged" else roomEq, !same, "apply-row-eq")
    }
    changes.filter { it.kind == ApplyChange.Kind.GAIN }.forEach { ch -> line("${ch.side?.word ?: "Side"} level", after(ch, "${ch.side?.word ?: "Side"} level"), true, "apply-change-gain${ch.side?.let { "-" + it.key } ?: ""}", numbered = false) }
    changes.firstOrNull { it.kind == ApplyChange.Kind.DSP_OFF }?.let { ch -> line("Music Assistant's DSP", "turns on", true, "apply-change-dsp_off", numbered = false) }
    changes.firstOrNull { it.kind == ApplyChange.Kind.EQ_OFF }?.let { ch -> line("This app's fit", "switched on", true, "apply-change-eq_off", numbered = false) }
    val oeqChange = changes.firstOrNull { it.kind == ApplyChange.Kind.OTHER_EQ }
    when {
        facts.removes.isNotEmpty() -> line("Other EQ", "removed (${Fmt.count(facts.removes.size, "filter")})", true, "apply-row-removed", numbered = false)
        oeqChange != null -> line("Other EQ", after(oeqChange, "Other EQ"), true, "apply-row-oeq", numbered = false)
        facts.otherEq != null -> line("Other EQ", if (facts.otherEqState == "off") "stays off" else "stays ${facts.otherEqState}", false, "apply-row-oeq", numbered = false)
    }
    facts.limiterState?.let { line("Safety limiter", "unchanged", false, "apply-row-limiter", numbered = false) }
    sheet.add(chain)
    if (facts.removes.isNotEmpty()) sheet.add(Kit2.caption(a, "Removed: " + facts.removes.joinToString("; ") { Fmt.glue(it) } + ". This app switched them off for the sweeps. Undo puts them back, switched off.")
        .apply { tag = "apply-removed-note" }, topDp = 6)
    // the checks the app runs, as ticks
    sheet.add(SectionLabel(a, "Checks"))
    val f = session.chosenFit(nodeId)
    val maxDb = f?.let { ff -> listOfNotNull(ff.optionFit(key.ifEmpty { ff.option }).summedEqMaxDb, ff.right?.optionFit(key.ifEmpty { ff.option })?.summedEqMaxDb).maxOrNull() }
    if (maxDb == null || maxDb <= 0.0) sheet.add(OkLine(a, "Total boost stays ≤${Fmt.NB}0${Fmt.NB}dB" + (maxDb?.let { " (max ${Fmt.dbSignedU(it)})" } ?: "")).apply { tag = "check-boost" })
    else sheet.add(AttentionCard(a, "Total boost above 0${Fmt.NB}dB", "max ${Fmt.dbSignedU(maxDb)}: Apply refuses this fit and nothing is written. Fit again.").apply { tag = "check-boost" })
    sheet.add(OkLine(a, "Read back from the speaker after writing").apply { tag = "check-readback" })
    val curveName = session.curveOf(nodeId)?.let { session.displayName(it) } ?: ""
    sheet.add(OkLine(a, "Also saved as preset \"${DspEditor.presetName(state.speaker, curveName)}\"").apply { tag = "check-preset" })
    sheet.bar.button("Cancel", KitButton.Kind.TEXT) { sheet.dismiss() }.tag = "apply-cancel"
    sheet.bar.button("Apply ${applyCount(nodeId, key)}", KitButton.Kind.FILLED, fill = true) { sheet.dismiss(); act.apply(nodeId, key) }.apply { tag = "apply-confirm"; isEnabled = !state.busy }
    return sheet
}

/** One row of the Apply sheet's table: #, now (muted), after (muted when it is the same filter). */
private fun CurvesScreen.diffRow(no: String, now: String, after: String, header: Boolean = false, same: Boolean = false): View {
    val k = Tokens.of(a)
    return LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = a.dp(if (header) 32 else 36)
        val size = if (header) Tokens.Type.CAPTION else Tokens.Type.VALUE
        addView(Kit.text(a, no, size, k.muted, medium = header), LinearLayout.LayoutParams(a.dp(28), ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(Kit.text(a, now, size, k.muted, medium = header), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(Kit.text(a, after, size, if (header || same) k.muted else k.ink, medium = header), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = a.dp(8) })
    }
}

/** Opens the Undo sheet: it says exactly what Undo restores before anything is written. */
internal fun CurvesScreen.showUndo() { present(undoSheet()) }

/** "Undo on <speaker>?": what Undo puts back (the earlier fit, or the speaker without a fit from this app), then Cancel and Undo. */
internal fun CurvesScreen.undoSheet(): BottomSheetView {
    val time = state.undoBeforeMs?.let { FitText.timeShort(it) }
    val sheet = BottomSheetView(a, "Undo on ${state.speaker}?", "Puts back what was on ${state.speaker} before ${time ?: "the last apply"}.").apply { tag = "sheet-undo" }
    val restores = state.undoRestores()?.replaceFirstChar { it.uppercase() } ?: "The setup from before ${time ?: "the last apply"}"
    sheet.add(KitCard(a).lines("Restores", restores, "The rest of the speaker's sound processing goes back to how it was then too. Nothing plays.").apply { tag = "undo-restores" }, topDp = 4)
    sheet.bar.button("Cancel", KitButton.Kind.TEXT) { sheet.dismiss() }.tag = "undo-cancel"
    sheet.bar.button("Undo", KitButton.Kind.FILLED, icon = Icon.UNDO, fill = true) { sheet.dismiss(); act.undo() }.apply { tag = "undo-confirm"; isEnabled = !state.busy }
    return sheet
}

/** One tappable row of a ⋯ sheet: [label], an optional grey [sub], red when [color] says so; a disabled row has no tap. Tags: [tag] and "[tag]-label". */
internal fun menuItem(a: Activity, pal: Pal, sheet: Sheet, label: String, tag: String, sub: String? = null, color: Int = pal.text, enabled: Boolean = true, go: () -> Unit) {
    sheet.add(LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; this.tag = tag; minimumHeight = a.dp(48); gravity = Gravity.CENTER_VERTICAL; setPadding(a.dp(2), a.dp(4), a.dp(2), a.dp(4))
        addView(TextView(a).apply { text = label; this.tag = "$tag-label"; textSize = 15f; setTextColor(if (enabled) color else pal.disabledFg) })
        if (sub != null) addView(TextView(a).apply { text = sub; textSize = 12f; setTextColor(pal.text2) })
        if (enabled) { isClickable = true; setOnClickListener { sheet.dismiss(); go() } }
    }, top = 0)
}

/** A small grey label over a group of items in a ⋯ sheet. */
internal fun menuGroup(a: Activity, pal: Pal, sheet: Sheet, text: String) {
    sheet.add(TextView(a).apply { this.text = text; tag = "menu-group"; textSize = 12f; setTypeface(typeface, Typeface.BOLD); setTextColor(pal.text2); setPadding(a.dp(2), 0, 0, 0) }, top = 12)
}

/**
 * The one ⋯ menu of a curve / pass (the header's): Refine, Rename, Copy filters as text, Save as preset and Re-enable other EQ when offered,
 * then the session's ([sessionItems], null = none), then, in red text and last, Delete curve / Delete this pass and the session's
 * [sessionDanger] (Delete session). Undo is the bottom bar's button, Compare curves the EQ tab's, the filter-count table the curve's "Table".
 */
internal fun CurvesScreen.menuSheet(nodeId: String, sessionItems: ((Sheet) -> Unit)? = null, sessionDanger: ((Sheet) -> Unit)? = null): Sheet {
    val sheet = ui.sheet().title("More")
    sheet.root.tag = "sheet-menu"
    fun item(label: String, tag: String, sub: String? = null, color: Int = pal.text, enabled: Boolean = true, go: () -> Unit) = menuItem(a, pal, sheet, label, tag, sub, color, enabled, go)
    val isPass = session.pass(nodeId) != null
    val curve = session.curveOf(nodeId)
    if (sessionItems != null) menuGroup(a, pal, sheet, if (isPass) "This refine pass" else "This curve")
    if (curve != null && !curve.legacy && !session.rootIsLegacyRefine) item("Refine this curve", "menu-refine", "Measures again with this curve's fit on; opens its settings first") { showRefine(curve.id) }
    val c = session.curve(nodeId)
    if (c != null) item("Rename curve", "menu-rename") { present(renameSheet(nodeId)) }
    if (session.chosenFit(nodeId) != null) item("Copy filters as text", "menu-copy", "Equalizer APO and REW style, low to high") { copyFilters(nodeId) }
    if (state.reenableOffered) item("Re-enable other EQ", "menu-reenable") { act.reenableOtherEq() }
    item("Save as preset", "menu-preset") { act.savePreset(nodeId) }
    if (sessionItems != null) { menuGroup(a, pal, sheet, "Session"); sessionItems(sheet) }
    // red items last
    if (c != null) {
        if (!c.legacy) item("Delete curve", "menu-delete-curve", color = pal.danger) { confirmDeleteCurve(nodeId) }
    } else if (isPass) {
        val newest = session.isNewestPass(nodeId)
        item("Delete this refine pass", "menu-delete-pass", if (newest) null else "Only the newest refine pass can be deleted (refine passes build on each other)", color = pal.danger, enabled = newest) { confirmDeletePass(nodeId) }
    }
    sessionDanger?.invoke(sheet)
    sheet.secondary("Close").tag = "close"
    return sheet
}

/**
 * The filters of the shown choice as plain text, low to high, in the Equalizer APO style REW also reads ("Filter 1: ON PK Fc 41.2 Hz Gain -1.50 dB
 * Q 0.400"), with a comment line naming the curve; a pair lists "Channel: L" and "Channel: R" with each side's level as its preamp.
 */
internal fun CurvesScreen.filtersText(nodeId: String): String? {
    val f = session.chosenFit(nodeId) ?: return null
    val key = (shownKey(nodeId) ?: f.option).ifEmpty { f.option }
    val eq = f.eqFor(key)
    fun list(b: List<Band>) = b.sortedBy { it.frequency }
    val head = "# ${nodeName(nodeId).replace(Fmt.NB, " ")} for ${state.speaker}: ${Fmt.count(eq.bandCount, "filter")}, low to high\n"
    if (!eq.stereo) return head + ApoExport.format(list(eq.bands))
    return head + "Channel: L\n" + ApoExport.format(list(eq.side(Side.L)), eq.gainDb[Side.L] ?: 0.0) + "Channel: R\n" + ApoExport.format(list(eq.side(Side.R)), eq.gainDb[Side.R] ?: 0.0)
}

/** "Copy filters as text": puts [filtersText] on the clipboard and says so in a snackbar. */
internal fun CurvesScreen.copyFilters(nodeId: String) {
    val t = filtersText(nodeId) ?: return
    val ok = runCatching {
        (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Filters", t))
    }.isSuccess
    if (ok) snack("Filters copied as text") else ui.toast("Could not copy the filters.")
}

/** "Rename curve": blank = the automatic name (the target, plus the setting that tells it apart). */
internal fun CurvesScreen.renameSheet(curveId: String): BottomSheetView {
    val k = Tokens.of(a)
    val c = session.curve(curveId)!!
    val auto = run { val keep = c.customName; c.customName = null; val n = curveName(c); c.customName = keep; n }
    val sheet = BottomSheetView(a, "Rename curve", "Leave it empty for the automatic name: $auto.").apply { tag = "sheet-rename" }
    val field = sheet.add(EditText(a).apply {
        setText(c.customName ?: ""); hint = auto; isSingleLine = true; textSize = Tokens.Type.LEAD; setTextColor(k.ink); setHintTextColor(k.muted)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        minHeight = a.dp(Tokens.Size.TOUCH); tag = "rename-field"
        background = Kit.shape(k.surface, a.dpF(12), k.border, a.dp(1)); setPadding(a.dp(12), 0, a.dp(12), 0)
    }, topDp = 4)
    sheet.bar.button("Cancel", KitButton.Kind.TEXT) { sheet.dismiss() }.tag = "cancel"
    sheet.bar.button("Save", KitButton.Kind.FILLED, fill = true) { sheet.dismiss(); act.renameCurve(curveId, field.text.toString().trim().ifEmpty { null }) }.tag = "rename-save"
    return sheet
}

/**
 * Delete a curve, first confirm (a role dialog): "Delete this curve?" with the wording about the speaker not changing; red Delete, quiet Keep.
 * A curve with refine passes gets a second confirm ([confirmDeletePasses]) before anything is deleted.
 */
internal fun CurvesScreen.confirmDeleteCurve(curveId: String) {
    val passes = session.passesOf(curveId)
    val on = session.appliedNodeId
    val onSpeaker = on == curveId || passes.any { it.id == on }
    ui.roleDialog(DELETE_CURVE_TITLE, listOf(ui.dialogText(if (onSpeaker) DELETE_CURVE_APPLIED else DELETE_CURVE_TEXT)), listOf(
        DialogButton("Keep", DialogRole.CANCEL),
        DialogButton("Delete", DialogRole.DESTRUCTIVE) { if (passes.isEmpty()) act.deleteCurve(curveId) else confirmDeletePasses(curveId) },
    ))
}

internal const val DELETE_CURVE_TITLE = "Delete this curve?"
internal const val DELETE_CURVE_TEXT = "This can't be undone. The speaker's EQ is not changed."
internal const val DELETE_CURVE_APPLIED = "This curve is applied; deleting it does not change the speaker. This can't be undone."

/** The second confirm for a curve with refine passes: names them with their times; red "Delete curve and N passes", quiet Keep. */
internal fun CurvesScreen.confirmDeletePasses(curveId: String) {
    val passes = session.passesOf(curveId)
    val name = session.curve(curveId)?.let { curveName(it) } ?: curveId
    val n = passes.size
    ui.roleDialog("Delete its refine ${if (n == 1) "pass" else "passes"} too?", listOf(ui.dialogText(
        "$name has ${Fmt.count(n, "refine pass", "refine passes")} (measured ${passes.joinToString(", ") { FitText.timeShort(it.atMs) }}). Deleting the curve deletes ${if (n == 1) "it and its measurement" else "them and their measurements"} too. This can't be undone. The speaker's EQ is not changed.")),
        listOf(DialogButton("Keep", DialogRole.CANCEL), DialogButton("Delete curve and ${Fmt.count(n, "refine pass", "refine passes")}", DialogRole.DESTRUCTIVE) { act.deleteCurve(curveId) }))
}

/** Delete the newest refine pass: one confirm (the applied wording when it is on the speaker). */
internal fun CurvesScreen.confirmDeletePass(passId: String) {
    val p = session.pass(passId)!!
    val onSpeaker = session.appliedNodeId == passId
    ui.roleDialog("Delete this refine pass?", listOf(ui.dialogText((if (onSpeaker) "This refine pass is applied; deleting it does not change the speaker. " else "") +
        "Its measurement (${FitText.timeShort(p.atMs)}) and its fits are deleted. This can't be undone." + if (onSpeaker) "" else " The speaker's EQ is not changed.")),
        listOf(DialogButton("Keep", DialogRole.CANCEL), DialogButton("Delete refine pass", DialogRole.DESTRUCTIVE) { act.deletePass(passId) }))
}

/** The full filters-vs-error table; tapping a row picks exactly that many filters ("picked from the table"). */
internal fun CurvesScreen.countsSheet(nodeId: String): BottomSheetView {
    val sheet = BottomSheetView(a, "All filter counts", "Tap a row to use exactly that many filters. Each row is the lowest error found with that many filters; more filters help less and less.").apply { tag = "sheet-counts" }
    sheet.bar.row.addView(View(a), LinearLayout.LayoutParams(0, 0, 1f))   // 0 dp tall: bar.add() and bar.spacer() measure a bare View as WRAP_CONTENT, which takes the sheet's free height
    sheet.bar.button("Close", KitButton.Kind.TEXT) { sheet.dismiss() }.tag = "close"
    val (r, o) = outcomeOf(nodeId) ?: return sheet
    val table = r.searchTable
    val choice = FitChoices.toggle(r)
    val t = TableView(a, pal)
    t.tag = "counts-table"
    t.set(listOf("Filters", "RMS error (dB)", "Largest peak (dB)"),
        table.map { row -> listOf(row.n.toString(), Fmt.db(row.rmsDb), Fmt.dbSigned(row.maxDb)) },
        numeric = setOf(0, 1, 2), highlight = table.indices.filter { table[it].n == o.bands.size }.toSet(),
        onRow = { i ->
            val n = table[i].n
            val pick = choice.firstOrNull { it.bands.size == n } ?: r.picks[n]
            if (pick != null) { sheet.dismiss(); act.chooseOption(nodeId, pick.option) }
        })
    sheet.add(t, topDp = 4)
    return sheet
}
