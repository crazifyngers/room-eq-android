package app.roomeq.android

import android.content.SharedPreferences
import app.roomeq.android.engine.ChoiceStore

/** The last choice of the fit screen, kept in the app's preferences (a picked row is never stored; see FitChoiceState). */
class PrefsChoiceStore(private val prefs: SharedPreferences) : ChoiceStore {
    override var key: String?
        get() = prefs.getString("fit_choice", null)
        set(v) { prefs.edit().putString("fit_choice", v).apply() }
}
