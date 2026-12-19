package cc.loglevel.dirlock

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Foreground service (dataSync) that keeps a running operation alive while the app is in the background. It shows
 * one ongoing low-importance notification with progress, and stops as soon as the operation is no longer running.
 * It does not run the operation itself: [OperationController] does, and the operation goes on without the service.
 */
class OperationService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var observer: Job? = null

    /** Latest start request; stopping with it does not drop a start that arrived after this one. */
    private var lastStartId = 0

    /** Set before the foreground notification is removed, so no later progress update re-posts it. */
    @Volatile private var stopped = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            OperationController.cancel()
            if (OperationController.state.value !is OperationState.Running) stopService()
            return START_NOT_STICKY
        }
        createChannel()
        stopped = false
        // Must run first: startForegroundService requires startForeground within a few seconds.
        val state = OperationController.state.value
        val notification = buildNotification(state)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForegroundDataSync(notification)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: IllegalStateException) {
            // Foreground start not allowed here. The operation does not depend on this service.
            stopService()
            return START_NOT_STICKY
        }
        if (state is OperationState.Running) observe() else stopService()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        observer?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    /** Android 15+ stops a dataSync service after six hours. Cancel the operation: it can be resumed. */
    @RequiresApi(35)
    override fun onTimeout(startId: Int, fgsType: Int) {
        OperationController.cancel()
        stopService()
    }

    private fun observe() {
        if (observer?.isActive == true) return
        observer = scope.launch {
            var lastShown = 0L
            OperationController.state.collect { s ->
                if (stopped) return@collect
                if (s is OperationState.Running) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastShown >= NOTIFY_INTERVAL_MS) {
                        lastShown = now
                        notificationManager().notify(NOTIFICATION_ID, buildNotification(s))
                    }
                } else {
                    stopService()
                }
            }
        }
    }

    private fun stopService() {
        observer?.cancel()
        observer = null
        stopped = true
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(lastStartId)
    }

    @RequiresApi(29)
    private fun startForegroundDataSync(notification: Notification) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        notificationManager().createNotificationChannel(channel)
    }

    private fun buildNotification(state: OperationState): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getService(
            this,
            1,
            Intent(this, OperationService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.action_cancel), cancel)

        if (state is OperationState.Running) {
            val progress = state.progress
            builder
                .setContentTitle(
                    getString(if (state.kind == OpKind.LOCK) R.string.op_lock else R.string.op_unlock),
                )
                .setContentText(
                    if (progress == null) {
                        state.folderName
                    } else {
                        getString(
                            R.string.notification_progress,
                            state.folderName,
                            progress.filesDone,
                            resources.getQuantityString(R.plurals.file_count, progress.filesTotal, progress.filesTotal),
                        )
                    },
                )
            if (progress != null && progress.bytesTotal > 0L) {
                val percent = (progress.bytesDone * 100 / progress.bytesTotal).toInt().coerceIn(0, 100)
                builder.setProgress(100, percent, false)
            } else {
                builder.setProgress(0, 0, true)
            }
        } else {
            builder.setContentTitle(getString(R.string.app_name))
        }
        return builder.build()
    }

    private fun notificationManager(): NotificationManager =
        getSystemService(NotificationManager::class.java)

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "operations"
        private const val ACTION_CANCEL = "cc.loglevel.dirlock.action.CANCEL_OPERATION"
        private const val NOTIFY_INTERVAL_MS = 1_000L

        /**
         * Asks the system to run the service. A refusal (for example a background start restriction) is ignored:
         * the operation already runs in [OperationController] without the service.
         */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, OperationService::class.java))
            } catch (e: RuntimeException) {
                // Not allowed to start in the foreground. Nothing sensitive is logged.
            }
        }
    }
}
