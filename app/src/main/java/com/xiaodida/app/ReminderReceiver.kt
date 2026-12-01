package com.xiaodida.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * 到点提醒广播接收器：
 * - 收到 com.xiaodida.app.REMIND 时，弹出系统通知
 * - 收到开机广播时，重新调度所有未完成的提醒
 */
class ReminderReceiver : BroadcastReceiver() {

    companion object {
        const val CHANNEL_ID = "xiaodida_remind"
        const val ACTION_REMIND = "com.xiaodida.app.REMIND"
        const val EXTRA_ID = "taskId"
        const val EXTRA_TITLE = "taskTitle"
        const val EXTRA_TIME = "taskTime"

        fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val ch = NotificationChannel(
                        CHANNEL_ID, "小滴答提醒",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "待办到点提醒"
                        enableVibration(true)
                    }
                    nm.createNotificationChannel(ch)
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            // 开机后由 MainActivity 的静态工具重建闹钟（见 ReminderScheduler）
            ReminderScheduler.rescheduleAll(context)
            return
        }
        if (intent.action == ACTION_REMIND) {
            val title = intent.getStringExtra(EXTRA_TITLE) ?: "该做一件事了"
            val time = intent.getStringExtra(EXTRA_TIME) ?: ""
            val taskId = intent.getStringExtra(EXTRA_ID) ?: ""

            createChannel(context)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("focusTaskId", taskId)
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            else PendingIntent.FLAG_UPDATE_CURRENT
            val pi = PendingIntent.getActivity(context, taskId.hashCode(), openIntent, piFlags)

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("小滴答 · 该做了！")
                .setContentText(if (time.isEmpty()) title else "$title（$time）")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            try {
                nm.notify(taskId.hashCode(), notification)
            } catch (e: Exception) {
                // 某些定制 ROM 可能限制通知，忽略
            }
        }
    }
}
