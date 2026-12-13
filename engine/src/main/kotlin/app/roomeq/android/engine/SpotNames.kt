package app.roomeq.android.engine

/**
 * The stored name of the main spot ("Spot 1 (main spot)") and the legacy form older saved sessions and exports hold
 * ("Spot 1 (MLP)"). New names carry [MAIN_SUFFIX]; [plain] and [isMain] read both, so a session saved before the
 * rename still opens and shows the same words as a new one.
 */
object SpotNames {
    const val MAIN_SUFFIX = " (main spot)"
    private const val LEGACY_SUFFIX = " (MLP)"

    /** The name without the main-spot marker: "Spot 1". */
    fun plain(name: String): String = name.replace(MAIN_SUFFIX, "").replace(LEGACY_SUFFIX, "")

    /** True when the stored name carries the main-spot marker, new or legacy. */
    fun isMain(name: String): Boolean = name.contains(MAIN_SUFFIX) || name.contains(LEGACY_SUFFIX)
}
