package app.roomeq.android.ui

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.widget.EditText
import android.widget.FrameLayout
import app.roomeq.android.HomeActivity
import app.roomeq.android.SessionActivity
import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.engine.SavedSession
import app.roomeq.android.engine.curveOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Where the fit defaults (Settings › New curves start with) are used: a new curve's fit settings start from the saved fit defaults, a new
 * session starts with the saved distortion limits while a session already measured keeps its own, and the two Settings editors call back
 * after a save (saving the built-in values forgets the saved set). Real SessionActivity in preview mode; nothing reaches Music Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-notnight-420dpi")
class FitDefaultsUseTest {
    private val controllers = ArrayList<ActivityController<*>>()
    private val app get() = RuntimeEnvironment.getApplication()
    private val store get() = DefaultsStore.of(app)
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()
    private fun content(a: Activity): FrameLayout = a.findViewById(android.R.id.content)
    private fun tapIn(a: Activity, tag: String) { ShotKit.tagged(content(a), tag).performClick(); settle() }

    @After fun done() { controllers.forEach { runCatching { it.pause().stop().destroy() } }; controllers.clear(); store.clear() }

    private fun live(): SessionActivity {
        val i = Intent(app, SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("player_id", "player_a").putExtra("name", "Speaker A")
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { settle() }
    }

    private fun saved(s: SavedSession, out: Map<String, app.roomeq.android.engine.FitOutcome>): SessionActivity {
        val i = Intent(app, SessionActivity::class.java).putExtra(HomeActivity.EXTRA_PREVIEW, true).putExtra("id", s.id)
        val c = Robolectric.buildActivity(SessionActivity::class.java, i); controllers += c
        return c.setup().get().also { it.previewSaved(s, out); settle() }
    }

    @Test fun `a new curve starts from the saved fit defaults`() {
        val custom = FitDefaults.BUILT_IN.copy(maxFilters = 14, flatnessDb = 2.0, maxBoostDb = 4.5, combineMode = CombineMode.ROOM, allowLowShelf = false, fitTimeLimitSec = 90)
        store.saveFit(custom)
        assertTrue(store.hasFit); assertEquals(custom, store.fit())
        val (s, out) = Fake.savedSession()
        val before = s.curves.associate { it.id to it.settings }
        val a = saved(s, out)
        a.showScreen("eq"); a.curvesScreen.showAddCurve(); settle(); tapIn(a, "opt-B&K"); tapIn(a, "add-curve-confirm")
        val id = a.curvesScreen.openNodeId!!
        val st = a.sessionRecord!!.curveOf(id)!!.settings
        assertEquals("every fit setting comes from the saved defaults", custom, FitDefaults.of(st))
        assertEquals(14, st.maxFilters)
        assertTrue("the target is the one picked", st.target.name.contains("B&K"))
        assertEquals("the measurement's own settings are kept", s.settings.mode, st.mode)
        assertEquals("the curves there before keep their settings", before, a.sessionRecord!!.curves.filter { it.id in before }.associate { it.id to it.settings })
    }

    @Test fun `with nothing saved a new curve starts from the built-in values`() {
        assertFalse(store.hasFit)
        val (s, out) = Fake.savedSession()
        val a = saved(s, out)
        a.showScreen("eq"); a.curvesScreen.showAddCurve(); settle(); tapIn(a, "opt-B&K"); tapIn(a, "add-curve-confirm")
        assertEquals(FitDefaults.BUILT_IN, FitDefaults.of(a.sessionRecord!!.curveOf(a.curvesScreen.openNodeId!!)!!.settings))
    }

    @Test fun `a new session starts with the saved distortion limits, a session already measured keeps its own`() {
        val lim = DistortionDefaults(5.0, 2.0, 1.0)
        assertFalse("the test limits differ from the built-in ones", lim == DistortionDefaults.BUILT_IN)
        store.saveDistortion(lim)
        // a new session: nothing measured yet, so its settings start from the defaults
        val a = live(); a.showScreen("measure"); settle()
        val fresh = a.readSettings()!!
        assertEquals(lim, DistortionDefaults.of(fresh))
        // a saved session keeps the limits it was measured with
        val (s, out) = Fake.savedSession()
        val own = DistortionDefaults.of(s.settings)
        assertFalse("precondition: the session's own limits differ from the saved defaults", own == lim)
        val b = saved(s, out)
        assertEquals(own, DistortionDefaults.of(b.readSettings()!!))
    }

    @Test fun `the Settings editors call back after a save, and saving the built-in values forgets the saved set`() {
        val a = Robolectric.buildActivity(Activity::class.java).also { controllers += it }.setup().get()
        val ui = Ui(a)
        var saves = 0
        // fit defaults: one more filter, Save
        var form = DefaultsEntry.openFitDefaults(a, ui) { saves++ }; settle()
        assertTrue(form.sheet.isShowing)
        ShotKit.find(form.sheet) { it.contentDescription?.toString() == "Increase Max filters" }!!.performClick()
        tapIn(a, "defaults-save")
        assertEquals(1, saves); assertFalse(form.sheet.isShowing)
        assertTrue(store.hasFit); assertEquals(FitDefaults.BUILT_IN.maxFilters + 1, store.fit().maxFilters)
        assertEquals(FitSettingsForm.summary(store.fit().applyTo(FitDefaults.BASE), stereo = false, isPass = false), DefaultsEntry.fitDefaultsLine(a))
        // Reset (the built-in values), Save: nothing saved any more
        form = DefaultsEntry.openFitDefaults(a, ui) { saves++ }; settle()
        assertEquals(FitDefaults.BUILT_IN.maxFilters + 1, form.settings.maxFilters)
        ShotKit.tagged(form.sheet, "fit-reset").performClick(); ShotKit.tagged(form.sheet, "defaults-save").performClick(); settle()
        assertEquals(2, saves); assertFalse(store.hasFit); assertEquals(DefaultsEntry.FIT_DEFAULTS_LINE, DefaultsEntry.fitDefaultsLine(a))
        // distortion limits: the same
        var dist = DefaultsEntry.openDistortionLimits(a, ui) { saves++ }; settle()
        (ShotKit.tagged(dist, "dist-0") as EditText).setText("4")
        ShotKit.tagged(dist, "dist-save").performClick(); settle()
        assertEquals(3, saves); assertTrue(store.hasDistortion); assertEquals(4.0, store.distortion().h2Pct, 0.0)
        dist = DefaultsEntry.openDistortionLimits(a, ui) { saves++ }; settle()
        assertNotNull(ShotKit.tagged(dist, "dist-reset")); ShotKit.tagged(dist, "dist-reset").performClick(); ShotKit.tagged(dist, "dist-save").performClick(); settle()
        assertEquals(4, saves); assertFalse(store.hasDistortion); assertEquals(DefaultsEntry.DISTORTION_LIMITS_LINE, DefaultsEntry.distortionLimitsLine(a))
        // a refused value saves nothing and does not call back
        dist = DefaultsEntry.openDistortionLimits(a, ui) { saves++ }; settle()
        (ShotKit.tagged(dist, "dist-0") as EditText).setText("40"); ShotKit.tagged(dist, "dist-save").performClick(); settle()
        assertEquals(4, saves); assertTrue(dist.isShowing); assertFalse(store.hasDistortion)
    }
}
