package app.tatani.android.tvsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.tatani.android.MainActivity
import app.tatani.android.R
import app.tatani.android.TataniApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Android Foreground Service keeping `TvSyncEngine` alive and jitter-free when the phone/tablet
 * screen is dimmed or locked:
 * - Holds a `PARTIAL_WAKE_LOCK` and a low-latency `WifiLock` so Wi-Fi power-save never delays
 *   incoming 50 pkt/s UDP PCM packets.
 * - Guarantees sending `CLEAR` (`:8895`) and `STOP` (`:8892`) when stopped or destroyed.
 */
class TvSyncForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var notifLoopJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? TataniApp
        val engine = app?.tvSyncEngine

        when (intent?.action) {
            ACTION_STOP -> {
                engine?.stopFromServiceDestroy()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESYNC -> {
                engine?.resync()
            }
        }

        val initialNotif = buildNotification(engine?.state?.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initialNotif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotif)
        }

        if (notifLoopJob?.isActive != true && engine != null) {
            notifLoopJob = serviceScope.launch {
                var lastRenderedText = ""
                while (isActive) {
                    val st = engine.state.value
                    if (!st.active) {
                        stopForegroundCompat()
                        stopSelf()
                        break
                    }
                    val summaryKey = "${st.phase}:${st.effectiveDisplayMs / 1000L}:${st.episodeTitle}"
                    if (summaryKey != lastRenderedText) {
                        lastRenderedText = summaryKey
                        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                        runCatching { nm?.notify(NOTIFICATION_ID, buildNotification(st)) }
                    }
                    delay(1_000L)
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        (application as? TataniApp)?.tvSyncEngine?.stopFromServiceDestroy()
        stopForegroundCompat()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        notifLoopJob?.cancel()
        serviceScope.cancel()
        (application as? TataniApp)?.tvSyncEngine?.stopFromServiceDestroy()
        releaseLocks()
        super.onDestroy()
    }

    private fun buildNotification(st: TvSyncUiState?): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            910,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val resyncPending = PendingIntent.getService(
            this,
            911,
            Intent(this, TvSyncForegroundService::class.java).setAction(ACTION_RESYNC),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPending = PendingIntent.getService(
            this,
            912,
            Intent(this, TvSyncForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val phaseText = when (st?.phase) {
            TvSyncPhase.LOCKED -> "LOCKED · ${formatTime(st.effectiveDisplayMs)}"
            TvSyncPhase.PAUSED -> "PAUSED · ${formatTime(st.effectiveDisplayMs)}"
            TvSyncPhase.SEARCHING -> "SEARCHING (${st.bufferedSpeechSec.toInt()}s audio)"
            TvSyncPhase.ERROR -> "Connection Error"
            else -> "Starting…"
        }
        val title = if (!st?.episodeTitle.isNullOrBlank()) {
            "TV Sync · ${st!!.episodeTitle}"
        } else {
            "Tatani TV Live Sync"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tatani)
            .setContentTitle(title)
            .setContentText("$phaseText · ${st?.overlayTrackMode?.shortLabel ?: "TV Overlay"}")
            .setContentIntent(contentPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .addAction(0, "Re-Sync", resyncPending)
            .addAction(0, "Stop TV Sync", stopPending)
            .build()
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tatani:tv_sync_cpu")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(lockMode, "tatani:tv_sync_wifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun stopForegroundCompat() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun formatTime(ms: Long): String {
        val sec = (ms.coerceAtLeast(0L) / 1000L)
        return String.format(Locale.US, "%02d:%02d", sec / 60L, sec % 60L)
    }

    companion object {
        private const val CHANNEL_ID = "tatani_tv_live_sync"
        private const val NOTIFICATION_ID = 8895
        const val ACTION_RESYNC = "app.tatani.android.tvsync.ACTION_RESYNC"
        const val ACTION_STOP = "app.tatani.android.tvsync.ACTION_STOP"

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val ch = NotificationChannel(
                        CHANNEL_ID,
                        "TV Live Subtitle Sync",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Keeps Samsung TV live audio subtitle sync active while your screen is locked."
                        setShowBadge(false)
                    }
                    nm.createNotificationChannel(ch)
                }
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, TvSyncForegroundService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TvSyncForegroundService::class.java).setAction(ACTION_STOP)
            runCatching { context.stopService(intent) }
        }
    }
}
