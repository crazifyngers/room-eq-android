package app.roomeq.android.ui

import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.roomeq.android.core.target.BuiltInTargets
import app.roomeq.android.engine.ApplyChange
import app.roomeq.android.engine.FitChoices
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionMath
import app.roomeq.android.engine.Side
import app.roomeq.android.engine.appliedNodeId
import app.roomeq.android.engine.chosenFit
import app.roomeq.android.engine.curve
import app.roomeq.android.engine.currentEqOf
import app.roomeq.android.engine.eqOf
import app.roomeq.android.engine.isNewestPass
import app.roomeq.android.engine.pass
import app.roomeq.android.engine.passesOf

/* The sheets of the Curves screen. Each builder returns an unshown [Sheet] (the screenshot tests draw its root); the screen calls .show(). */

/** Builds [f]'s views into [box] (a sheet body) and returns what it made. */
private fun <T> CurvesScreen.into(box: LinearLayout, f: () -> T): T { var r: T? = null; ui.within(box) { r = f() }; @Suppress("UNCHECKED_CAST") return r as T }

/** "Add a curve": built-in targets, curves imported before, "Import a curve file…"; primary "Add curve" (it is NOT fitted until Fit is tapped). */
internal fun CurvesScreen.addCurveSheet(selected: String? = null): Sheet {
    val sheet = ui.sheet().title("Add a curve").text("Adds a curve for the session's raw sweeps. No new measurement.")
    sheet.root.tag = "sheet-add-curve"
    val names = BuiltInTargets.NAMES
    val importedHere = LinkedHashMap<String, String>()
    session.curves.forEach { c -> c.settings.targetImportText?.let { importedHere[c.settings.target.name] = it } }
    importedHere.putAll(imported)
    var pick: String? = selected
    lateinit var go: Button
    fun draw() {
        sheet.body.removeAllViews()
        names.forEach { n -> sheet.option(n, on = pick == n, tag = "opt-$n") { pick = n; draw() } }
        importedHere.keys.forEach { n -> sheet.option(n, "Imported curve", on = pick == n, tag = "opt-$n") { pick = n; draw() } }
        sheet.option("Import a curve file…", on = false, tag = "opt-import") { sheet.dismiss(); act.pickCurveFile() }
        go.isEnabled = pick != null
    }
    go = sheet.primary("Add curve", enabled = selected != null) {
        val p = pick ?: return@primary
        sheet.dismiss(); act.addCurve(p, importedHere[p])
    }.also { it.tag = "add-curve-confirm" }
    draw()
    return sheet
}

/** "Compare curves": each fitted curve's latest pass, predicted deviation from its target on one chart, and a Curve / Filters / Error table. */
internal fun CurvesScreen.compareSheet(): Sheet {
    val sheet = ui.sheet().title("Compare curves").text("Predicted response of each curve's latest fit on one chart, with filter count and error.")
    sheet.root.tag = "sheet-compare"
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
        CurveView.Series(r.label, o.freqHz, DoubleArray(o.freqHz.size) { k -> o.predictedDb[k] - o.targetDb[k] }, curveColor(r.curveId), 2.5f)
    }
    if (series.isNotEmpty()) {
        val g = into(sheet.body) { ui.graph() }
        g.tag = "compare-chart"; g.series = series
        outcomeOf(rows.first().id)?.second?.let { o -> if (o.fitLowHz.isFinite() && o.fitHighHz.isFinite()) g.fitRange = o.fitLowHz to o.fitHighHz }
    }
    val table = into(sheet.body) { ui.table() }
    table.tag = "compare-table"
    table.set(listOf("Curve", "Filters", "Error"), rows.map { r -> shownStored(r.id)!!.let { f -> listOf(r.label, (f.bands.size + (f.right?.bands?.size ?: 0)).toString(), db2(f.residualRmsDb)) } },
        numeric = setOf(1, 2), empty = "No fitted curves yet.")
    sheet.secondary("Close").tag = "close"
    return sheet
}

