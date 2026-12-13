package app.roomeq.android.ui

import app.roomeq.android.ma.UndoResult

/**
 * What an undo came back with, the same on the start screen and in a session: done, nothing to undo, or (the one question) the speaker's
 * DSP changed after this app wrote it. The screens only differ in what they do on each outcome.
 */
object UndoFlow {
    const val CHANGED_TITLE = "Undo?"
    const val CHANGED_TEXT = "The speaker's DSP changed after this app applied its fit. Undo will replace those later changes with the settings from before Apply."
    const val CHANGED_OK = "Undo anyway"
    const val CHANGED_CANCEL = "Keep current settings"

    /**
     * [onLiveChanged] runs first with the short description (for a log line), then the question is asked; its "Undo anyway" calls
     * [undoForced], which runs the undo again with force.
     */
    fun handle(
        ui: Ui, res: UndoResult, undoForced: () -> Unit,
        onLiveChanged: (description: String) -> Unit = {}, onNothing: () -> Unit, onRestored: () -> Unit,
    ) {
        when (res) {
            is UndoResult.LiveChanged -> {
                onLiveChanged(res.description)
                ui.confirmOverwrite(CHANGED_TITLE, CHANGED_TEXT, ok = CHANGED_OK, cancel = CHANGED_CANCEL) { undoForced() }
            }
            is UndoResult.NothingToUndo -> onNothing()
            is UndoResult.Restored -> onRestored()
        }
    }
}
