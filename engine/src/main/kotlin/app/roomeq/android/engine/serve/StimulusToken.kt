package app.roomeq.android.engine.serve

/** Size of the per-run random path token of [StimulusServer] (`/s/<token>/`), shared with the heap-dump scrubber that looks for it. */
object StimulusToken {
    /** Random bytes in the token (128 bits). */
    const val BYTES = 16
    /** Characters of the token (lowercase hex). */
    const val HEX_CHARS = BYTES * 2
}