/**
 * "Fit settings": FitForm (all its fields, Advanced closed) hosted in the sheet. A fitted node: "Fit with these settings", filled only
 * once a setting differs from the one the curve was fitted with (fitting again with nothing changed is a repeat, never the default; the
 * button is quiet until then, and still works). An unfitted one ([fitNow] false): primary "Save settings" (nothing is fitted until Fit this curve).
 */
internal fun CurvesScreen.fitSettingsSheet(nodeId: String, fitNow: Boolean = true): Sheet {
    val sheet = ui.sheet().title("Fit settings").text(if (fitNow) "Changing any of these fits again. The fit starts when you tap Fit with these settings." else "Saved with this curve.")
    sheet.root.tag = "sheet-fit-settings"
    val base = settingsOf(nodeId)
    val kind = session.chosenFit(nodeId)?.kind ?: (if (session.pass(nodeId) != null) MeasureKind.REFINE else MeasureKind.RAW)
    // FitForm builds into a Section card; here the card is the sheet itself, so the Section's own frame and title are taken off
    val host = Section(a, pal, "")
    host.background = null; host.setPadding(0, 0, 0, 0); host.getChildAt(0).visibility = View.GONE
    (host.body.layoutParams as? LinearLayout.LayoutParams)?.topMargin = 0
    sheet.add(host)
    val form = into(host.body) { FitForm(ui, kind, host, perSide = stereo) }
    form.show(base)
    val err = sheet.add(TextView(a).apply { textSize = 14f; setTextColor(pal.red); visibility = View.GONE; tag = "fit-error" })
    val baseline = runCatching { form.read(base) }.getOrNull()   // the form's own round trip of [base], so a change is a difference from this
    val go = sheet.primary(if (fitNow) "Fit with these settings" else "Save settings") {
        try {
            val s = form.read(base)
            sheet.dismiss()
            if (fitNow) act.fitAgain(nodeId, s) else { drafts[nodeId] = s; act.settingsChanged(nodeId, s); openNode(nodeId) }
        } catch (e: IllegalArgumentException) { err.text = e.message; err.visibility = View.VISIBLE }
    }
    go.tag = "fit-again"
    if (fitNow) {
        // filled only when the settings differ from the ones the curve has; a field that cannot be read counts as changed (the tap says why)
        fun refresh() { Buttons.style(go, pal, runCatching { form.read(base) != baseline }.getOrDefault(true)) }
        refresh(); form.onChange { refresh() }
    }
    sheet.secondary("Cancel").tag = "cancel"
    return sheet
}

/**
 * "Refine this curve", settings first (0.3.1 mockup): max new filters, which spots are measured again, the session's conditions as facts, what
 * happens on Start (the EQ is put on the speaker first unless it is already there), the condition check's answer (with Restore buttons);
 * primary "Start refine". Nothing is applied or measured before that tap.
 */
