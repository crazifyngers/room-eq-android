package app.roomeq.android.ui

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import app.roomeq.android.core.analysis.CombineMode
import app.roomeq.android.engine.MeasureKind
import app.roomeq.android.engine.SessionSettings
import app.roomeq.android.ui.kit.Stepper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The fit defaults store (ui/DefaultsStore.kt): round trip, built-ins, ranges (store and sheet), bad values, new keys, and the two editors. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DefaultsStoreTest {
    private val base = SessionSettings("player_a", "Speaker A")
    private val builtIn = FitDefaults.BUILT_IN
    private fun prefs() = RuntimeEnvironment.getApplication().getSharedPreferences("defaults-test", 0)
    private fun store() = DefaultsStore(prefs())

    @Before fun clean() {
        prefs().edit().clear().commit()
        RuntimeEnvironment.getApplication().getSharedPreferences(DefaultsStore.FILE, 0).edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun click(v: View) { v.performClick(); idle() }
    private fun activity(): Pair<Activity, FrameLayout> {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        a.setContentView(FrameLayout(a)); idle()
        return a to a.findViewById<FrameLayout>(android.R.id.content)
    }
    private fun tagged(root: View, tag: String) = ShotKit.tagged(root, tag)
    private fun stepper(root: View, rowTag: String) = ShotKit.find(tagged(root, rowTag)) { it is Stepper } as Stepper
    private fun defaultsForm(a: Activity, host: FrameLayout, onSubmit: (SessionSettings) -> Unit): FitSettingsForm {
        val f = FitSettingsForm(a, base, base, MeasureKind.RAW, stereo = true, sideLevel = null, mode = FitSheetMode.DEFAULTS,
            present = { it.showIn(host) }, onSubmit = onSubmit)
        f.sheet.showIn(host); idle()
        return f
    }

    private fun custom(goal: Double?, limit: Int?) = FitDefaults(
        maxFilters = 14, flatnessDb = 2.0, maxBoostDb = 5.0, combineMode = CombineMode.ROOM, allowLowShelf = false, allowHighShelf = false,
        mlpWeight = 2.5, alignLowHz = 100.0, alignHighHz = 6000.0, levelOffsetDb = 1.5, smoothingScale = 2.0, narrowBass = false,
        shelfMaxCutDb = 9.0, shelfMaxBoostDb = 4.0, peakAllowDb = 2.0, peakAllowGoalDb = goal, rmsToleranceDb = 0.5, fitTimeLimitSec = limit, matchSideLevels = true, maxCutDb = 8.0)

    @Test fun `round trip, every field different, nullable peak goal and time limit`() {
        val dist = DistortionDefaults(2.0, 0.8, 0.25)
        for ((goal, limit) in listOf(2.5 to 90, null to null, 2.5 to null, null to 90)) {
            prefs().edit().clear().commit()
            val d = custom(goal, limit)
            assertTrue("valid: ${d.problem()}", d.problem() == null)
            store().saveFit(d); store().saveDistortion(dist)
            assertEquals(d, store().fit())          // a new store on the same prefs
            assertEquals(dist, store().distortion())
            assertTrue(store().hasFit && store().hasDistortion)
        }
        store().saveFit(custom(2.5, 90)); store().clear()
        assertFalse(store().hasFit); assertEquals(builtIn, store().fit())
    }

    @Test fun `empty store gives the built-in values and changes nothing for existing users`() {
        val s = store(); val b = SessionSettings("", ""); val f = s.fit()
        assertEquals(builtIn, f); assertEquals(FitDefaults.of(b), f)
        assertEquals(10, f.maxFilters); assertEquals(1.5, f.flatnessDb, 0.0); assertEquals(3.0, f.maxBoostDb, 0.0)
        assertEquals(CombineMode.SEAT, f.combineMode); assertEquals(2.0, f.mlpWeight, 0.0)
        assertEquals(300.0, f.alignLowHz, 0.0); assertEquals(3000.0, f.alignHighHz, 0.0); assertEquals(0.0, f.levelOffsetDb, 0.0)
        assertEquals(1.0, f.smoothingScale, 0.0); assertTrue(f.allowLowShelf && f.allowHighShelf && f.narrowBass)
        assertEquals(15.0, f.shelfMaxCutDb, 0.0); assertEquals(3.0, f.shelfMaxBoostDb, 0.0); assertEquals(1.0, f.peakAllowDb, 0.0)
        assertNull(f.peakAllowGoalDb); assertEquals(0.3, f.rmsToleranceDb, 0.0); assertNull(f.fitTimeLimitSec); assertFalse(f.matchSideLevels)
        assertEquals(15.0, f.maxCutDb, 0.0)
        assertEquals(DistortionDefaults(3.0, 1.0, 0.5), s.distortion())
        assertFalse(s.hasFit); assertFalse(s.hasDistortion)
        assertEquals(b, f.applyTo(b)); assertEquals(b, s.distortion().applyTo(b))
        val named = SessionSettings("player_a", "Speaker A"); assertEquals(named, f.applyTo(named))
    }

    private fun ok(d: FitDefaults) = assertNull(d.problem(), d.problem())
    private fun bad(d: FitDefaults) = assertNotNull("should be invalid: $d", d.problem())

    @Test fun `limits are the ranges SessionSettings enforces`() {
        val b = builtIn
        fun both(good: List<FitDefaults>, wrong: List<FitDefaults>) { good.forEach { ok(it) }; wrong.forEach { bad(it) } }
        both(listOf(b.copy(maxFilters = 1), b.copy(maxFilters = 20)), listOf(b.copy(maxFilters = 0), b.copy(maxFilters = 21)))
        both(listOf(b.copy(flatnessDb = 0.5), b.copy(flatnessDb = 3.0)), listOf(b.copy(flatnessDb = 0.4), b.copy(flatnessDb = 3.1)))
        both(listOf(b.copy(mlpWeight = 1.0), b.copy(mlpWeight = 3.0)), listOf(b.copy(mlpWeight = 0.9), b.copy(mlpWeight = 3.1)))
        both(listOf(b.copy(levelOffsetDb = -12.0), b.copy(levelOffsetDb = 12.0)), listOf(b.copy(levelOffsetDb = -12.1), b.copy(levelOffsetDb = 12.1)))
        both(listOf(b.copy(shelfMaxCutDb = 0.0), b.copy(shelfMaxCutDb = 15.0)), listOf(b.copy(shelfMaxCutDb = -0.1), b.copy(shelfMaxCutDb = 15.1)))
        both(listOf(b.copy(rmsToleranceDb = 0.0), b.copy(rmsToleranceDb = 1.0)), listOf(b.copy(rmsToleranceDb = -0.1), b.copy(rmsToleranceDb = 1.1)))
        both(listOf(b.copy(peakAllowDb = 0.0), b.copy(peakAllowDb = 6.0), b.copy(peakAllowGoalDb = 6.0)),
            listOf(b.copy(peakAllowDb = 6.1), b.copy(peakAllowGoalDb = 6.1), b.copy(peakAllowGoalDb = -0.1)))
        both(listOf(b.copy(fitTimeLimitSec = 5), b.copy(fitTimeLimitSec = 3600), b.copy(fitTimeLimitSec = null)), listOf(b.copy(fitTimeLimitSec = 4), b.copy(fitTimeLimitSec = 3601)))
        both(listOf(b.copy(alignLowHz = 20.0), b.copy(alignHighHz = 20000.0), b.copy(alignLowHz = 1000.0, alignHighHz = 1500.0)),
            listOf(b.copy(alignLowHz = 19.0), b.copy(alignHighHz = 20001.0), b.copy(alignLowHz = 1000.0, alignHighHz = 1499.0)))
        both(listOf(b.copy(maxCutDb = 1.0), b.copy(maxCutDb = 15.0)), listOf(b.copy(maxCutDb = 0.9), b.copy(maxCutDb = 15.1)))
        assertEquals(1.0, FitLimits.MIN_MAX_CUT_DB, 0.0); assertEquals(15.0, FitLimits.MAX_MAX_CUT_DB, 0.0)
        for (v in listOf(0.1, 30.0)) assertNull(DistortionDefaults(v, v, v).problem())
        for (v in listOf(0.09, 30.1)) for (d in listOf(DistortionDefaults(v, 1.0, 0.5), DistortionDefaults(3.0, v, 0.5), DistortionDefaults(3.0, 1.0, v))) assertNotNull(d.problem())
        // the sheet's constants are those same ranges
        assertEquals(1, FitLimits.MIN_FILTERS); assertEquals(20, FitLimits.MAX_FILTERS)
        assertEquals(0.5, FitLimits.MIN_FLATNESS_DB, 0.0); assertEquals(3.0, FitLimits.MAX_FLATNESS_DB, 0.0)
        assertEquals(1.0, FitLimits.MIN_MLP_WEIGHT, 0.0); assertEquals(3.0, FitLimits.MAX_MLP_WEIGHT, 0.0)
        assertEquals(20.0, FitLimits.MIN_ALIGN_HZ, 0.0); assertEquals(20000.0, FitLimits.MAX_ALIGN_HZ, 0.0); assertEquals(1.5, FitLimits.MIN_ALIGN_RATIO, 0.0)
        assertEquals(-12.0, FitLimits.MIN_OFFSET_DB, 0.0); assertEquals(12.0, FitLimits.MAX_OFFSET_DB, 0.0)
        assertEquals(15.0, FitLimits.MAX_SHELF_CUT_DB, 0.0); assertEquals(1.0, FitLimits.MAX_TOLERANCE_DB, 0.0); assertEquals(6.0, FitLimits.MAX_PEAK_ALLOW_DB, 0.0)
        assertEquals(5, FitLimits.MIN_TIME_LIMIT_S); assertEquals(3600, FitLimits.MAX_TIME_LIMIT_S)
        assertEquals(0.1, FitLimits.MIN_DIST_PCT, 0.0); assertEquals(30.0, FitLimits.MAX_DIST_PCT, 0.0)
    }

    @Test fun `the sheet steppers stop at the same limits`() {
        val (a, host) = activity(); val f = defaultsForm(a, host) {}
        fun walk(row: String, min: Double, max: Double, read: (SessionSettings) -> Double) {
            val st = stepper(host, row)
            repeat(30) { click(st.plus) }
            assertEquals("$row max", max, read(f.settings), 1e-9); assertFalse("$row + disabled", st.plus.isEnabled)
            repeat(30) { click(st.minus) }
            assertEquals("$row min", min, read(f.settings), 1e-9); assertFalse("$row − disabled", st.minus.isEnabled)
            assertTrue(st.plus.isEnabled)
        }
        walk("set-max-filters", FitLimits.MIN_FILTERS.toDouble(), FitLimits.MAX_FILTERS.toDouble()) { it.maxFilters.toDouble() }
        walk("set-flatness", FitLimits.MIN_FLATNESS_DB, FitLimits.MAX_FLATNESS_DB) { it.flatnessDb }
        walk("set-max-boost", FitLimits.MAX_BOOST_STEPPER_MIN_DB, FitLimits.MAX_BOOST_STEPPER_MAX_DB) { it.maxBoostDb }
        walk("set-max-cut", FitLimits.MIN_MAX_CUT_DB, FitLimits.MAX_MAX_CUT_DB) { it.maxCutDb }
        assertEquals("Increase Max filters", stepper(host, "set-max-filters").plus.contentDescription)
        assertNull(FitDefaults.of(f.settings).problem())
    }

    @Test fun `a bad stored value falls back to the built-in one`() {
        prefs().edit().putString(DefaultsStore.K_FLATNESS, "not a number").putString(DefaultsStore.K_MAX_FILTERS, "oops").putString(DefaultsStore.K_H2, "x").commit()
        assertEquals(1.5, store().fit().flatnessDb, 0.0); assertEquals(10, store().fit().maxFilters)
        assertEquals(builtIn, store().fit()); assertEquals(DistortionDefaults.BUILT_IN, store().distortion())
        prefs().edit().clear().putString(DefaultsStore.K_FLATNESS, "2.0").commit()
        assertEquals("one good key is still used", builtIn.copy(flatnessDb = 2.0), store().fit())
        prefs().edit().clear().putString(DefaultsStore.K_ALIGN_LOW, "2500").putString(DefaultsStore.K_ALIGN_HIGH, "3000").putString(DefaultsStore.K_FLATNESS, "2.0").commit()
        assertEquals("invalid as a whole: the built-in set", builtIn, store().fit())
        prefs().edit().clear().putString(DefaultsStore.K_H2, "40").commit()
        assertEquals(DistortionDefaults.BUILT_IN, store().distortion())
    }

    @Test fun `saving an invalid value throws and saves nothing`() {
        for (d in listOf(builtIn.copy(maxFilters = 21), builtIn.copy(alignLowHz = 2500.0), custom(7.0, 90))) {
            try { store().saveFit(d); fail("expected IllegalArgumentException for $d") } catch (_: IllegalArgumentException) {}
        }
        for (d in listOf(DistortionDefaults(40.0, 1.0, 0.5), DistortionDefaults(3.0, 0.05, 0.5))) {
            try { store().saveDistortion(d); fail("expected IllegalArgumentException for $d") } catch (_: IllegalArgumentException) {}
        }
        assertFalse(store().hasFit); assertFalse(store().hasDistortion); assertTrue(prefs().all.isEmpty())
    }

    @Test fun `keys and file are new`() {
        for (k in DefaultsStore.FIT_KEYS + DefaultsStore.DIST_KEYS) assertTrue(k, k.startsWith("default."))
        assertEquals(DefaultsStore.FIT_KEYS.size + DefaultsStore.DIST_KEYS.size, (DefaultsStore.FIT_KEYS + DefaultsStore.DIST_KEYS).toSet().size)
        assertFalse(DefaultsStore.FILE in listOf("roomeq", "compare", "cal", "fingerprints", "snapshots", "secure"))
    }

    @Test fun `the defaults sheet saves and resets`() {
        val (a, host) = activity(); val store = store()
        val f = defaultsForm(a, host) { store.saveFit(FitDefaults.of(it)) }
        repeat(2) { click(stepper(host, "set-max-filters").plus) }
        assertFalse(store.hasFit)
        click(tagged(host, "defaults-save"))
        assertEquals(12, store.fit().maxFilters); assertTrue(store.hasFit)
        click(tagged(host, "fit-reset"))
        assertEquals(builtIn, FitDefaults.of(f.settings))
        assertEquals("10", (tagged(host, "set-max-filters-value") as TextView).text.toString())
    }

    @Test fun `Settings entry points save through the real store`() {
        val (a, host) = activity()
        val f = DefaultsEntry.openFitDefaults(a, Ui(a)); idle()
        repeat(2) { click(stepper(host, "set-max-filters").plus) }
        click(tagged(host, "defaults-save"))
        assertEquals(12, DefaultsStore.of(a).fit().maxFilters); assertFalse("sheet closed", f.sheet.isShowing)

        val sheet = DefaultsEntry.openDistortionLimits(a, Ui(a)); idle()
        assertEquals("3", (tagged(sheet, "dist-0") as EditText).text.toString())
        (tagged(sheet, "dist-0") as EditText).setText("40"); click(tagged(sheet, "dist-save"))
        assertEquals(View.VISIBLE, tagged(sheet, "dist-error").visibility)
        assertTrue((tagged(sheet, "dist-error") as TextView).text.isNotBlank()); assertFalse(DefaultsStore.of(a).hasDistortion); assertTrue(sheet.isShowing)
        (tagged(sheet, "dist-0") as EditText).setText("2.5"); click(tagged(sheet, "dist-save"))
        assertEquals(DistortionDefaults(2.5, 1.0, 0.5), DefaultsStore.of(a).distortion()); assertFalse(sheet.isShowing)
    }
}
