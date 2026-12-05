package app.roomeq.android

import app.roomeq.android.engine.FitChoiceState
import app.roomeq.android.engine.SessionMath
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** v0.2.7: the last fit choice is kept in the app's preferences; the first default is the fewest-filters fit with the first peak limit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FitChoicePrefsTest {
    private fun prefs() = RuntimeEnvironment.getApplication().getSharedPreferences("roomeq-test", 0)

    @Test fun `first default, remembered across screens, a picked row is not kept`() {
        prefs().edit().clear().commit()
        assertEquals(SessionMath.OPTION_TIGHT, FitChoiceState(PrefsChoiceStore(prefs())).last())
        FitChoiceState(PrefsChoiceStore(prefs())).remember(SessionMath.OPTION_GOAL)
        assertEquals("a new screen starts on the last choice", SessionMath.OPTION_GOAL, FitChoiceState(PrefsChoiceStore(prefs())).last())
        FitChoiceState(PrefsChoiceStore(prefs())).remember(SessionMath.pickedKey(6))
        assertEquals(SessionMath.OPTION_GOAL, FitChoiceState(PrefsChoiceStore(prefs())).last())
        prefs().edit().putString("fit_choice", "best").commit()
        assertEquals("a stored v0.2.6 best reads as most accurate", SessionMath.OPTION_ACCURATE, FitChoiceState(PrefsChoiceStore(prefs())).last())
        prefs().edit().putString("fit_choice", "chosen").commit()
        assertEquals(SessionMath.OPTION_TIGHT, FitChoiceState(PrefsChoiceStore(prefs())).last())
    }
}
