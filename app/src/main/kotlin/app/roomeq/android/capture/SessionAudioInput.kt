package app.roomeq.android.capture

import android.content.Context
import android.media.AudioDeviceInfo
import app.roomeq.android.engine.AudioInput
import app.roomeq.android.engine.InputDeviceId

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
    companion object {
        fun idOf(d: AudioDeviceInfo) = InputDeviceId(d.id, d.productName.toString(), AudioInputs.typeName(d), AudioInputs.isUsb(d))
    }

    override fun blockTimeNanos(): Long = capture.lastReadNanos
    /**
     * The input the audio is routed from. The system's own routing answer wins; when it gives none, the requested input counts only if the
     * system accepted it as the preferred one. Anything else is null (the level match then refuses).
     */
    override val device: InputDeviceId? get() {
        val d = capture.routedDevice ?: capture.requestedDevice?.takeIf { capture.preferredAccepted } ?: return null
        return idOf(d)
    }

    override val readErrors: Int get() = capture.readErrors
    override val captureThreadText: String? get() = capture.threadText
}
