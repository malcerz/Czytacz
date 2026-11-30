package pl.czytacz.tts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import pl.czytacz.CzytaczApp
import pl.czytacz.ui.MainActivity

/** User-initiated downloads survive screen-off, Activity recreation and leaving the UI. */
class ModelDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var download: Job? = null
    private var observer: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val models get() = (application as CzytaczApp).models
    private val nm get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Pobieranie modeli", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) {
            download?.cancel()
            if (download == null) stopSelf()
            return START_NOT_STICKY
        }
        if (download != null) return START_NOT_STICKY
        val id = intent?.getStringExtra(MODEL_ID)
        val v = (ModelCatalog.all + ModelCatalog.reverbEncoder).firstOrNull { it.id == id }
        if (intent?.action != START || v == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val n = notification(v, "Przygotowanie pobierania", 0, true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIFICATION_ID, n)
        val job = models.downloadInService(v)
        if (job == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        download = job
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Czytacz:model-download").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        observer = scope.launch {
            models.progress.collect { progress ->
                if (progress?.id == v.id) {
                    val percent = if (progress.total > 0) (progress.bytes.toDouble() * 100 / progress.total).toInt().coerceIn(0,100) else 0
                    nm.notify(NOTIFICATION_ID, notification(v, progress.stage, percent, true))
                }
            }
        }
        scope.launch {
            job.join()
            observer?.cancel()
            observer = null
            val error = models.error.value
            val status = when {
                job.isCancelled -> "Pobieranie anulowane"
                models.isInstalled(v) && error == null -> "Model gotowy"
                models.isInstalled(v) -> "Model gotowy; " + error.orEmpty()
                else -> error ?: "Pobieranie nie zostało zakończone"
            }
            releaseWakeLock()
            download = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            nm.notify(RESULT_ID, notification(v, status, 100, false))
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun notification(v: ModelVariant, status: String, percent: Int, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 21, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(v.title)
            .setContentText(status)
            .setStyle(Notification.BigTextStyle().bigText(status))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setShowWhen(false)
        if (ongoing) {
            val cancel = PendingIntent.getService(this, 22, Intent(this, ModelDownloadService::class.java).setAction(CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.setProgress(100, percent, false)
            builder.addAction(Notification.Action.Builder(null, "Anuluj", cancel).build())
        }
        return builder.build()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        download?.cancel()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        download?.cancel()
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val START = "pl.czytacz.DOWNLOAD_MODEL"
        const val CANCEL = "pl.czytacz.CANCEL_MODEL_DOWNLOAD"
        const val MODEL_ID = "model_id"
        const val CHANNEL = "model_downloads"
        private const val NOTIFICATION_ID = 20
        private const val RESULT_ID = 21
    }
}
