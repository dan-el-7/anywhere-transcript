package com.anywhere.transcript.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.anywhere.transcript.R
import com.anywhere.transcript.TranscriberApp
import com.anywhere.transcript.transcription.JobPhase
import com.anywhere.transcript.transcription.TranscriptionBus
import com.anywhere.transcript.transcription.TranscriptionCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service so long transcriptions survive backgrounding.
 * State flows through TranscriptionBus; the UI subscribes to the same bus.
 */
class TranscriptionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var coordinator: TranscriptionCoordinator

    /** Bus job this service keeps alive; terminal states of other jobs are ignored. */
    private val trackedJobId = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
    private var collector: Job? = null
    private var foregroundStarted = false
    private var lastNotifiedProgress = -1
    @Volatile
    private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var builder: NotificationCompat.Builder

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val app = application as TranscriberApp
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "anywhere:transcription")?.apply {
            setReferenceCounted(false)
        }
        // One coordinator per process: the Record tab's final pass and shared
        // files must never run two jobs against the same bus at once.
        coordinator = app.coordinator
        builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wave)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(mainPendingIntent())
            .addAction(0, getString(R.string.notif_cancel), cancelPendingIntent())

        collector = scope.launch {
            // combine: a job can fail instantly (no model) before onStartCommand
            // records its id — re-evaluating on id changes catches that.
            kotlinx.coroutines.flow.combine(TranscriptionBus.state, trackedJobId) { st, id -> st to id }
                .collect { (st, tracked) ->
                // A previous job's DONE/ERROR can still be on the bus when this
                // service is created; acting on it would stop the service (and
                // cancel nothing useful) right as the new job starts.
                if (tracked == null || st.jobId != tracked) return@collect
                when (st.phase) {
                    JobPhase.IDLE -> Unit
                    JobPhase.PREPARING, JobPhase.DECODING, JobPhase.TRANSCRIBING ->
                        updateNotification(st.fileName, st.progress, st.etaMs())
                    JobPhase.DONE, JobPhase.ERROR, JobPhase.CANCELLED -> {
                        trackedJobId.value = null
                        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        notifyFinished(st)
                        // only stop if no newer start arrived meanwhile
                        stopSelf(lastStartId)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // FGS contract first, unconditionally: started via startForegroundService,
        // so a late or skipped startForeground crashes the app (FGS timeout).
        startForegroundCompat()
        lastStartId = startId
        when (intent?.action) {
            ACTION_CANCEL -> {
                TranscriptionBus.requestCancel()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val uri: Uri = intent.data ?: run {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                runCatching { wakeLock?.acquire(2 * 60 * 60 * 1000L) } // 2 hours max
                val name = intent.getStringExtra(EXTRA_NAME) ?: "audio"
                val id = coordinator.start(uri, name, intent.getStringExtra(EXTRA_BACKEND))
                if (id != null) {
                    trackedJobId.value = id
                } else if (TranscriptionBus.isActive) {
                    // Another job (e.g. a recording's final pass) is running:
                    // keep it in the foreground until it ends.
                    trackedJobId.value = TranscriptionBus.state.value.jobId
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            else -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        collector?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        if (foregroundStarted) return
        val notification = buildNotification()
        // Some OEM Android 15 builds reject the androidx ServiceCompat path with
        // "type none", so call the framework directly and fall back across types.
        val attempts = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM -> listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
            else -> listOf(0)
        }
        var lastError: Exception? = null
        for (type in attempts) {
            try {
                if (type == 0) {
                    startForeground(NOTIFICATION_ID, notification)
                } else {
                    startForeground(NOTIFICATION_ID, notification, type)
                }
                foregroundStarted = true
                return
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("startForeground failed")
    }

    private fun buildNotification(): Notification =
        builder
            .setContentTitle(getString(R.string.notif_title))
            .setContentText("")
            .setProgress(0, 0, true)
            .build()

    private fun updateNotification(fileName: String, progress: Float, etaMs: Long?) {
        if (!foregroundStarted) return
        val pct = (progress * 100).toInt().coerceIn(0, 100)
        if (pct == lastNotifiedProgress && progress >= 0f) return
        lastNotifiedProgress = pct
        val indeterminate = progress < 0f
        val text = when {
            indeterminate -> fileName
            etaMs != null -> "$fileName · $pct% · ~${com.anywhere.transcript.ui.components.Format.duration(etaMs)} left"
            else -> "$fileName · $pct%"
        }
        val notification = builder
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setProgress(100, pct, indeterminate)
            .build()
        try {
            androidx.core.app.NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted; the service keeps running regardless
        }
    }

    /** Lets the user know a long job finished while they were in another app. */
    private fun notifyFinished(st: com.anywhere.transcript.transcription.TranscriptionUiState) {
        if (st.phase == JobPhase.CANCELLED || isAppInForeground()) return
        val done = st.phase == JobPhase.DONE
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wave)
            .setContentTitle(getString(if (done) R.string.notif_done_title else R.string.notif_failed_title))
            .setContentText(
                if (done) st.result?.text?.take(120)?.ifBlank { null } ?: st.fileName
                else st.error ?: st.fileName,
            )
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    if (done) st.result?.text?.take(600) ?: st.fileName else st.error ?: st.fileName,
                ),
            )
            .setContentIntent(mainPendingIntent())
            .setAutoCancel(true)
            .build()
        try {
            androidx.core.app.NotificationManagerCompat.from(this).notify(DONE_NOTIFICATION_ID, n)
        } catch (_: SecurityException) {
        }
    }

    private fun isAppInForeground(): Boolean {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        return info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    private fun mainPendingIntent() = android.app.PendingIntent.getActivity(
        this,
        0,
        Intent(this, com.anywhere.transcript.MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun cancelPendingIntent() = android.app.PendingIntent.getService(
        this,
        0,
        Intent(this, TranscriptionService::class.java).setAction(ACTION_CANCEL),
        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val CHANNEL_ID = "transcription"
        const val NOTIFICATION_ID = 1
        const val DONE_NOTIFICATION_ID = 3
        const val ACTION_START = "com.anywhere.transcript.action.START"
        const val ACTION_CANCEL = "com.anywhere.transcript.action.CANCEL"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_BACKEND = "extra_backend"
    }
}
