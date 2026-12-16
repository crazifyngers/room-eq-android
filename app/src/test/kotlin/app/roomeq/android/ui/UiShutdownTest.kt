package app.roomeq.android.ui

import android.content.Intent
import android.os.Looper
import app.roomeq.android.HomeActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/**
 * A [Ui] that was shut down (its screen was destroyed) is not touched by anything a worker thread does afterwards: a job that
 * finishes later reports nothing, and no post or toast reaches the main looper. Without this a late job ran its UI callback inside
 * the next test's Robolectric setup, before the Android environment existed, and crashed that test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UiShutdownTest {
    private var controller: ActivityController<HomeActivity>? = null

    @After fun down() { controller?.let { c -> runCatching { c.pause().stop() }; c.destroy() }; ShadowToast.reset() }

    private fun screen(): Ui {
        val i = Intent(RuntimeEnvironment.getApplication(), HomeActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true)
        val c = Robolectric.buildActivity(HomeActivity::class.java, i); controller = c
        return Ui(c.setup().get())
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    /** The Ui's one worker thread; a test needs to know when a job has really ended, and the executor is private. */
    private fun workerOf(ui: Ui): ExecutorService {
        val f = Ui::class.java.getDeclaredField("worker"); f.isAccessible = true
        return f.get(ui) as ExecutorService
    }

    @Test fun `a job that finishes after shutdown reports nothing and leaves the banner alone`() {
        val ui = screen()
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        var shown = 0; var failed = 0
        ui.run<Unit>("Reading Speaker", work = {
            started.countDown()
            // shutdown interrupts the worker; the job ignores that and ends normally, as one that was already past its last check would
            try { release.await() } catch (_: InterruptedException) { }
        }, failed = { failed++ }) { shown++ }
        settle()
        assertEquals("Reading Speaker…", ui.banner.text.toString())
        assertTrue(started.await(10, TimeUnit.SECONDS))

        ui.shutdown()
        release.countDown()
        // the worker has ended the job and run everything after it (the point where the report is posted), so idling the main looper now
        // would run that report if it had been posted
        assertTrue(workerOf(ui).awaitTermination(10, TimeUnit.SECONDS))
        settle()

        assertEquals(0, shown)
        assertEquals(0, failed)
        assertEquals("Reading Speaker…", ui.banner.text.toString())   // a reported success would have cleared it
    }

    @Test fun `no toast and no post reaches the main thread after shutdown, and both do before it`() {
        val ui = screen()
        var ran = 0
        ShadowToast.reset()
        ui.post { ran++ }; ui.toast("Before")
        settle()
        assertEquals(1, ran)
        assertEquals("Before", ShadowToast.getTextOfLatestToast())

        ShadowToast.reset()
        ui.shutdown()
        ui.post { ran++ }; ui.toast("After")
        settle()
        assertEquals(1, ran)
        assertNull(ShadowToast.getLatestToast())
    }

    @Test fun `a post made before shutdown but not yet run is dropped when it comes up`() {
        val ui = screen()
        var ran = 0
        ui.post { ran++ }
        ui.shutdown()
        settle()
        assertEquals(0, ran)
    }
}
