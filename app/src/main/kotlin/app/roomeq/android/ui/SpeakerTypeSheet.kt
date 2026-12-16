package app.roomeq.android.ui

import app.roomeq.android.AppState
import app.roomeq.android.engine.ChannelPlan
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.SpeakerLayout
import app.roomeq.android.ui.kit.BottomSheetView
import app.roomeq.android.ui.kit.KitButton
import app.roomeq.android.ui.kit.OptionCard

/**
 * "Speaker type": one speaker, or a left and right pair (remembered per speaker). The same sheet on the speaker page (⋯) and on the session's
 * Before you measure checklist; [build] returns it unshown, and its onPicked runs after the answer is stored.
 */
internal object SpeakerTypeSheet {
    fun build(ui: Ui, playerId: String, speaker: String, log: EventLog, onPicked: (String) -> Unit): Sheet {
        val sh = ui.sheet().title("Speaker type").text(ChannelPlan.LAYOUT_QUESTION + " Music Assistant sends stereo to it; this is remembered for $speaker.")
        sh.root.tag = "sheet-layout"
        var pick = AppState.speakerLayouts.get(playerId)
        lateinit var done: android.widget.Button
        fun draw() {
            sh.body.removeAllViews()
            sh.option("Left and right pair", "Two drivers or boxes that play different sides.", on = pick == SpeakerLayout.TWO_SIDES, tag = "layout-pair") { pick = SpeakerLayout.TWO_SIDES; draw() }
            sh.option("One speaker", "One box; both channels play the same thing (most single smart speakers).", on = pick == SpeakerLayout.ONE, tag = "layout-one") { pick = SpeakerLayout.ONE; draw() }
            done.isEnabled = pick != null
        }
        done = sh.primary("Done", enabled = pick != null) {
            pick?.let { AppState.speakerLayouts.put(playerId, it); log.add("Speaker type: ${if (it == SpeakerLayout.ONE) "one speaker" else "left and right pair"} (remembered for $speaker)"); onPicked(it) }
            sh.dismiss()
        }.also { it.tag = "done" }
        draw()
        return sh
    }

    /**
     * The same question as a [BottomSheetView] (the speaker page's ⋯ menu): two option cards and a filled Done that stays off until one is
     * picked. Returned unshown; the caller shows it with `showIn`. [onPicked] runs after the answer is stored. [build] stays for the
     * session's checklist, which still shows the older sheet.
     */
    fun buildView(ctx: android.content.Context, playerId: String, speaker: String, log: EventLog, onPicked: (String) -> Unit): BottomSheetView {
        val sh = BottomSheetView(ctx, "Speaker type", ChannelPlan.LAYOUT_QUESTION + " Music Assistant sends stereo to it; this is remembered for $speaker.")
        sh.tag = "sheet-layout"
        var pick = AppState.speakerLayouts.get(playerId)
        val done: KitButton = sh.bar.primary("Done") {
            pick?.let { AppState.speakerLayouts.put(playerId, it); log.add("Speaker type: ${if (it == SpeakerLayout.ONE) "one speaker" else "left and right pair"} (remembered for $speaker)"); onPicked(it) }
            sh.dismiss()
        }
        done.tag = "done"
        lateinit var pair: OptionCard
        lateinit var one: OptionCard
        fun sync() { pair.setPicked(pick == SpeakerLayout.TWO_SIDES); one.setPicked(pick == SpeakerLayout.ONE); done.isEnabled = pick != null }
        pair = OptionCard(ctx, "Left and right pair", "Two drivers or boxes that play different sides.", pick == SpeakerLayout.TWO_SIDES) { pick = SpeakerLayout.TWO_SIDES; sync() }
        pair.tag = "layout-pair"
        one = OptionCard(ctx, "One speaker", "One box; both channels play the same thing (most single smart speakers).", pick == SpeakerLayout.ONE) { pick = SpeakerLayout.ONE; sync() }
        one.tag = "layout-one"
        sh.add(pair, 6)
        sh.add(one, 10)
        sync()
        return sh
    }
}
