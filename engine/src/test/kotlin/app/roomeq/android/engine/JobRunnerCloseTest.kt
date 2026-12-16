package app.roomeq.android.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A screen that is gone must not be touched by a job that was still running when it went: the job's report to the UI thread is not
 * posted, and one that was already queued there is dropped. (The late report of a measurement that outlived its test once ran inside
 * the next test's Robolectric setup and crashed it.)
 */
class JobRunnerCloseTest {
    private val log = EventLog()

    @Test fun aJobThatFinishesAfterCloseReportsNothingToTheUiThread() {
        val worker = ArrayList<Runnable>()
        val posted = ArrayList<() -> Unit>()
        val runner = JobRunner(log, { worker += it }) { posted += it }
        var called = 0
        assertTrue(runner.run<Unit>("Measuring Spot 1", { throw IllegalStateException("the connection was closed") }, onSuccess = { called++ }, onFailure = { called++ }))
        runner.close()
        worker.single().run()   // the job ends now, after the screen is gone
        assertEquals(0, posted.size, "nothing is posted to the UI thread")
        assertEquals(0, called)
        assertNotNull(log.lastError, "the failure is still in the session log")
        assertTrue(log.lastError!!.contains("Measuring Spot 1: IllegalStateException: the connection was closed"), log.lastError!!)
    }

    @Test fun aReportThatWasAlreadyQueuedIsDroppedWhenItsTurnComes() {
        val posted = ArrayList<() -> Unit>()
        val runner = JobRunner(log, { it.run() }) { posted += it }
        var called = 0
        runner.run("Reading Speaker", { 42 }, onSuccess = { called++ }, onFailure = { called++ })
        assertEquals(1, posted.size)
        runner.close()
        posted.single()()   // the UI thread gets to it after the screen was destroyed
        assertEquals(0, called)
    }

    @Test fun beforeCloseTheReportIsDeliveredAsAlways() {
        val posted = ArrayList<() -> Unit>()
        val runner = JobRunner(log, { it.run() }) { posted += it }
        var got = 0
        runner.run("Reading Speaker", { 42 }, onSuccess = { got = it }, onFailure = { })
        posted.single()()
        assertEquals(42, got)
        assertFalse(runner.busy)
    }

    @Test fun aClosedRunnerStartsNothing() {
        var ran = false
        val runner = JobRunner(log, { it.run() }) { it() }
        runner.close()
        assertFalse(runner.run("Reading Speaker", { ran = true }, onSuccess = { }, onFailure = { }))
        assertFalse(ran)
    }
}
