package com.sora.geysermobile.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.sora.geysermobile.GeyserApp
import com.sora.geysermobile.MainActivity
import com.sora.geysermobile.R

/**
 * Keeps the Geyser process alive while the player is in Minecraft. The proxy has to survive the activity going away,
 * and MIUI in particular kills anything without a visible foreground notification.
 */
class ProxyService : Service() {

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            (application as GeyserApp).runtime.stop()
            stopSelf()
            return START_NOT_STICKY
        }

        val app = application as GeyserApp
        val account = app.store.selectedAccount
        val server = app.store.selectedServer

        startForeground(NOTIFICATION_ID, buildNotification(server?.display, account?.name))

        if (account == null || server == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!app.runtime.running.value) {
            // start() probes su (which can show the superuser prompt) and unpacks nothing else, so keep it off the
            // main thread
            Thread({
                val started = runCatching {
                    app.runtime.start(
                        server,
                        account,
                        shareOnLan = app.store.shareOnLan,
                        geyserBuildId = app.store.geyserBuildId,
                    )
                }.getOrDefault(false)
                // Do not keep a "running" notification on screen when the JVM never came up
                if (!started) stopSelf()
            }, "proxy-start").start()
        }

        // Not sticky: a restart without its state would just fail to bind the port anyway
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(server: String?, account: String?): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ProxyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("间歇泉正在运行")
            .setContentText(
                listOfNotNull(server, account?.let { "账号 $it" }).joinToString(" · ").ifEmpty { "等待连接" }
            )
            .setContentIntent(open)
            .addAction(0, "停止", stop)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "代理运行状态", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "间歇泉运行时的常驻通知"
                    setShowBadge(false)
                }
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "proxy"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "com.sora.geysermobile.STOP"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, ProxyService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ProxyService::class.java).setAction(ACTION_STOP))
        }
    }
}
