package com.xiaodida.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

/**
 * 提醒调度器：用 AlarmManager 在 dueDateTime - remind 分钟 触发通知。
 * 数据从 SharedPreferences 读取（与 MainActivity 共用 "xiaodida/data"）。
 */
object ReminderScheduler {

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("xiaodida", Context.MODE_PRIVATE)

    private fun alarmManager(ctx: Context) = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun piFlags() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        else PendingIntent.FLAG_UPDATE_CURRENT

    /** 为单个任务调度提醒 */
    fun schedule(ctx: Context, task: JSONObject) {
        val id = task.optString("id", "")
        val date = task.optString("dueDate", "")
        val time = task.optString("dueTime", "")
        val done = task.optBoolean("done", false)
        val notified = task.optBoolean("notified", false)
        if (id.isEmpty() || date.isEmpty() || time.isEmpty() || done || notified) return

        val remind = task.optInt("remind", 15)
        val triggerAt = computeTrigger(date, time, remind) ?: return
        if (triggerAt <= System.currentTimeMillis()) return  // 已过期不调度

        val intent = Intent(ctx, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_REMIND
            putExtra(ReminderReceiver.EXTRA_ID, id)
            putExtra(ReminderReceiver.EXTRA_TITLE, task.optString("title", ""))
            putExtra(ReminderReceiver.EXTRA_TIME, time)
        }
        val pi = PendingIntent.getBroadcast(ctx, id.hashCode(), intent, piFlags())
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager(ctx).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                alarmManager(ctx).setExact(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (e: Exception) {
            // 部分 ROM 限制精确闹钟，降级为 set
            try { alarmManager(ctx).set(AlarmManager.RTC_WAKEUP, triggerAt, pi) } catch (ignored: Exception) {}
        }
    }

    /** 取消某个任务的提醒 */
    fun cancel(ctx: Context, taskId: String) {
        val intent = Intent(ctx, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_REMIND
        }
        val pi = PendingIntent.getBroadcast(ctx, taskId.hashCode(), intent, piFlags())
        try { alarmManager(ctx).cancel(pi) } catch (e: Exception) {}
    }

    /** 开机后重建所有未完成提醒 */
    fun rescheduleAll(ctx: Context) {
        try {
            val raw = prefs(ctx).getString("data", null) ?: return
            val o = JSONObject(raw)
            val arr = o.optJSONArray("tasks") ?: return
            for (i in 0 until arr.length()) schedule(ctx, arr.getJSONObject(i))
        } catch (e: Exception) {}
    }

    /** dueDate + dueTime - remind 分钟的毫秒时间戳 */
    private fun computeTrigger(date: String, time: String, remind: Int): Long? {
        return try {
            val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            val cal = Calendar.getInstance()
            cal.time = sdf.parse("$date $time") ?: return null
            cal.add(Calendar.MINUTE, -remind)
            cal.timeInMillis
        } catch (e: Exception) { null }
    }
}
