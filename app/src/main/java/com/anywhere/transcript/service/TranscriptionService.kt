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
import com.anywhere.transcript.transcription.QueueStatus
import com.anywhere.transcript.transcription.TranscriptionQueue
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
    // Reset whenever foreground is dropped: a start that arrives before this
    // instance is destroyed must call startForeground() again, or Android 12+
    // throws ForegroundServiceDidNotStartInTimeException.
    @Volatile private var foregroundStarted = false
    private var lastNotifiedProgress = -1
    @Volatile private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private val pumpLock = Any()

    private lateinit var builder: NotificationCompat.Builder

    private fun leaveForeground() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
    }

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
                        TranscriptionQueue.byJob(st.jobId)?.let { item ->
                            TranscriptionQueue.finish(
                                item.id,
                                status = when (st.phase) {
                                    JobPhase.DONE -> QueueStatus.DONE
                                    JobPhase.ERROR -> QueueStatus.FAILED
                                    else -> QueueStatus.CANCELLED
                                },
                                error = st.error.takeIf { st.phase == JobPhase.ERROR },
                                words = st.result?.text?.split(Regex("\\s+"))?.count { it.isNotBlank() } ?: 0,
                                lengthLabel = st.result?.text?.let { com.anywhere.transcript.transcription.TranscriptFormat.lengthLabel(it) }.orEmpty(),
                                historyId = st.result?.historyId,
                            )
                        }
                        // a missing model fails every file the same way: stop the batch
                        if (st.phase == JobPhase.ERROR && st.modelMissing) TranscriptionQueue.cancelPending()
                        if (TranscriptionQueue.pendingCount() > 0) {
                            lastNotifiedProgress = -1
                            pump()
                        } else {
                            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
                            leaveForeground()
                            notifyFinished(st)
                            // only stop if no newer start arrived meanwhile
                            stopSelf(lastStartId)
                        }
                    }
                }
            }
        }
    }

    /**
     * Starts the next queued file unless something is already running. A job
     * this service didn't start (a recording's final pass) is waited out
     * first; its terminal state then pumps again.
     */
    private fun pump() = synchronized(pumpLock) {
        if (trackedJobId.value != null) return@synchronized
        if (coordinator.isBusy || TranscriptionBus.isActive) {
            trackedJobId.value = TranscriptionBus.state.value.jobId
            return@synchronized
        }
        val item = TranscriptionQueue.takeNext()
        if (item == null) {
            leaveForeground()
            stopSelf(lastStartId)
            return@synchronized
        }
        runCatching { wakeLock?.acquire(2 * 60 * 60 * 1000L) } // 2 hours per file, max
        val id = coordinator.start(item.androidUri, item.name, item.backendOverride)
        if (id == null) {
            // lost a race with another job: put the file back and wait that job out
            TranscriptionQueue.requeue(item.id)
            trackedJobId.value = TranscriptionBus.state.value.jobId
        } else {
            TranscriptionQueue.attachJob(item.id, id)
            trackedJobId.value = id
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // FGS contract first, unconditionally: started via startForegroundService,
        // so a late or skipped startForeground crashes the app (FGS timeout).
        startForegroundCompat()
        lastStartId = startId
        when (intent?.action) {
            ACTION_CANCEL -> {
                // from the notification: stop the whole batch
                TranscriptionQueue.cancelPending()
                TranscriptionBus.requestCancel()
                return START_NOT_STICKY
            }
            ACTION_START -> pump()
            else -> {
                leaveForeground()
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
        val items = TranscriptionQueue.items.value
        val pos = items.indexOfFirst { it.status == QueueStatus.RUNNING }
        val title = if (items.size > 1 && pos >= 0) {
            getString(R.string.notif_title) + " · ${pos + 1} of ${items.size}"
        } else getString(R.string.notif_title)
        val text = when {
            indeterminate -> fileName
            etaMs != null -> "$fileName · $pct% · ~${com.anywhere.transcript.ui.components.Format.duration(etaMs)} left"
            else -> "$fileName · $pct%"
        }
        val notification = builder
            .setContentTitle(title)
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
        if (isAppInForeground()) return
        val batch = TranscriptionQueue.items.value
        if (batch.size > 1) {
            val done = batch.count { it.status == QueueStatus.DONE }
            val failed = batch.count { it.status == QueueStatus.FAILED }
            if (done + failed == 0) return
            val n = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_wave)
                .setContentTitle(resources.getQuantityString(R.plurals.notif_batch_done, done, done))
                .setContentText(if (failed > 0) "$failed couldn't be transcribed" else "Saved to History")
                .setContentIntent(mainPendingIntent())
                .setAutoCancel(true)
                .build()
            try {
                androidx.core.app.NotificationManagerCompat.from(this).notify(DONE_NOTIFICATION_ID, n)
            } catch (_: SecurityException) {
            }
            return
        }
        if (st.phase == JobPhase.CANCELLED) return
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
