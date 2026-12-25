package com.gs.payment.plugin.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.gs.payment.plugin.R
import com.gs.payment.plugin.utils.LanguageManager
import com.gs.payment.plugin.work.RestartWatchWorker
import java.util.concurrent.TimeUnit

/**
 * 支付服务
 * @author chyi
 * @date 2026/1/4
 */
class PaymentService : Service() {

    companion object {
        private const val CHANNEL_ID = "payment_service_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "PaymentService"

        fun start(context: Context) {
            val intent = Intent(context, PaymentService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, PaymentService::class.java)
            context.stopService(intent)
        }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LanguageManager.applyLocale(base))
    }

    @SuppressLint("ForegroundServiceType")
    override fun onCreate() {
        super.onCreate()
        // 启动前台服务；Android 14+ 必须显式声明 foregroundServiceType
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return super.onStartCommand(intent, flags, startId)
    }

    private fun buildNotification(): Notification {
        // Android 8.0+ 必须创建通知渠道
        createNotificationChannel()

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.payment_service_running))
            .setContentText(getString(R.string.payment_service_task_running))
            .setSmallIcon(R.drawable.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.payment_service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.payment_service_channel_description)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        // 启动重启任务
        restartWork(this)
    }

    private fun restartWork(context: Context) {
        val workRequest = OneTimeWorkRequestBuilder<RestartWatchWorker>()
            .setInitialDelay(10, TimeUnit.SECONDS) // 延时10秒
            .build()

        WorkManager.getInstance(context).enqueue(workRequest)
    }
}