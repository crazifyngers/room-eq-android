package app.roomeq.android.capture

import android.content.Context
import android.media.AudioDeviceInfo
import app.roomeq.android.engine.AudioInput

/**
 * Keeps one AudioRecord open for the whole session (fixed source, rate and gain between positions, as averaging needs),
 * and routes its blocks to whichever engine step is recording.
 */
class SessionAudioInput(ctx: Context) : AudioInput {
    @Volatile private var sink: ((FloatArray, Int) -> Unit)? = null
    private val capture = MicCapture(ctx) { b, n -> sink?.invoke(b, n) }

    /** Opens the device; false with [error] set when no configuration worked. */
    fun open(device: AudioDeviceInfo?): Boolean = capture.start(device)
    fun close() { sink = null; capture.stop() }
    val info: CaptureInfo? get() = capture.info
    val error: String? get() = capture.error
    val isOpen: Boolean get() = capture.isRunning
    val liveRmsDb: Double get() = capture.rmsDb
    val livePeak: Double get() = capture.peak

    override val sampleRate: Int get() = capture.info?.deliveredRate ?: 0
    override fun start(sink: (FloatArray, Int) -> Unit) {
        check(capture.isRunning) { "microphone is not open" }
        this.sink = sink
    }
    override fun stop() { sink = null }

    // v0.3.1: the capture-gap check and the session log's "perf:" line
    override fun blockTimeNanos(): Long = capture.lastReadNanos
    override val readErrors: Int get() = capture.readErrors
    override val captureThreadText: String? get() = capture.threadText
}
