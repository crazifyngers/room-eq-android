package app.roomeq.android.engine

/**
 * The start of each progress line the engine writes while it prepares the speaker. [MeasurementEngine] builds its lines from these
 * and [StepChecklist] reads them back, so the writer and the reader cannot drift apart.
 */
internal object PrepMessages {
    const val SWITCHED_OFF = "Switched this app's fit off on "
    const val NONE_ON = "No fit of this app is switched on for "
    const val IS_ON = "This app's fit is on for "
    const val BACK_ON = "Switched this app's fit back on for the refine"
    const val SWITCH_OFF_FAILED = "Switching this app's fit off failed ("
    const val PREPARING_FAILED = "Preparing failed ("
}