internal fun CurvesScreen.refineSheet(curveId: String): Sheet {
    val name = session.curve(curveId)?.let { curveName(it) } ?: curveId
    val sheet = ui.sheet().title("Refine this curve").text("$name. Nothing starts until you tap Start refine.")
    sheet.root.tag = "sheet-refine"
    val eq = session.currentEqOf(curveId)
    val has = eq?.bandCount ?: 0
    var n = (session.curve(curveId)?.settings?.refineMaxNewFilters ?: 0).coerceIn(0, 5)
    val spotNames = session.positions.map { it.name to it.isMlp }.distinct()
    val mlp = spotNames.indexOfFirst { it.second }
    var mainOnly = false
    val latest = session.passesOf(curveId).lastOrNull()?.id ?: curveId
    val onSpeaker = session.appliedNodeId == latest
    val block = state.refineBlock
    val start: Button
    fun draw() {
        sheet.body.removeAllViews()
        into(sheet.body) {
            ui.cap("Refine settings")
            val c = ui.rowCard()
            c.stepper("Max new filters", "Added on top of the ${Fmt.count(has, "filter").replace(' ', Fmt.NB[0])} it has · 0${Fmt.NB}to${Fmt.NB}5", n.toString(), "refine-new-filters",
                minus = if (n > 0) ({ n--; draw() }) else null, plus = if (n < 5) ({ n++; draw() }) else null)
            c.row("Spots to measure", "Measured again with this fit on", chevron = false, tag = "refine-spots")
        }
        sheet.option("All spots of this session", null, on = !mainOnly, tag = "refine-all") { mainOnly = false; draw() }
        if (mlp >= 0) sheet.option("Main spot only", null, on = mainOnly, tag = "refine-main") { mainOnly = true; draw() }
        into(sheet.body) {
            ui.cap("Measured with (same as this session)")
            val f = ui.rowCard()
            state.measuredWith.forEach { (k, v) -> f.row(k, value = v, chevron = false, tag = "refine-fact-$k") }
            ui.caption(if (onSpeaker) "This fit is already applied, so refine goes straight to measuring." else "Start refine puts this fit (${Fmt.count(has, "filter")}) on ${state.speaker} first, then asks you to measure.")
                .apply { textSize = 14f; setTextColor(pal.text) }
        }
        if (block != null) {
            sheet.add(Callouts.callout(a, pal, Tone.WARN, block.message).apply { tag = "refine-block"; setTextIsSelectable(false) })
            block.restores.forEach { r -> sheet.add(Button(a).apply { text = r.label; tag = "restore-${r.kind}"; Buttons.style(this, pal, false); setOnClickListener { act.restoreCondition(r.kind) } }) }
        }
    }
    start = sheet.primary("Start refine", enabled = block == null && !state.busy) { sheet.dismiss(); act.refine(curveId, RefineChoice(n, mainOnly)) }.also { it.tag = "start-refine" }
    sheet.secondary("Cancel").tag = "cancel"
    draw()
    return sheet
}

/**
 * "Apply to <speaker>?": exactly what changes on the speaker, old against new (from [CurvesState.applied]), per side for a pair; rows that stay the
 * same are greyed. When the speaker could not be read the sheet says so and lists what the curve writes.
 */
