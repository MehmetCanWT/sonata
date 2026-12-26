package dev.sonata.android.data

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.sonata.android.MainActivity
import dev.sonata.android.R
import dev.sonata.android.ui.i18n.SonataStrings

/**
 * Snapshot of active batch download progress used to drive the Android download notification.
 *
 * Intentionally omits ETA / remaining time indicators — displays only total queued tracks,
 * completed count, remaining count, and a determinate `completed / total` progress bar.
 */
data class DownloadBatchProgress(
    val totalCount: Int = 0,
    val completedCount: Int = 0,
    val failedCount: Int = 0,
) {
    val processedCount: Int
        get() = (completedCount + failedCount).coerceAtMost(totalCount)

    val remainingCount: Int
        get() = (totalCount - processedCount).coerceAtLeast(0)

    val isActive: Boolean
        get() = totalCount > 0 && remainingCount > 0

    val isFinished: Boolean
        get() = totalCount > 0 && remainingCount == 0
}

/**
 * Thread-safe pure batch counter shared by single-track and collection download flows.
 */
class DownloadBatchTracker {
    private val lock = Any()
    private var state = DownloadBatchProgress()

    fun snapshot(): DownloadBatchProgress = synchronized(lock) { state }

    fun enqueue(count: Int): DownloadBatchProgress = synchronized(lock) {
        if (count <= 0) return@synchronized state
        state = if (state.isActive) {
            state.copy(totalCount = state.totalCount + count)
        } else {
            DownloadBatchProgress(totalCount = count, completedCount = 0, failedCount = 0)
        }
        state
    }

    fun syncRemainingTotal(remainingCount: Int): DownloadBatchProgress = synchronized(lock) {
        if (remainingCount <= 0 || state.isActive) return@synchronized state
        state = DownloadBatchProgress(totalCount = remainingCount, completedCount = 0, failedCount = 0)
        state
    }

    fun markCompleted(): DownloadBatchProgress = synchronized(lock) {
        if (state.totalCount <= 0 || state.remainingCount <= 0) return@synchronized state
        state = state.copy(
            completedCount = (state.completedCount + 1).coerceAtMost(state.totalCount - state.failedCount),
        )
        state
    }

    fun markFailed(): DownloadBatchProgress = synchronized(lock) {
        if (state.totalCount <= 0 || state.remainingCount <= 0) return@synchronized state
        state = state.copy(
            failedCount = (state.failedCount + 1).coerceAtMost(state.totalCount - state.completedCount),
        )
        state
    }

    fun cancelRemaining(count: Int): DownloadBatchProgress = synchronized(lock) {
        if (count <= 0 || state.totalCount <= 0) return@synchronized state
        val reducedTotal = (state.totalCount - count).coerceAtLeast(state.processedCount)
        state = state.copy(totalCount = reducedTotal)
        state
    }

    fun reset(): DownloadBatchProgress = synchronized(lock) {
        state = DownloadBatchProgress()
        state
    }
}

/**
 * Posts and updates a silent Android progress notification for offline song downloads.
 *
 * Displays:
 * - Total tracks being downloaded
 * - Completed / total & remaining counts
 * - Determinate progress bar (`completed / total`)
 * - Zero remaining-time / ETA indicators (`setShowWhen(false)`, `setUsesChronometer(false)`)
 */
