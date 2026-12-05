package app.roomeq.android

import android.app.Application
import app.roomeq.android.engine.CrashStore

/** Installs the crash recorder before any screen exists, so the next launch can show what went wrong. */
class RoomEqApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppState.crashes(this).install()
    }
}
