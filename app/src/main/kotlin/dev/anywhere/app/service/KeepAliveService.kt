package dev.anywhere.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import dev.anywhere.app.MainActivity
import dev.anywhere.app.R

/**
 * Lightweight foreground keep-alive service so direct SSH sockets survive screen-off and
 * the notification tray displays live online IP nodes + pending attention counts.
 */
class KeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel()
        val online = intent?.getIntExtra(EXTRA_ONLINE, 0) ?: 0
        val pending = intent?.getIntExtra(EXTRA_PENDING, 0) ?: 0
        startForeground(NOTIFICATION_ID, buildNotification(online, pending))
        return START_STICKY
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

    private fun buildNotification(online: Int, pending: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (pending > 0) "Anywhere · $pending 项待处理" else "Anywhere · 此刻"
        val body = if (online > 0) "$online 个节点已就绪 · 实时同步动态" else "等待连接节点…"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "anywhere_keepalive"
        private const val NOTIFICATION_ID = 4109
        private const val ACTION_STOP = "dev.anywhere.STOP"
        private const val EXTRA_ONLINE = "online"
        private const val EXTRA_PENDING = "pending"

        @Volatile
        private var lastOnline: Int = -1
        @Volatile
        private var lastPending: Int = -1

        fun sync(context: Context, onlineCount: Int, pendingCount: Int) {
            // Skip redundant Binder IPC / NotificationManager churn when counts haven't changed
            if (onlineCount == lastOnline && pendingCount == lastPending) return
            lastOnline = onlineCount
            lastPending = pendingCount
            runCatching {
                if (onlineCount <= 0) {
                    val stop = Intent(context, KeepAliveService::class.java).setAction(ACTION_STOP)
                    context.startService(stop)
                    return
                }
                val intent = Intent(context, KeepAliveService::class.java)
                    .putExtra(EXTRA_ONLINE, onlineCount)
                    .putExtra(EXTRA_PENDING, pendingCount)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}
