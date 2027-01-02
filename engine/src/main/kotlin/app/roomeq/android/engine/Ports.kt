package app.roomeq.android.engine

import app.roomeq.android.ma.MaClient
import app.roomeq.android.ma.MaConnection

/** Microphone input. [start] delivers mono float blocks (-1..1) to [sink] on the capture thread until [stop]. */
interface AudioInput {
    /** Rate the input actually delivers (known after the device opened; checked before every measurement). */
    val sampleRate: Int
    fun start(sink: (FloatArray, Int) -> Unit)
    fun stop()

    /** Closes the microphone for a wait of unknown length (between two captures). [reopen] brings it back. */
    fun release() {}
    /**
     * Opens the microphone again after [release], as it was. Does nothing when nothing was released or the input was closed since.
     * @throws MicReopenException when it cannot be opened the same way.
     */
    fun reopen() {}

    /**
     * Monotonic time (ns) at which the block now being delivered to the sink was read from the microphone; called on the capture
     * thread from inside the sink. The capture-gap check ([CaptureHealth]) compares it with the sample count. A simulated input returns
     * its simulated time.
     */
    fun blockTimeNanos(): Long = System.nanoTime()

    /** Read errors the microphone reported since it was opened (the engine counts the ones during a capture). */
    val readErrors: Int get() = 0

    /** The capture thread's scheduling, for the session log ("mic-capture: audio priority, nice -19 (was 0)"); null if unknown. */
    val captureThreadText: String? get() = null

    /**
     * The input the phone is recording from right now (the device the audio is routed from), or null when the phone does not say.
     * The level match refuses to run unless this is the session's USB measurement microphone.
     */
    val device: InputDeviceId? get() = null

    /** The input that was asked for when the recording was opened, or null when none was (the phone picks): then nothing is compared. */
    val chosen: InputDeviceId? get() = null

    /** [chosen] is still listed under the id it was asked for with. */
    val chosenConnected: Boolean get() = true

    /**
     * The phone's own answer to what it records from, or null when it gives none. Unlike [device] it never stands in the requested input,
     * so a measurement can tell when the phone stops naming the chosen microphone.
     */
    val routed: InputDeviceId? get() = device

    /**
     * Opens the chosen microphone anew, in the same format, when the phone lists it (also under a new id). False when it is not
     * there or does not open the same way; the recording is then not one a measurement may use.
     */
    fun recover(): Boolean = true
}

/** One audio input as the phone names it: [id] is the Android device id, [type] its type name ("USB_DEVICE", "BUILTIN_MIC", ...). */
data class InputDeviceId(val id: Int, val name: String, val type: String, val usb: Boolean) {
    /** The same key the stored microphone calibration uses ("name|type"). */
    val key: String get() = "$name|$type"
    val text: String get() = "$name ($type, id $id)"
    /** How the user sees it: "UMM-6 (USB)", "Phone microphone", otherwise "name (type)". */
    val shortName: String get() = when {
        type == "BUILTIN_MIC" -> "Phone microphone"
        usb -> "$name (USB)"
        else -> "$name ($type)"
    }
}

/** Time source. Tests drive a simulated room through [sleep]; the app uses [SystemClock]. */
interface Clock {
    fun nowMs(): Long
    fun sleep(ms: Long)
}

object SystemClock : Clock {
    override fun nowMs() = System.currentTimeMillis()
    override fun sleep(ms: Long) = Thread.sleep(ms)
}

/** Plays a stimulus on the speaker under test and removes it again. */
interface StimulusPlayer {
    fun play(url: String)
    /** Stop playback and clear the queue so the stimulus is not left behind for a later "play". */
    fun stopAndClear()
}

/**
 * Music Assistant implementation: universal/Sendspin players have queue_id == player_id.
 * It asks [conn] for the live client on every call (never keeps one), so a socket that died between two captures is replaced.
 * play_media is NOT retried here (the engine redoes the whole capture); stop and clear are (idempotent, see [MaConnection]).
 */
class MaStimulusPlayer(
    private val conn: MaConnection,
    private val playerId: String,
    /** The app's own running test-sound server ([SoundServing.ownBaseUrl]): the only plain-http URL that is sent. */
    private val ownServer: () -> String? = { null },
) : StimulusPlayer {
    /** One fixed client, no reconnect. */
    constructor(client: MaClient, playerId: String, ownServer: () -> String? = { null }) : this(MaConnection.fixed(client), playerId, ownServer)

    override fun play(url: String) = conn.connected().playMedia(playerId, url, "replace", ownServer())
    override fun stopAndClear() {
        try { conn.stop(playerId) } finally { conn.clearQueue(playerId) }
    }
}
