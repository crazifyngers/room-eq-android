package app.roomeq.android.engine.serve

/**
 * The start/stop order of the serving foreground service as a state machine (pure, so it is tested on the JVM).
 *
 * Android crashes the app when a service started with startForegroundService() is stopped before its onStartCommand has called
 * startForeground() ("did not then call Service.startForeground()"). So a stop that arrives while a start is still pending is
 * only recorded; the service asks [commandRan] right after its startForeground() and stops itself then.
 */
class ForegroundGate {
    enum class Stop { NOTHING_TO_STOP, STOP_NOW, DEFERRED }

    private var pending = 0
    private var running = false
    private var wantStop = false

    val isPending: Boolean @Synchronized get() = pending > 0
    val isRunning: Boolean @Synchronized get() = running

    /** Call before startForegroundService(). A start wish cancels an earlier stop wish. */
    @Synchronized fun starting() { wantStop = false; pending++ }

    /** startForegroundService() itself threw (refused): no onStartCommand will come for it. */
    @Synchronized fun startRefused() { if (pending > 0) pending-- }

    /** The service ran onStartCommand and has called startForeground(). True when a stop was wished meanwhile: stopSelf() now. */
    @Synchronized fun commandRan(): Boolean {
        if (pending > 0) pending--
        running = true
        if (wantStop && pending == 0) { wantStop = false; running = false; return true }
        return false
    }

    /** The host wants the service gone. [Stop.STOP_NOW] means stopService() is safe; [Stop.DEFERRED] means the service will stop itself. */
    @Synchronized fun stopping(): Stop {
        if (pending > 0) { wantStop = true; return Stop.DEFERRED }
        if (!running) return Stop.NOTHING_TO_STOP
        running = false
        return Stop.STOP_NOW
    }

    /** The service was destroyed (by us or by the system). */
    @Synchronized fun destroyed() { running = false }
}