internal fun CurvesScreen.applySheet(nodeId: String): Sheet {
    val sheet = ui.sheet().title("Apply to ${state.speaker}?")
    sheet.root.tag = "sheet-apply"
    val key = shownKey(nodeId) ?: ""
    val av = state.applied(nodeId, key)
    val want = av?.want ?: session.eqOf(nodeId, key)
    val facts = state.applyFacts(nodeId)
    val st = av?.state
    sheet.text(if (st != null) "What changes on the speaker." else "The speaker could not be read just now${av?.readError?.let { " ($it)" } ?: ""}, so this lists what Apply writes.")
    // how many spots the curve was fitted from; under 3 a warning, and Apply stays enabled
    val spots = spotCounts(nodeId)
    if (spots.isNotEmpty()) {
        sheet.add(TextView(a).apply { text = fromSpotsLine(spots); tag = "apply-from-spots"; textSize = 12f; setTextColor(pal.text2) }, top = 0)
        if (spots.any { it < FEW_SPOTS }) sheet.add(Callouts.callout(a, pal, Tone.WARN, FEW_SPOTS_WARNING, plain = true).apply { tag = "apply-few-spots"; setTextIsSelectable(false) }, top = 8)
    }
    val box = into(sheet.body) { ui.box() }
    box.tag = "apply-diff"
    into(box) {
        // the setting rows: what changes in bold, what stays greyed
        val changes = st?.changes ?: emptyList()
        val curve = session.chosenFit(nodeId)?.let { nodeName(nodeId) } ?: ""
        val onNow = session.appliedNodeId
        if (onNow != null && onNow != nodeId) ui.rowCard().row("Curve", "Applied: ${nodeName(onNow)}", curve, chevron = false, tag = "apply-row-curve")
        val rows = ui.rowCard()
        val notOn = changes.any { it.kind == ApplyChange.Kind.NOT_ON_SPEAKER }
        changes.filter { it.kind != ApplyChange.Kind.NOT_ON_SPEAKER && (it.kind != ApplyChange.Kind.BANDS || (it.side == null && want?.stereo == true && av?.have?.stereo == false)) }.forEach { ch ->
            val title = kindLabel(ch.kind, ch.side)
            rows.row(title, ch.text.removePrefix("$title: ").removePrefix("High-pass: ").replace("(as measured)", "(as this session was measured)"), chevron = false, tag = "apply-change-${ch.kind.name.lowercase()}${ch.side?.let { "-" + it.key } ?: ""}")
        }
        if (want != null) {
            for (sd in (if (want.stereo) Side.entries else listOf<Side?>(null))) {
                val wantN = if (sd == null) want.bands.size else want.side(sd).size
                val hasEq = av?.have
                val haveN = hasEq?.let { h -> if (sd == null) (if (h.stereo) null else h.bands.size) else (if (h.stereo) h.side(sd).size else null) }
                val bandChange = changes.firstOrNull { it.kind == ApplyChange.Kind.BANDS && it.side == sd }
                val title = if (sd == null) "Fit" else "Fit, ${sd.word.lowercase()}"
                val value = if (haveN != null) "${Fmt.count(haveN, "filter")} \u2192 ${Fmt.count(wantN, "filter")}" else Fmt.count(wantN, "filter")
                val changed = st == null || bandChange != null || notOn || (want.stereo && av?.have?.stereo == false)
                val sub = when {
                    st == null -> null
                    notOn -> "Not applied; Apply adds it"
                    bandChange != null -> null
                    changed -> "Changes from one fit for both sides"
                    else -> "Stays as it is"
                }
                rows.row(title, sub, value, chevron = false, enabled = changed, tag = "apply-row-eq${sd?.let { "-" + it.key } ?: ""}")
            }
        }
        if (changes.none { it.kind == ApplyChange.Kind.HIGH_PASS }) rows.row("High-pass", "Stays as it is", facts.highPass?.let { Fmt.glue(it) } ?: "none", chevron = false, enabled = false, tag = "apply-row-hp")
        if (facts.removes.isNotEmpty()) rows.row("Other EQ removed", facts.removes.joinToString("\n") { Fmt.glue(it) } + "\nThis app switched them off for the sweeps. Undo puts them back, switched off.", Fmt.count(facts.removes.size, "filter"), chevron = false, tag = "apply-row-removed")
        if (changes.none { it.kind == ApplyChange.Kind.OTHER_EQ } && facts.removes.isEmpty()) facts.otherEq?.let { rows.row(it, "Stays as it is", facts.otherEqState, chevron = false, enabled = false, tag = "apply-row-oeq") }
        facts.limiterState?.let { rows.row("Safety limiter", "Stays as it is", it, chevron = false, enabled = false, tag = "apply-row-limiter") }
        // band by band
        if (want != null) {
            val lines = ApplyDiff.lines(av?.have, want)
            val same = if (want.stereo) Side.entries.sumOf { s -> ApplyDiff.sameCount(av?.have?.takeIf { it.stereo }?.side(s) ?: emptyList(), want.side(s)) }
                else ApplyDiff.sameCount(av?.have?.takeIf { !it.stereo }?.bands ?: emptyList(), want.bands)
            ui.cap("Fit filters" + (if (same > 0) " · ${same} unchanged" else ""))
            val card = ui.rowCard()
            card.tag = "apply-bands"
            if (lines.isEmpty()) card.row("No filter differs", null, chevron = false)
            var lastSide: Side? = null
            lines.forEach { l ->
                if (l.side != null && l.side != lastSide) { lastSide = l.side; card.row("${l.side.word} side", null, chevron = false) }
                card.custom(TextView(a).apply {
                    text = l.text; textSize = 14f; setPadding(a.dp(14), a.dp(6), a.dp(14), a.dp(6))
                    setTextColor(when (l.kind) { '+' -> pal.okFg; '-' -> pal.red; else -> pal.text })
                })
            }
        }
    }
    sheet.primary(if (st != null) "Apply changes" else "Apply") { sheet.dismiss(); act.apply(nodeId, key) }.tag = "apply-confirm"
    sheet.secondary("Cancel").tag = "apply-cancel"
    return sheet
}

