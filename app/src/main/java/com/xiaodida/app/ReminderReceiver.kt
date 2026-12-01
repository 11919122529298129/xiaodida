package com.xiaodida.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

/**
 * 到点提醒广播接收器：
 * - com.xiaodida.app.REMIND：弹通知，带"完成 / 10分钟后再提醒"动作
 * - com.xiaodida.app.SNOOZE：贪睡 10 分钟再提醒
 * - com.xiaodida.app.DONE_REMIND：通知里点"完成"，直接标记任务完成
 * - 开机广播：重建所有提醒
 */
class ReminderReceiver : BroadcastReceiver() {

    companion object {
        const val CHANNEL_ID = "xiaodida_remind"
        const val ACTION_REMIND = "com.xiaodida.app.REMIND"
        const val ACTION_SNOOZE = "com.xiaodida.app.SNOOZE"
        const val ACTION_DONE = "com.xiaodida.app.DONE_REMIND"
        const val EXTRA_ID = "taskId"
        const val EXTRA_TITLE = "taskTitle"
        const val EXTRA_TIME = "taskTime"
        const val EXTRA_SNOOZE_COUNT = "snoozeCount"
        const val MAX_SNOOZE = 3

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

        private fun piFlags() =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            else PendingIntent.FLAG_UPDATE_CURRENT

        /** 读取本机数据 */
        private fun readData(context: Context): JSONObject {
            val raw = context.getSharedPreferences("xiaodida", Context.MODE_PRIVATE).getString("data", null)
            return try { if (raw != null) JSONObject(raw) else JSONObject() } catch (e: Exception) { JSONObject() }
        }

        /** 写回本机数据 */
        private fun writeData(context: Context, data: JSONObject) {
            try {
                context.getSharedPreferences("xiaodida", Context.MODE_PRIVATE)
                    .edit().putString("data", data.toString()).apply()
            } catch (e: Exception) {}
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> { ReminderScheduler.rescheduleAll(context); return }
            ACTION_SNOOZE -> { handleSnooze(context, intent); return }
            ACTION_DONE -> { handleDone(context, intent); return }
            ACTION_REMIND -> showNotification(context, intent)
        }
    }

    private fun showNotification(context: Context, intent: Intent) {
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "该做一件事了"
        val time = intent.getStringExtra(EXTRA_TIME) ?: ""
        val taskId = intent.getStringExtra(EXTRA_ID) ?: ""
        val snoozeCount = intent.getIntExtra(EXTRA_SNOOZE_COUNT, 0)

        createChannel(context)
        // 点通知 → 打开 App 并定位任务
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("focusTaskId", taskId)
        }
        val pi = PendingIntent.getActivity(context, taskId.hashCode(), openIntent, piFlags())

        // "完成"动作
        val doneIntent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_DONE; putExtra(EXTRA_ID, taskId)
        }
        val donePi = PendingIntent.getBroadcast(context, (taskId + "done").hashCode(), doneIntent, piFlags())

        // "10分钟后再提醒"动作（超过上限则不显示）
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(if (snoozeCount > 0) "⚠ 还没做：$title" else "小滴答 · 该做了！")
            .setContentText(if (time.isEmpty()) title else "$title（$time）")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .addAction(android.R.drawable.ic_menu_save, "完成", donePi)

        if (snoozeCount < MAX_SNOOZE) {
            val snoozeIntent = Intent(context, ReminderReceiver::class.java).apply {
                action = ACTION_SNOOZE
                putExtra(EXTRA_ID, taskId)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TIME, time)
                putExtra(EXTRA_SNOOZE_COUNT, snoozeCount + 1)
            }
            val snoozePi = PendingIntent.getBroadcast(context, (taskId + "snooze").hashCode(), snoozeIntent, piFlags())
            builder.addAction(android.R.drawable.ic_menu_revert, "10分钟后再提醒", snoozePi)
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try { nm.notify(taskId.hashCode(), builder.build()) } catch (e: Exception) {}
    }

    /** 贪睡：10 分钟后重新调度同一提醒 */
    private fun handleSnooze(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra(EXTRA_ID) ?: return
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "该做一件事了"
        val time = intent.getStringExtra(EXTRA_TIME) ?: ""
        val count = intent.getIntExtra(EXTRA_SNOOZE_COUNT, 1)
        // 用 AlarmManager 设 10 分钟后再次提醒
        val next = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_REMIND
            putExtra(EXTRA_ID, taskId)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_TIME, time)
            putExtra(EXTRA_SNOOZE_COUNT, count)
        }
        val pi = PendingIntent.getBroadcast(context, taskId.hashCode(), next, piFlags())
        val am = context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        val trigger = System.currentTimeMillis() + 10 * 60 * 1000L
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, trigger, pi)
            else am.setExact(android.app.AlarmManager.RTC_WAKEUP, trigger, pi)
        } catch (e: Exception) {
            try { am.set(android.app.AlarmManager.RTC_WAKEUP, trigger, pi) } catch (ignored: Exception) {}
        }
    }

    /** 通知里点"完成"：直接改数据标记完成（App 未打开也能生效） */
    private fun handleDone(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra(EXTRA_ID) ?: return
        val data = readData(context)
        val arr = data.optJSONArray("tasks") ?: return
        var found = false
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            if (t.optString("id") == taskId) {
                t.put("done", true)
                t.put("updatedAt", System.currentTimeMillis())
                t.put("completedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault()).format(Date()))
                found = true
                break
            }
        }
        if (found) writeData(context, data)
        // 取消后续闹钟
        val cancelIntent = Intent(context, ReminderReceiver::class.java).apply { action = ACTION_REMIND }
        val pi = PendingIntent.getBroadcast(context, taskId.hashCode(), cancelIntent, piFlags())
        try { (context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).cancel(pi) } catch (e: Exception) {}
        // 隐藏通知
        try { (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(taskId.hashCode()) } catch (e: Exception) {}
    }
}
