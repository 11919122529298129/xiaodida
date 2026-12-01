package com.xiaodida.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONArray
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
        const val ACTION_DATA_CHANGED = "com.xiaodida.app.DATA_CHANGED"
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
            Intent.ACTION_BOOT_COMPLETED -> { ReminderScheduler.rescheduleAll(context); return }   // 兼容旧路径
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
        // 标记已提醒，避免重启/重调度时重复弹同一个通知
        try {
            val data = readData(context)
            val arr = data.optJSONArray("tasks") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                if (t.optString("id") == taskId) { t.put("notified", true); break }
            }
            writeData(context, data)
            context.sendBroadcast(Intent(ACTION_DATA_CHANGED).setPackage(context.packageName))
        } catch (e: Exception) {}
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
        val trigger = System.currentTimeMillis() + 10 * 60 * 1000L
        ReminderScheduler.arm(context, trigger, pi)
    }

    /** 开机后补发"错过的提醒"通知 */
    fun notifyMissed(context: Context, title: String, whenText: String, taskId: String) {
        createChannel(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("focusTaskId", taskId)
        }
        val pi = PendingIntent.getActivity(context, taskId.hashCode(), openIntent, piFlags())
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("⏰ 错过的提醒：$title")
            .setContentText("原定 $whenText，还没做吗？")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true).setContentIntent(pi).build()
        try { nm.notify((taskId + "missed").hashCode(), n) } catch (e: Exception) {}
    }

    /** 重复任务下一次日期（与 App 内 nextOccurrence 一致） */
    private fun nextOccurrence(dateStr: String, repeat: String): String {
        if (dateStr.isEmpty() || repeat == "none") return ""
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        val cal = Calendar.getInstance()
        try { cal.time = sdf.parse(dateStr) } catch (e: Exception) { return dateStr }
        when (repeat) {
            "daily" -> cal.add(Calendar.DATE, 1)
            "weekdays" -> { do { cal.add(Calendar.DATE, 1) } while (cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY || cal.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY) }
            "weekly" -> cal.add(Calendar.DATE, 7)
            "monthly" -> cal.add(Calendar.MONTH, 1)
            else -> return ""
        }
        return sdf.format(cal.time)
    }

    /** 通知里点"完成"：标记完成 + 生成重复下一次 + 取消所有闹钟（App 未打开也生效） */
    private fun handleDone(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra(EXTRA_ID) ?: return
        val data = readData(context)
        val arr = data.optJSONArray("tasks") ?: return
        val now = System.currentTimeMillis()
        var completed: JSONObject? = null
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            if (t.optString("id") == taskId) {
                // 已完成的陈旧通知重复点击：只取消闹钟/隐藏通知，绝不重复生成下一次
                if (t.optBoolean("done", false)) {
                    cancelAllAlarms(context, taskId)
                    try { (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(taskId.hashCode()) } catch (e: Exception) {}
                    return
                }
                t.put("done", true)
                t.put("updatedAt", now)
                t.put("completedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault()).format(Date()))
                completed = t
                break
            }
        }
        // 重复任务：生成下一次（与 App 内 toggleTask 一致，保证重复链不断）
        if (completed != null) {
            val repeat = completed.optString("repeat", "none")
            if (repeat != "none" && repeat.isNotEmpty()) {
                val nextDate = nextOccurrence(completed.optString("dueDate", ""), repeat)
                if (nextDate.isNotEmpty()) {
                    val next = JSONObject()
                    next.put("id", "${now}_${(1000..9999).random()}")
                    next.put("title", completed.optString("title", ""))
                    next.put("done", false)
                    next.put("dueDate", nextDate)
                    next.put("dueTime", completed.optString("dueTime", ""))
                    next.put("remind", completed.optInt("remind", 15))
                    next.put("priority", completed.optInt("priority", 0))
                    next.put("listId", completed.optString("listId", "inbox"))
                    next.put("note", completed.optString("note", ""))
                    next.put("repeat", repeat)
                    next.put("completedAt", "")
                    next.put("notified", false)
                    next.put("updatedAt", now + 1)
                    // 子任务重置未完成
                    val nextSubs = JSONArray()
                    val oldSubs = completed.optJSONArray("subtasks") ?: JSONArray()
                    for (k in 0 until oldSubs.length()) {
                        val s = oldSubs.optJSONObject(k) ?: continue
                        val ns = JSONObject()
                        ns.put("id", "${now}_${k}_${(1000..9999).random()}")
                        ns.put("title", s.optString("title", ""))
                        ns.put("done", false)
                        nextSubs.put(ns)
                    }
                    next.put("subtasks", nextSubs)
                    arr.put(next)
                    scheduleFromReceiver(context, next)
                }
            }
        }
        writeData(context, data)
        // 通知运行中的 Activity：立即重载磁盘 + 推送同步，避免前台内存旧数据覆盖 & done 不同步
        try { context.sendBroadcast(Intent(ACTION_DATA_CHANGED).setPackage(context.packageName)) } catch (e: Exception) {}
        cancelAllAlarms(context, taskId)
        try { (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(taskId.hashCode()) } catch (e: Exception) {}
    }

    /** 取消某任务的所有相关闹钟（普通/贪睡/完成三个 requestCode） */
    private fun cancelAllAlarms(context: Context, taskId: String) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        for (suffix in listOf("", "snooze", "done")) {
            val cancelIntent = Intent(context, ReminderReceiver::class.java).apply { action = ACTION_REMIND }
            val pi = PendingIntent.getBroadcast(context, (taskId + suffix).hashCode(), cancelIntent, piFlags())
            try { am.cancel(pi) } catch (e: Exception) {}
        }
    }

    /** 从 Receiver 给任务调度提醒（复用与 MainActivity 一致的规则） */
    private fun scheduleFromReceiver(context: Context, task: JSONObject) {
        val id = task.optString("id", "")
        val date = task.optString("dueDate", "")
        val time = task.optString("dueTime", "")
        if (id.isEmpty() || date.isEmpty() || time.isEmpty() || task.optBoolean("done", false)) return
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val cal = Calendar.getInstance()
        try { cal.time = sdf.parse("$date $time") } catch (e: Exception) { return }
        cal.add(Calendar.MINUTE, -task.optInt("remind", 15))
        if (cal.timeInMillis <= System.currentTimeMillis()) return
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_REMIND
            putExtra(EXTRA_ID, id)
            putExtra(EXTRA_TITLE, task.optString("title", ""))
            putExtra(EXTRA_TIME, time)
        }
        val pi = PendingIntent.getBroadcast(context, id.hashCode(), intent, piFlags())
        ReminderScheduler.arm(context, cal.timeInMillis, pi)   // 统一调度，含权限降级
    }
}