private fun kindLabel(k: ApplyChange.Kind, side: Side?): String = when (k) {
    ApplyChange.Kind.NOT_ON_SPEAKER -> "Fit"
    ApplyChange.Kind.BANDS -> "Fit"
    ApplyChange.Kind.GAIN -> "${side?.word ?: "Side"} level"
    ApplyChange.Kind.EQ_OFF -> "Fit switched off"
    ApplyChange.Kind.DSP_OFF -> "DSP off"
    ApplyChange.Kind.HIGH_PASS -> "High-pass"
    ApplyChange.Kind.OTHER_EQ -> "Other EQ"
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
 * The one ⋯ menu of a curve / pass (the header's): the curve's items (Compare curves, All filter counts, Re-enable other EQ when offered, Save as preset,
 * Rename curve), then the session's ([sessionItems], null = none), then, in red text and last, Delete curve / Delete this pass and the session's
 * [sessionDanger] (Delete session). Undo is the footer's button, not an item here. Export is a session item.
 */
internal fun CurvesScreen.menuSheet(nodeId: String, sessionItems: ((Sheet) -> Unit)? = null, sessionDanger: ((Sheet) -> Unit)? = null): Sheet {
    val sheet = ui.sheet().title("More")
    sheet.root.tag = "sheet-menu"
    fun item(label: String, tag: String, sub: String? = null, color: Int = pal.text, enabled: Boolean = true, go: () -> Unit) = menuItem(a, pal, sheet, label, tag, sub, color, enabled, go)
    val isPass = session.pass(nodeId) != null
    val grouped = sessionItems != null
    if (grouped) menuGroup(a, pal, sheet, if (isPass) "This refine pass" else "This curve")
    item("Compare curves", "menu-compare") { showCompare() }
    if (outcomeOf(nodeId)?.first?.searchTable?.isNotEmpty() == true) item("All filter counts", "menu-counts") { lastSheet = countsSheet(nodeId).show() }
    if (state.reenableOffered) item("Re-enable other EQ", "menu-reenable") { act.reenableOtherEq() }
    item("Save as preset", "menu-preset") { act.savePreset(nodeId) }
    val c = session.curve(nodeId)
    if (c != null) item("Rename curve", "menu-rename") { lastSheet = renameSheet(nodeId).show() }
    if (sessionItems != null) { menuGroup(a, pal, sheet, "Session"); sessionItems(sheet) }
    // red items last
    if (c != null) {
        if (!c.legacy) item("Delete curve", "menu-delete-curve", color = pal.danger) { lastSheet = deleteCurveSheet(nodeId).show() }
    } else if (isPass) {
        val newest = session.isNewestPass(nodeId)
        item("Delete this refine pass", "menu-delete-pass", if (newest) null else "Only the newest refine pass can be deleted (refine passes build on each other)", color = pal.danger, enabled = newest) { lastSheet = deletePassSheet(nodeId).show() }
    }
    sessionDanger?.invoke(sheet)
    sheet.secondary("Close").tag = "close"
    return sheet
}

/** "Rename curve": blank = the automatic name (the target, plus the setting that tells it apart). */
internal fun CurvesScreen.renameSheet(curveId: String): Sheet {
    val c = session.curve(curveId)!!
    val auto = run { val keep = c.customName; c.customName = null; val n = curveName(c); c.customName = keep; n }
    val sheet = ui.sheet().title("Rename curve").text("Leave it empty for the automatic name: $auto.")
    sheet.root.tag = "sheet-rename"
    val field = sheet.add(EditText(a).apply { setText(c.customName ?: ""); hint = auto; isSingleLine = true; textSize = 16f; setTextColor(pal.text); setHintTextColor(pal.text2); minHeight = a.dp(48); tag = "rename-field" })
    sheet.primary("Save") { sheet.dismiss(); act.renameCurve(curveId, field.text.toString().trim().ifEmpty { null }) }.tag = "rename-save"
    sheet.secondary("Cancel").tag = "cancel"
    return sheet
}

/**
 * Delete a curve, first confirm: "Delete this curve?" with the on-speaker wording when the curve (or one of its passes) is on the speaker; red Delete,
 * quiet Keep. A curve with refine passes gets a second confirm ([deletePassesSheet]) before anything is deleted.
 */
internal fun CurvesScreen.deleteCurveSheet(curveId: String): Sheet {
    val passes = session.passesOf(curveId)
    val on = session.appliedNodeId
    val onSpeaker = on == curveId || passes.any { it.id == on }
    val sheet = ui.sheet().title("Delete this curve?")
        .text(if (onSpeaker) "This curve is applied; deleting it does not change the speaker. This can't be undone." else "This can't be undone. The speaker's EQ is not changed.")
    sheet.root.tag = "sheet-delete-curve"
    sheet.danger("Delete") {
        sheet.dismiss()
        if (passes.isEmpty()) act.deleteCurve(curveId) else lastSheet = deletePassesSheet(curveId).show()
    }.tag = "delete"
    sheet.secondary("Keep").tag = "keep"
    return sheet
}

/** The second confirm for a curve with refine passes: names them with their times; red "Delete curve and N passes", quiet Keep. */
internal fun CurvesScreen.deletePassesSheet(curveId: String): Sheet {
    val passes = session.passesOf(curveId)
    val name = session.curve(curveId)?.let { curveName(it) } ?: curveId
    val n = passes.size
    val sheet = ui.sheet().title("Delete its refine ${if (n == 1) "pass" else "passes"} too?")
        .text("$name has ${Fmt.count(n, "refine pass", "refine passes")} (measured ${passes.joinToString(", ") { FitText.timeShort(it.atMs) }}). Deleting the curve deletes ${if (n == 1) "it and its measurement" else "them and their measurements"} too.")
    sheet.root.tag = "sheet-delete-passes"
    sheet.danger("Delete curve and ${Fmt.count(n, "refine pass", "refine passes")}") { sheet.dismiss(); act.deleteCurve(curveId) }.tag = "delete-all"
    sheet.secondary("Keep").tag = "keep"
    return sheet
}

/** Delete the newest refine pass: one confirm (on-speaker wording when it is on the speaker). */
internal fun CurvesScreen.deletePassSheet(passId: String): Sheet {
    val p = session.pass(passId)!!
    val onSpeaker = session.appliedNodeId == passId
    val sheet = ui.sheet().title("Delete this refine pass?")
        .text((if (onSpeaker) "This refine pass is applied; deleting it does not change the speaker. " else "") +
            "Its measurement (${FitText.timeShort(p.atMs)}) and its fits are deleted. This can't be undone." + if (onSpeaker) "" else " The speaker's EQ is not changed.")
    sheet.root.tag = "sheet-delete-pass"
    sheet.danger("Delete refine pass") { sheet.dismiss(); act.deletePass(passId) }.tag = "delete"
    sheet.secondary("Keep").tag = "keep"
    return sheet
}

/** The full filters-vs-error table; tapping a row picks exactly that many filters ("picked from the table"). */
internal fun CurvesScreen.countsSheet(nodeId: String): Sheet {
    val sheet = ui.sheet().title("All filter counts").text("Tap a row to use exactly that many filters. Each row is the lowest error found with that many filters; more filters help less and less.")
    sheet.root.tag = "sheet-counts"
    val (r, o) = outcomeOf(nodeId) ?: return sheet
    val table = r.searchTable
    val choice = FitChoices.toggle(r)
    val t = into(sheet.body) { ui.table() }
    t.tag = "counts-table"
    t.set(listOf("Filters", "Average error (dB)", "Highest leftover peak (dB)"),
        table.map { row -> listOf(row.n.toString(), Fmt.db(row.rmsDb), Fmt.dbSigned(row.maxDb)) },
        numeric = setOf(0, 1, 2), highlight = table.indices.filter { table[it].n == o.bands.size }.toSet(),
        onRow = { i ->
            val n = table[i].n
            val pick = choice.firstOrNull { it.bands.size == n } ?: r.picks[n]
            if (pick != null) { sheet.dismiss(); act.chooseOption(nodeId, pick.option) }
        })
    sheet.secondary("Close").tag = "close"
    return sheet
}

@Suppress("unused") private val keepImport = SessionMath.OPTION_ACCURATE
