package com.xiaodida.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 系统广播接收器：开机 / 时间变更 / 时区变更 / 日期变更时重建所有提醒。
 * 只有这个 Receiver 导出（接系统广播）；内部提醒广播由不导出的 ReminderReceiver 处理。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.TIME_SET",
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_DATE_CHANGED -> {
                // 时间/时区变了，先取消旧闹钟再按新时间重排，避免提醒时点错乱
                ReminderScheduler.rescheduleAll(context)
            }
        }
    }
}
