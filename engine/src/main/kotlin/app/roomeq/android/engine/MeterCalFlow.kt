package app.roomeq.android.engine

import app.roomeq.android.core.DisplayFmt

/** The meter calibration was stopped by the user: nothing is stored. */
class MeterCalCancelled : Exception("The meter calibration was stopped. Nothing was stored.")

/**
 * What one meter-calibration run needs: [volume] is the player volume (0-100) the user confirmed before pressing Start. [loHz]..[hiHz] is the
 * band of the pink noise: 100 Hz to 5 kHz, where C-weighting differs from flat by less than 0.5 dB, so a C- or Z-weighted meter reads the same.
 */
class MeterCalRequest(
    val playerId: String, val speaker: String, val volume: Double, val rate: Int,
    val loHz: Double = BAND_LOW_HZ, val hiHz: Double = BAND_HIGH_HZ,
) {
    companion object { const val BAND_LOW_HZ = 100.0; const val BAND_HIGH_HZ = 5_000.0 }
}

/** What the mic recorded of the noise: [dbfs] is the plain RMS of the steady part, [noiseDbfs] the room before the noise, [spreadDb] the largest difference between its 1 s blocks. */
class MeterCalMeasurement(val dbfs: Double, val noiseDbfs: Double, val peakDbfs: Double, val spreadDb: Double, val seconds: Double)

/**
 * Optional meter calibration. Blocking: call from a worker thread, and only after the user pressed Start (the noise is loud: it plays at the
 * volume the speaker has). It plays the phone's band-limited pink noise ([LevelNoiseSpec], the same generator the level match uses) on the
 * chosen speaker, records it with the mic, and stops and clears the speaker whatever happens. The volume is read before and after
 * and the run fails if it moved. It writes nothing to the speaker's DSP.
 */
class MeterCalFlow(
    private val input: AudioInput,
    private val player: StimulusPlayer,
    private val noise: LevelNoiseSource,
    private val clock: Clock,
    private val volume: VolumeReader,
    private val progress: (String) -> Unit = {},
    /** Throws when [input] does not record from the microphone this run is for; asked while it records, and before the noise. */
    private val checkMic: () -> Unit = {},
) {
    @Volatile private var cancelled = false
    fun cancel() { cancelled = true }
    private fun checkCancel() { if (cancelled) throw MeterCalCancelled() }

    fun run(req: MeterCalRequest): MeterCalMeasurement {
        cancelled = false
        return noise.measuring { noise.beginSound().use { _ -> capture(req) } }
    }

    private fun capture(req: MeterCalRequest): MeterCalMeasurement {
        val spec = LevelNoiseSpec(req.rate, req.loHz, req.hiHz)
        checkVolume(req, "before the noise started")
        checkMic()   // refused here, the speaker is not touched at all
        val url = noise.levelNoiseUrl(spec)
        val fs = input.sampleRate
        check(fs > 0) { "The microphone is not open (no sample rate)." }
        val buf = CaptureBuffer((fs * (PRE_ROLL_SECONDS + SETTLE_SECONDS + MEASURE_SECONDS + 4)).toInt(), input::blockTimeNanos)
        val errors0 = input.readErrors
        input.start(buf::append)
        val result: MeterCalMeasurement = try {
            waitSamples(buf, (PRE_ROLL_SECONDS * fs).toInt())
            val noiseDb = buf.rmsDb(0, buf.size)
            val playAt = buf.size
            progress("Meter calibration: playing the noise on ${req.speaker} at volume ${DisplayFmt.volume(Math.round(req.volume).toString())}")
            player.play(url)
            val from = playAt + (SETTLE_SECONDS * fs).toInt()
            val to = from + (MEASURE_SECONDS * fs).toInt()
            waitSamples(buf, to)
            val level = buf.rmsDb(from, to)
            val blocks = (0 until MEASURE_SECONDS.toInt()).map { buf.rmsDb(from + it * fs, from + (it + 1) * fs) }
            val spread = blocks.max() - blocks.min()
            if (level < noiseDb + MIN_SNR_DB) throw NoSignalException(
                "The noise is not loud enough at the microphone (${DisplayFmt.dbfs(level)} against ${DisplayFmt.dbfs(noiseDb)} of room noise). Turn the speaker up a little or move the meter and the mic closer, then try again.",
            )
            if (buf.clipped > 0) throw NoSignalException("The microphone clipped (${buf.clipped} samples). Turn the speaker down, then try again.")
            if (spread > MAX_SPREAD_DB) throw NoSignalException(
                "The level was not steady (it moved by ${DisplayFmt.db(spread)} between seconds). Keep the room quiet and the mic still, then try again.",
            )
            MeterCalMeasurement(level, noiseDb, buf.peak.let { if (it > 0) 20 * Math.log10(it) else -200.0 }, spread, MEASURE_SECONDS)
        } finally {
            input.stop()
            val cleanupFailed = runCatching { player.stopAndClear() }.exceptionOrNull()
            if (cleanupFailed != null) progress("Meter calibration: could not stop and clear the queue: ${cleanupFailed.javaClass.simpleName}: ${cleanupFailed.message}")
        }
        val health = buf.health(fs).withReadErrors(input.readErrors - errors0)
        if (!health.ok) throw health.toException(fs)
        checkVolume(req, "while the noise played")
        progress("Meter calibration: the mic recorded ${DisplayFmt.dbfs(result.dbfs)} (steady within ${DisplayFmt.db(result.spreadDb)})")
        return result
    }

    private fun checkVolume(req: MeterCalRequest, whenText: String) {
        val v = volume.read()
        val was = DisplayFmt.volume(Math.round(req.volume).toString())
        if (v.muted == true) throw LevelMatchVolumeMovedException("${req.speaker} was muted $whenText. Unmute it, set the volume back to $was and try again. Nothing was stored.")
        val level = v.level
        if (level != null && Math.abs(level - req.volume) >= 0.5) throw LevelMatchVolumeMovedException(
            "The volume of ${req.speaker} changed from $was to ${DisplayFmt.volume(Math.round(level).toString())} $whenText. Set it back to $was and try again. Nothing was stored.",
        )
    }

    private fun waitSamples(buf: CaptureBuffer, n: Int) {
        val t0 = clock.nowMs()
        var last = buf.size; var lastChange = t0; var micSeen = t0
        checkMic()
        while (buf.size < n) {
            checkCancel()
            clock.sleep(20)
            val t = clock.nowMs()
            // listing the phone's inputs costs more than a sample count: a few times a second is enough
            if (t - micSeen >= 250) { checkMic(); micSeen = t }
            if (buf.size != last) { last = buf.size; lastChange = t }
            if (t - lastChange > 3_000) throw NoSignalException("The microphone stopped delivering audio.")
            if (t - t0 > 120_000) throw NoSignalException("Timed out waiting for audio.")
        }
        checkCancel()
        checkMic()
    }

    companion object {
        const val PRE_ROLL_SECONDS = 1.0
        const val SETTLE_SECONDS = 4.0
        const val MEASURE_SECONDS = 10.0
        const val MIN_SNR_DB = 15.0
        const val MAX_SPREAD_DB = 2.0
    }
}
