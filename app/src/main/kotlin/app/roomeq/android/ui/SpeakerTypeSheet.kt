package app.roomeq.android.ui

import app.roomeq.android.AppState
import app.roomeq.android.engine.ChannelPlan
import app.roomeq.android.engine.EventLog
import app.roomeq.android.engine.SpeakerLayout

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
}
