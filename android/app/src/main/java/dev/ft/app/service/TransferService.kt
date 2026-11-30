package dev.ft.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat
import dev.ft.app.MainActivity
import dev.ft.app.state.RecvController
import dev.ft.app.state.SendController

/** 前台服务：仅用于在后台保持传输进程存活，进度仍在应用内查看 */
class TransferService : Service() {

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "文件传输",
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            SendController.cancel()
            RecvController.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("ft 文件传输")
            .setContentText("正在传输文件，点击返回应用")
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "ft-transfer"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "dev.ft.app.STOP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, TransferService::class.java),
            )
        }

        /** 发送与接收都结束后再关闭前台服务 */
        fun stopIfIdle(context: Context) {
            if (!SendController.isRunning() && !RecvController.isRunning()) {
                runCatching { context.stopService(Intent(context, TransferService::class.java)) }
            }
        }
    }
}
