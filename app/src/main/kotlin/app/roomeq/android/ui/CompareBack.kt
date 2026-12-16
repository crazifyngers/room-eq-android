package app.roomeq.android.ui

/**
 * What the back arrow of the Compare header (and the system back key: the same code) does on each Compare screen.
 * Plain JVM: the activity looks the [Target] up and acts on its [Action]; the table is tested without a device.
 */
object CompareBack {
    /** Where Compare was opened from (an intent extra): the main screen or a session. */
    const val ORIGIN_HOME = "home"
    const val ORIGIN_SESSION = "session"
    /** Opened from a speaker's page (Listen and compare). */
    const val ORIGIN_SPEAKER = "speaker"

    enum class Action {
        /** Close Compare; Android returns to the screen that opened it. */
        LEAVE,
        /** End the sighted A/B run: the speaker is put back and the level-match gain is off. */
        STOP_AB,
        /** Back to the hub of Compare. */
        TO_HUB,
        /** Ask before the blind test stops (the answers so far are kept). */
        ASK_STOP_BLIND,
        /** Ask before the level match stops (nothing is saved). */
        ASK_STOP_MATCH,
    }

    /** [description] is what a screen reader says for the arrow. */
    class Target(val action: Action, val description: String)

    /** [screen] is the activity's screen name (hub, match, ab, noMusic, blind, blindResult); [origin] the intent's origin extra (null: unknown). */
    fun target(screen: String, origin: String?): Target = when (screen) {
        "ab" -> Target(Action.STOP_AB, "Stop and restore")
        "noMusic" -> Target(Action.TO_HUB, "Back to Compare")
        "blind" -> Target(Action.ASK_STOP_BLIND, "Stop the test")
        "match" -> Target(Action.ASK_STOP_MATCH, "Stop the level match")
        "blindResult" -> Target(Action.TO_HUB, "Back to Compare")
        else -> Target(Action.LEAVE, when (origin) { ORIGIN_HOME -> "Back to Home"; ORIGIN_SESSION -> "Back to the session"; ORIGIN_SPEAKER -> "Back to the speaker"; else -> "Back" })
    }
}
