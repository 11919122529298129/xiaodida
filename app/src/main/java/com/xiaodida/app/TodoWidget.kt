package com.xiaodida.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 桌面小组件「下一件事」（V1.3 / N-01）
 * - 只读 SharedPreferences("xiaodida") 的 "data" JSON，与主界面同源，不触发同步、不访问网络
 * - 系统 AppWidgetManager 按 updatePeriodMillis 定时刷新；主界面数据变更后由
 *   TodoWidget.refreshWidget(context) 主动刷新，无常驻前台 Service
 * - RemoteViews 仅使用 TextView / LinearLayout / Button 等基础控件
 */
class TodoWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        super.onUpdate(context, manager, ids)
        refreshWidget(context)
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        refreshWidget(context)
    }

    companion object {
        /** 与主界面 handleFocusTaskIntent 对齐：点开某条任务时带上它的 id */
        const val EXTRA_FOCUS_TASK_ID = "focusTaskId"
        /** 可选：主界面若实现「小组件一键完成」，读取此 id 直接勾选；未实现时也会被 focusTaskId 定位 */
        const val EXTRA_COMPLETE_TASK_ID = "widgetCompleteTaskId"

        private const val MAX_ROWS = 3
        private const val PREF_NAME = "xiaodida"
        private const val PREF_KEY = "data"

        /** 供 MainActivity 在任何数据变更（增/删/勾选/同步/导入）后主动刷新小组件 */
        fun refreshWidget(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, TodoWidget::class.java))
                if (ids.isEmpty()) return
                val views = buildViews(context)
                for (id in ids) manager.updateAppWidget(id, views)
            } catch (e: Exception) {
                // 小组件刷新失败绝不拖垮主流程
            }
        }

        private data class Picked(
            val id: String, val title: String, val meta: String, val overdue: Boolean,
            val dueKey: String, val timeKey: String, val priority: Int
        )

        private data class PickResult(val total: Int, val undone: Int, val items: List<Picked>)

        private fun buildViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_todo)
            for (i in 0 until MAX_ROWS) views.setViewVisibility(rowId(i), View.GONE)
            views.setViewVisibility(R.id.widget_empty, View.VISIBLE)
            views.setTextViewText(R.id.widget_empty, "想到就记，一句话就行")
            views.setOnClickPendingIntent(R.id.widget_root, openAppIntent(context, 900, null, false))

            val raw = try {
                context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(PREF_KEY, null)
            } catch (e: Exception) {
                null
            }
            if (raw.isNullOrBlank()) return views

            val result = try {
                pickTasks(JSONObject(raw))
            } catch (e: Exception) {
                views.setTextViewText(R.id.widget_empty, "小滴答 · 打开查看任务")
                return views
            }

            if (result.items.isEmpty()) {
                views.setTextViewText(
                    R.id.widget_empty,
                    if (result.total == 0) "想到就记，一句话就行" else "今天都做完啦"
                )
                return views
            }

            views.setViewVisibility(R.id.widget_empty, View.GONE)
            for (i in result.items.indices) {
                val t = result.items[i]
                val row = rowId(i)
                views.setViewVisibility(row, View.VISIBLE)
                views.setTextViewText(titleId(i), t.title)
                views.setTextViewText(metaId(i), t.meta)
                views.setTextColor(metaId(i), if (t.overdue) 0xFFFF8A80.toInt() else 0xFFCFD6E4.toInt())
                views.setOnClickPendingIntent(row, openAppIntent(context, i, t.id, false))
                views.setOnClickPendingIntent(doneId(i), openAppIntent(context, 100 + i, t.id, true))
            }
            return views
        }

        /** 与 Main 端 renderNextCard / pickNextTask 同一套排序：截止近优先、同时间优先级高优先、逾期自然靠前 */
        private fun pickTasks(root: JSONObject): PickResult {
            val arr: JSONArray = root.optJSONArray("tasks") ?: JSONArray()
            var total = 0
            var undone = 0
            val list = ArrayList<Picked>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                if (obj == null) continue
                total++
                if (obj.optBoolean("done", false)) continue
                undone++
                val id = obj.optString("id", "")
                if (id.isEmpty()) continue
                val title = obj.optString("title", "").ifEmpty { "未命名任务" }
                val dueDate = obj.optString("dueDate", "")
                val dueTime = obj.optString("dueTime", "")
                val priority = obj.optInt("priority", 0)
                val diff = dayDiff(dueDate)
                list.add(
                    Picked(
                        id = id,
                        title = title,
                        meta = buildMeta(relativeTime(diff, dueTime), priority),
                        overdue = diff < 0,
                        dueKey = if (dueDate.isEmpty()) "9999-12-31" else dueDate,
                        timeKey = if (dueTime.isEmpty()) "23:59" else dueTime,
                        priority = priority
                    )
                )
            }
            val sorted = list.sortedWith(
                compareBy<Picked> { it.dueKey }
                    .thenBy { it.timeKey }
                    .thenByDescending { it.priority }
            )
            return PickResult(total, undone, ArrayList(sorted.take(MAX_ROWS)))
        }

        private fun buildMeta(timeText: String, priority: Int): String =
            if (priority >= 3) "$timeText · 高优先" else timeText

        /** 相对时间：今天显示「今天 15:00」、明天「明天」、逾期「逾期 N 天」、无日期「随时」 */
        private fun relativeTime(diff: Long, dueTime: String): String {
            if (diff == Long.MAX_VALUE) return "随时"
            val suffix = if (dueTime.isEmpty()) "" else " $dueTime"
            return when {
                diff < 0 -> "逾期${-diff}天"
                diff == 0L -> "今天$suffix"
                diff == 1L -> "明天"
                else -> SimpleDateFormat("MM-dd", Locale.getDefault()).format(
                    Calendar.getInstance().apply { add(Calendar.DATE, diff.toInt()) }.time
                )
            }
        }

        /** 返回距今天的天数：负数=逾期；无日期/解析失败返回 Long.MAX_VALUE（排最后） */
        private fun dayDiff(dueDate: String): Long {
            if (dueDate.isEmpty()) return Long.MAX_VALUE
            return try {
                val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).parse(dueDate)
                    ?: return Long.MAX_VALUE
                val today = Calendar.getInstance()
                today.set(Calendar.HOUR_OF_DAY, 0)
                today.set(Calendar.MINUTE, 0)
                today.set(Calendar.SECOND, 0)
                today.set(Calendar.MILLISECOND, 0)
                val due = Calendar.getInstance()
                due.time = parsed
                due.set(Calendar.HOUR_OF_DAY, 0)
                due.set(Calendar.MINUTE, 0)
                due.set(Calendar.SECOND, 0)
                due.set(Calendar.MILLISECOND, 0)
                Math.round((due.timeInMillis - today.timeInMillis).toDouble() / 86_400_000.0)
            } catch (e: Exception) {
                Long.MAX_VALUE
            }
        }

        private fun openAppIntent(
            context: Context, requestCode: Int, taskId: String?, complete: Boolean
        ): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (taskId != null) {
                    putExtra(EXTRA_FOCUS_TASK_ID, taskId)
                    if (complete) putExtra(EXTRA_COMPLETE_TASK_ID, taskId)
                }
            }
            return PendingIntent.getActivity(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun rowId(i: Int): Int = when (i) {
            0 -> R.id.widget_row_1
            1 -> R.id.widget_row_2
            else -> R.id.widget_row_3
        }

        private fun titleId(i: Int): Int = when (i) {
            0 -> R.id.widget_title_1
            1 -> R.id.widget_title_2
            else -> R.id.widget_title_3
        }

        private fun metaId(i: Int): Int = when (i) {
            0 -> R.id.widget_meta_1
            1 -> R.id.widget_meta_2
            else -> R.id.widget_meta_3
        }

        private fun doneId(i: Int): Int = when (i) {
            0 -> R.id.widget_done_1
            1 -> R.id.widget_done_2
            else -> R.id.widget_done_3
        }
    }
}