class DownloadNotificationController(
    context: Context,
    private val stringsProvider: () -> SonataStrings,
) {
    private val appContext = context.applicationContext
    private val tracker = DownloadBatchTracker()

    @Volatile
    private var channelCreated = false

    @Volatile
    private var pauseState: DownloadNetworkState = DownloadNetworkState.AVAILABLE

    fun onBatchEnqueued(count: Int) {
        if (count <= 0) return
        val progress = tracker.enqueue(count)
        publish(progress)
    }

    fun syncRemainingTotal(remainingCount: Int) {
        if (remainingCount <= 0) return
        val progress = tracker.syncRemainingTotal(remainingCount)
        publish(progress)
    }

    fun onPausedForNetwork(state: DownloadNetworkState) {
        pauseState = state
        publish(tracker.snapshot())
    }

    fun onResumedFromNetwork() {
        if (pauseState != DownloadNetworkState.AVAILABLE) {
            pauseState = DownloadNetworkState.AVAILABLE
            val snapshot = tracker.snapshot()
            if (snapshot.isActive) {
                publish(snapshot)
            }
        }
    }

    fun onTrackCompleted() {
        val progress = tracker.markCompleted()
        publish(progress)
    }

    fun onTrackFailed() {
        val progress = tracker.markFailed()
        publish(progress)
    }

    fun onRemainingCancelled(count: Int) {
        if (count <= 0) return
        val progress = tracker.cancelRemaining(count)
        publish(progress)
    }

    fun onAllCancelled() {
        pauseState = DownloadNetworkState.AVAILABLE
        tracker.reset()
        dev.sonata.android.data.runCatchingUnit {
            NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID)
        }
    }

    /**
     * Reconciles notification state once the download queue drains completely so an ongoing
     * "Downloading..." notification can never stay stuck after failures, skips, or races.
     */
    fun onQueueIdle() {
        pauseState = DownloadNetworkState.AVAILABLE
        val snapshot = tracker.snapshot()
        if (snapshot.isActive) {
            tracker.reset()
            if (snapshot.completedCount > 0) {
                publish(
                    DownloadBatchProgress(
                        totalCount = snapshot.completedCount,
                        completedCount = snapshot.completedCount,
                        failedCount = 0,
                    ),
                )
            } else {
                dev.sonata.android.data.runCatchingUnit {
                    NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID)
                }
            }
        } else if (!(snapshot.isFinished && snapshot.completedCount > 0)) {
            tracker.reset()
            dev.sonata.android.data.runCatchingUnit {
                NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID)
            }
        }
    }

    fun buildForegroundNotification(
        overridePauseState: DownloadNetworkState = pauseState,
    ): Notification {
        val strings = stringsProvider()
        ensureChannel(strings)
        val progress = tracker.snapshot()
        return buildOngoingNotification(strings, progress, overridePauseState)
    }

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return runCatching {
            NotificationManagerCompat.from(appContext).areNotificationsEnabled()
        }.getOrDefault(false)
    }

    private fun ensureChannel(strings: SonataStrings) {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (channelCreated) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            strings.downloadNotifChannelName,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        dev.sonata.android.data.runCatchingUnit {
            nm.createNotificationChannel(channel)
            channelCreated = true
        }
    }

    private fun createContentIntent(): PendingIntent {
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            appContext,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildOngoingNotification(
        strings: SonataStrings,
        progress: DownloadBatchProgress,
        currentPauseState: DownloadNetworkState,
    ): Notification {
        val title = if (progress.totalCount > 0) {
            strings.downloadNotifTitle(progress.totalCount)
        } else {
            strings.downloadNotifChannelName
        }
        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sonata_moon)
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setUsesChronometer(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(createContentIntent())

        when (currentPauseState) {
            DownloadNetworkState.WAITING_FOR_WIFI -> {
                builder.setContentText(strings.downloadNotifWaitingWifi)
                builder.setProgress(0, 0, true)
            }
            DownloadNetworkState.WAITING_FOR_NETWORK -> {
                builder.setContentText(strings.downloadNotifWaitingNetwork)
                builder.setProgress(0, 0, true)
            }
            DownloadNetworkState.AVAILABLE -> {
                if (progress.totalCount > 0) {
                    builder.setContentText(
                        strings.downloadNotifProgress(
                            progress.completedCount,
                            progress.totalCount,
                            progress.remainingCount,
                        ),
                    )
                    builder.setProgress(
                        progress.totalCount.coerceAtLeast(1),
                        progress.completedCount.coerceIn(0, progress.totalCount),
                        false,
                    )
                } else {
                    builder.setProgress(0, 0, true)
                }
            }
        }
        return builder.build()
    }

    private fun notifySafely(manager: NotificationManagerCompat, notification: Notification) {
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS may be revoked concurrently.
        } catch (_: RuntimeException) {
            // Defensive guard for OEM notification manager failures.
        }
    }

    private fun publish(progress: DownloadBatchProgress) {
        if (!canPostNotifications()) return
        val strings = stringsProvider()
        ensureChannel(strings)
        val manager = NotificationManagerCompat.from(appContext)
        when {
            progress.isActive || pauseState != DownloadNetworkState.AVAILABLE -> {
                val notification = buildOngoingNotification(strings, progress, pauseState)
                notifySafely(manager, notification)
            }
            progress.isFinished && progress.completedCount > 0 -> {
                val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_sonata_moon)
                    .setContentTitle(strings.downloadNotifCompleteTitle)
                    .setContentText(strings.downloadNotifCompleteBody(progress.completedCount))
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setSilent(true)
                    .setShowWhen(false)
                    .setUsesChronometer(false)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setContentIntent(createContentIntent())
                    .build()
                notifySafely(manager, notification)
            }
            else -> {
                dev.sonata.android.data.runCatchingUnit { manager.cancel(NOTIFICATION_ID) }
            }
        }
    }

    companion object {
        const val CHANNEL_ID = "sonata_offline_downloads"
        const val NOTIFICATION_ID = 4102
    }
}
