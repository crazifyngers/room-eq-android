package app.roomeq.android

import app.roomeq.android.core.loudness.AbxPlan
import app.roomeq.android.engine.ComparisonController
import app.roomeq.android.engine.ComparisonMode
import app.roomeq.android.engine.ComparisonOutcome
import app.roomeq.android.engine.ComparisonView
import app.roomeq.android.ma.PresetSetEntry

/**
 * What the Compare screen needs of a comparison run: [ComparisonController] in the app, a recording fake in the tests (the controller needs
 * a Music Assistant connection). Every call blocks (it talks to the speaker): the screen calls them from its worker thread.
 */
interface ComparisonRunner {
    fun start(playerId: String, presetA: PresetSetEntry, presetB: PresetSetEntry, mode: ComparisonMode, trials: Int = AbxPlan.DEFAULT_TRIALS)
    fun pressA()
    fun pressB()
    fun pressX()
    fun answer(xIsA: Boolean)
    /** Ends the run now: the speaker is put back, the gain is off, the record is made. */
    fun stop(): ComparisonOutcome?
    fun view(): ComparisonView
    /** The Play button: resumes the speaker's own queue (audible: only on the user's tap). */
    fun playMusic() {}
    /** Reads the speaker's queue again (the view's music follows). */
    fun refreshMusic() {}
    fun outcome(): ComparisonOutcome?
    /** Same as [stop] (the screen was left). */
    fun close()
}

class ControllerRunner(private val c: ComparisonController) : ComparisonRunner {
    override fun start(playerId: String, presetA: PresetSetEntry, presetB: PresetSetEntry, mode: ComparisonMode, trials: Int) = c.start(playerId, presetA, presetB, mode, trials)
    override fun pressA() = c.pressA()
    override fun pressB() = c.pressB()
    override fun pressX() = c.pressX()
    override fun answer(xIsA: Boolean) = c.answer(xIsA)
    override fun stop(): ComparisonOutcome? = c.stop()
    override fun view(): ComparisonView = c.view()
    override fun playMusic() = c.playMusic()
    override fun refreshMusic() { c.refreshMusic() }
    override fun outcome(): ComparisonOutcome? = c.outcome()
    override fun close() = c.close()
}
