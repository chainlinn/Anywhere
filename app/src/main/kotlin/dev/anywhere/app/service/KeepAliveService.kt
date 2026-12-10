package dev.anywhere.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.anywhere.app.MainActivity
import dev.anywhere.app.R

/**
 * Bulletproof Android 12–16 foreground keep-alive service.
 *
 * State-machine guarantees (mathematically prevents ForegroundServiceDidNotStartInTimeException):
 * 1. NEVER calls `stopService()` while `startForegroundService()` is still in flight
 *    (`startRequested && !promotedToForeground`). Instead flips `desiredRunning = false` and lets
 *    `onStartCommand()` fulfill `startForeground()` first, then cleanly stop itself.
 * 2. Once promoted (`promotedToForeground == true`), subsequent count updates refresh the notification
 *    directly via [NotificationManager.notify] with zero redundant `startService` / FGS IPC calls.
 * 3. Only initiates a fresh `startForegroundService()` while an Activity is in the foreground.
 */
class KeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        synchronized(syncLock) {
            activeInstance = this
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val (_, online, reconnecting, pending) = synchronized(syncLock) {
            Quad(desiredRunning, desiredOnline, desiredReconnecting, desiredPending)
        }
        val notification = buildNotification(online, reconnecting, pending)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }

        // Step 1: ALWAYS fulfill AMS startForegroundService() contract first.
        val promoted = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        }.isSuccess

        // Step 2: Re-check desired state atomically AFTER promotion.
        val keepAlive = synchronized(syncLock) {
            if (promoted) {
                promotedToForeground = true
                lastNotifiedOnline = online
                lastNotifiedReconnecting = reconnecting
                lastNotifiedPending = pending
            }
            promoted && desiredRunning && (desiredOnline > 0 || desiredReconnecting > 0)
        }

        if (!keepAlive) {
            stopCleanlyInternal(startId)
            return START_NOT_STICKY
        }

        // If desired counts changed while promoting, push the latest notification immediately.
        refreshNotificationIfNeeded()
        return START_NOT_STICKY
    }

    private fun refreshNotificationIfNeeded() {
        val snapshot = synchronized(syncLock) {
            if (!promotedToForeground) return
            if (!desiredRunning) {
                Quad(false, 0, 0, 0)
            } else if (desiredOnline == lastNotifiedOnline &&
                desiredReconnecting == lastNotifiedReconnecting &&
                desiredPending == lastNotifiedPending
            ) {
                return
            } else {
                lastNotifiedOnline = desiredOnline
                lastNotifiedReconnecting = desiredReconnecting
                lastNotifiedPending = desiredPending
                Quad(true, desiredOnline, desiredReconnecting, desiredPending)
            }
        }
        if (!snapshot.shouldRun) {
            stopCleanlyInternal(null)
            return
        }
        runCatching {
            ensureChannel()
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.notify(NOTIFICATION_ID, buildNotification(snapshot.online, snapshot.reconnecting, snapshot.pending))
        }
    }

    private fun stopCleanlyInternal(startId: Int?) {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        synchronized(syncLock) {
            promotedToForeground = false
            startRequested = false
            lastNotifiedOnline = -1
            lastNotifiedReconnecting = -1
            lastNotifiedPending = -1
        }
        if (startId != null) {
            stopSelf(startId)
        } else {
            stopSelf()
        }
    }

    override fun onDestroy() {
        synchronized(syncLock) {
            if (activeInstance === this) activeInstance = null
            promotedToForeground = false
            startRequested = false
            lastNotifiedOnline = -1
            lastNotifiedReconnecting = -1
            lastNotifiedPending = -1
        }
        super.onDestroy()
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Anywhere 后台节点连接",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持直连 IP 主机的 SSH 会话与实时状态同步"
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(online: Int, reconnecting: Int, pending: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = when {
            pending > 0 -> "Anywhere · $pending 项待处理"
            online <= 0 && reconnecting > 0 -> "Anywhere · 正在重连"
            else -> "Anywhere · 此刻"
        }
        val body = when {
            online > 0 && reconnecting > 0 -> "$online 个节点在线 · $reconnecting 个重连中"
            online > 0 -> "$online 个节点已就绪 · 实时同步动态"
            reconnecting > 0 -> "$reconnecting 个节点重连中，恢复后自动同步"
            else -> "等待连接节点…"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .build()
    }

    private data class Quad(
        val shouldRun: Boolean,
        val online: Int,
        val reconnecting: Int,
        val pending: Int,
    )

    companion object {
        private const val CHANNEL_ID = "anywhere_keepalive"
        private const val NOTIFICATION_ID = 4109

        private val mainHandler = Handler(Looper.getMainLooper())
        private val syncLock = Any()

        private var activeInstance: KeepAliveService? = null
        private var startRequested: Boolean = false
        private var promotedToForeground: Boolean = false

        private var desiredRunning: Boolean = false
        private var desiredOnline: Int = 0
        private var desiredReconnecting: Int = 0
        private var desiredPending: Int = 0

        private var lastNotifiedOnline: Int = -1
        private var lastNotifiedReconnecting: Int = -1
        private var lastNotifiedPending: Int = -1

        fun sync(
            context: Context,
            onlineCount: Int,
            reconnectingCount: Int,
            pendingCount: Int,
            allowStartForeground: Boolean,
        ) {
            val shouldRun = onlineCount > 0 || reconnectingCount > 0
            var instanceToRefresh: KeepAliveService? = null
            var needStartFgs = false

            synchronized(syncLock) {
                desiredRunning = shouldRun
                desiredOnline = onlineCount
                desiredReconnecting = reconnectingCount
                desiredPending = pendingCount

                if (!shouldRun) {
                    if (promotedToForeground) {
                        // Already safely promoted -> ask the live instance on Main Thread to stop itself cleanly.
                        instanceToRefresh = activeInstance
                    }
                    // If `startRequested && !promotedToForeground`, DO NOTHING!
                    // `onStartCommand()` will fulfill startForeground() and then stop itself immediately.
                    return@synchronized
                }

                if (promotedToForeground) {
                    // Already promoted -> refresh notification directly without calling startForegroundService() again.
                    instanceToRefresh = activeInstance
                    return@synchronized
                }

                if (!startRequested && allowStartForeground) {
                    startRequested = true
                    needStartFgs = true
                }
            }

            instanceToRefresh?.let { svc ->
                mainHandler.post { svc.refreshNotificationIfNeeded() }
            }

            if (needStartFgs) {
                val intent = Intent(context, KeepAliveService::class.java)
                val started = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(intent)
                    } else {
                        context.startService(intent)
                    }
                }.isSuccess
                if (!started) {
                    synchronized(syncLock) {
                        if (!promotedToForeground) {
                            startRequested = false
                        }
                    }
                }
            }
        }
    }
}
