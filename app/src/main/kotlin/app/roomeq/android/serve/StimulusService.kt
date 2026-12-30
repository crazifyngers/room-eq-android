package app.roomeq.android.serve

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import app.roomeq.android.engine.serve.ForegroundGate
import app.roomeq.android.engine.serve.ServingHooks

/**
 * Keeps the app running during a measurement and while the test-sound server is open, so a locked screen does not stop it (and the
 * server can be opened again for the next sound). It holds nothing else: the server lives in [app.roomeq.android.AppState]; this
 * service only shows the notification, a partial wake lock (CPU) and a Wi-Fi lock.
 */
class StimulusService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground() FIRST, always: a service started with startForegroundService() that is stopped before this call crashes the app.
        try { goForeground() } catch (t: Exception) {
            android.util.Log.w("RoomEq", "StimulusService: startForeground failed: ${t.javaClass.name}: ${t.message}")
            gate.commandRan(); stopSelf(); return START_NOT_STICKY
        }
        // a stop that was asked for while this start was still pending: only now is it safe
        if (gate.commandRan()) { stopSelf(); return START_NOT_STICKY }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Test sounds", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Room EQ is measuring")
            .setContentText("Music Assistant fetches the test sounds from this phone over plain HTTP, on your private network only, while they play and up to 30 seconds after.")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(NOTE_ID, n)
        if (wake == null) wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "roomeq:serve").apply { setReferenceCounted(false); acquire(60 * 60_000L) }
        if (wifi == null) {
            @Suppress("DEPRECATION")
            wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "roomeq:serve")
                .apply { setReferenceCounted(false); acquire() }
        }
    }

    override fun onDestroy() {
        gate.destroyed()
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        runCatching { wifi?.takeIf { it.isHeld }?.release() }
        super.onDestroy()
    }

    /** What the server host calls when a measurement or the server begins, and when both are over. */
    class Hooks(private val ctx: Context) : ServingHooks {
        /** Refused starts (e.g. ForegroundServiceStartNotAllowedException) are rethrown for the host to log; serving goes on without the service. */
        override fun started() {
            gate.starting()
            try { ctx.startForegroundService(Intent(ctx, StimulusService::class.java)) } catch (t: Throwable) { gate.startRefused(); throw t }
        }
        /** Stops now only when the service already called startForeground(); otherwise the service stops itself right after it does. */
        override fun stopped() {
            if (gate.stopping() == ForegroundGate.Stop.STOP_NOW) ctx.stopService(Intent(ctx, StimulusService::class.java))
        }
    }

    private companion object { const val CHANNEL = "serve"; const val NOTE_ID = 7; val gate = ForegroundGate() }
}
