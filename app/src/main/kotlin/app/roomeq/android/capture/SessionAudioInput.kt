package app.roomeq.android.capture

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import app.roomeq.android.engine.AudioInput
import app.roomeq.android.engine.InputDeviceId
import app.roomeq.android.engine.MicReopenException

/**
 * Keeps one AudioRecord open for the whole session (fixed source, rate and gain between positions, as averaging needs),
 * and routes its blocks to whichever engine step is recording.
 */
class SessionAudioInput(ctx: Context) : AudioInput {
    @Volatile private var sink: ((FloatArray, Int) -> Unit)? = null
    private val capture = MicCapture(ctx) { b, n -> sink?.invoke(b, n) }

    /** What was open before [release]: [reopen] wants the same again. */
    private class Held(val device: AudioDeviceInfo?, val rate: Int, val source: String, val encoding: String, val routed: InputDeviceId?)
    private var held: Held? = null
    /** What the last [open] got, until [close]: [recover] opens the chosen mic again in the same format. */
    private var opened: Held? = null
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** Opens the device; false with [error] set when no configuration worked. */
    @Synchronized fun open(device: AudioDeviceInfo?): Boolean {
        held = null
        val ok = capture.start(device)
        opened = capture.info?.takeIf { ok }?.let { Held(device, it.deliveredRate, it.requestedSource, it.encoding, null) }
        return ok
    }
    /** Closes for good: a [reopen] that comes after this (the screen was left during a wait) opens nothing. */
    @Synchronized fun close() { held = null; opened = null; sink = null; capture.stop() }

    @Synchronized override fun release() {
        val i = capture.info ?: return
        if (!capture.isRunning) return
        held = Held(capture.requestedDevice, i.deliveredRate, i.requestedSource, i.encoding, device)
        sink = null; capture.stop()
    }

    @Synchronized override fun reopen() {
        val was = held ?: return
        held = null
        val gone = "The microphone is not there any more after the wait. Plug it in, run the mic check and measure the spot again."
        // unplugged and plugged in again gives the same mic a new id
        val dev = was.device?.let { listedAgain(it) ?: throw MicReopenException(gone) }
        if (!capture.start(dev)) throw MicReopenException("The microphone could not be opened again after the wait. Check that it is plugged in and that no other app is using it, then measure the spot again.")
        val i = capture.info
        val routed = device
        val other = was.routed != null && routed != null && (was.routed.name != routed.name || was.routed.type != routed.type)
        if (i == null || i.deliveredRate != was.rate || i.requestedSource != was.source || i.encoding != was.encoding || other) {
            capture.stop()
            throw MicReopenException("The microphone came back differently after the wait (another input or recording format), so the repeat would not match the other sweeps. Run the mic check and measure the spot again.")
        }
    }
    /** [want] as the phone lists it now: the same id, else the same name and type under a new one; null when it is not there. */
    private fun listedAgain(want: AudioDeviceInfo): AudioDeviceInfo? {
        val now = AudioInputs.list(am)
        return now.firstOrNull { it.id == want.id && AudioInputs.key(it) == AudioInputs.key(want) }
            ?: now.firstOrNull { AudioInputs.key(it) == AudioInputs.key(want) }
    }

    @Synchronized override fun recover(): Boolean {
        val was = opened ?: return false
        if (held != null) return false   // closed for a wait: [reopen] brings it back
        val dev = listedAgain(was.device ?: return false) ?: return false
        sink = null; capture.stop()
        if (!capture.start(dev)) return false
        val i = capture.info
        if (i == null || i.deliveredRate != was.rate || i.requestedSource != was.source || i.encoding != was.encoding) { capture.stop(); return false }
        return true
    }

    val info: CaptureInfo? get() = capture.info
    /** The id of the input that was asked for at the last open (the tests read it). */
    internal val requestedDeviceId: Int? get() = capture.requestedDevice?.id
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

    override val chosen: InputDeviceId? get() = capture.requestedDevice?.let(::idOf)
    override val chosenConnected: Boolean get() {
        val want = capture.requestedDevice ?: return true
        return AudioInputs.list(am).any { it.id == want.id && AudioInputs.key(it) == AudioInputs.key(want) }
    }
    override val routed: InputDeviceId? get() = capture.routedDevice?.let(::idOf)

    override val readErrors: Int get() = capture.readErrors
    override val captureThreadText: String? get() = capture.threadText
}
