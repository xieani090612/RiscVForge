package dev.riscvforge.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import dev.riscvforge.app.ui.MainActivity

/**
 * 前台服务：模拟运行时保活，避免被系统回收。
 *
 * 不做实际模拟逻辑（那在 ViewModel 里），只负责：
 *   - 挂一个常驻通知显示"正在运行"
 *   - 点通知回到主界面
 *   - 停止时撤掉通知
 */
class EmulationService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> startForeground(NOTIF_ID, buildNotification())
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "模拟运行",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "RISC-V 固件正在运行" }
            nm.createNotificationChannel(ch)
        }

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, EmulationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL_ID)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)

        return builder
            .setContentTitle("RiscVForge")
            .setContentText("RISC-V 固件运行中")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(null, "停止", stop).build()
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "emulation"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "dev.riscvforge.app.STOP_EMULATION"

        fun start(ctx: Context) {
            val i = Intent(ctx, EmulationService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, EmulationService::class.java))
        }
    }
}
