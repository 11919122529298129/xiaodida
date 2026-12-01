package com.xiaodida.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 系统分享速记入口（产品 V1.3 · N-02）。
 * 用户在微信/浏览器等 App 选中文字 → 分享 → "记到小滴答"，一步生成任务。
 * 纯本地：直接读写 SharedPreferences("xiaodida") 的 "data"，并调度系统提醒。
 * parseQuick 与 MainActivity 保持一致（团长后续可抽取公共纯函数统一两处）。
 */
class ShareActivity : AppCompatActivity() {

    private data class Parsed(val title: String, val dueDate: String, val dueTime: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val incoming = intent ?: run { finish(); return }
        if (incoming.action != Intent.ACTION_SEND) { finish(); return }

        // 空文本不生成任务
        val raw = (incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: "").trim()
        if (raw.isEmpty()) {
            Toast.makeText(this, "没有可记录的文字", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 超长文本截断到 200 字
        var text = raw
        var truncated = false
        if (text.length > 200) {
            text = text.substring(0, 200)
            truncated = true
        }

        val p = parseQuick(text)
        if (p.title.isEmpty()) {
            Toast.makeText(this, "没识别到任务内容", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 只写了时间没写日期 → 默认今天；时间点已过则取明天（与 MainActivity.addTask 一致）
        var dueDate = p.dueDate
        var whenHint = ""
        if (dueDate.isEmpty() && p.dueTime.isNotEmpty()) {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            val now = Calendar.getInstance()
            val todayStr = sdf.format(now.time)
            val parts = p.dueTime.split(":")
            val tCal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, parts.getOrNull(0)?.toInt() ?: 0)
                set(Calendar.MINUTE, parts.getOrNull(1)?.toInt() ?: 0)
            }
            if (tCal.timeInMillis <= now.timeInMillis) now.add(Calendar.DATE, 1)
            dueDate = sdf.format(now.time)
            whenHint = "已设为${if (dueDate == todayStr) "今天" else "明天"} ${p.dueTime}，会提醒你"
        }

        // 完整任务结构，与 MainActivity.Task / taskToJson 一致（schemaVersion=2）
        val task = JSONObject().apply {
            put("id", UUID.randomUUID().toString())
            put("title", p.title)
            put("done", false)
            put("dueDate", dueDate)
            put("dueTime", p.dueTime)
            put("remind", 15)
            put("priority", 0)
            put("listId", "inbox")
            put("note", "")
            put("repeat", "none")
            put("completedAt", "")
            put("notified", false)
            put("createdAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault()).format(Date()))
            put("updatedAt", System.currentTimeMillis())
            put("subtasks", JSONArray())
        }

        val saved = saveTask(task)
        // 有日期+时间才调度；schedule 内部会过滤已过期任务
        if (saved && dueDate.isNotEmpty() && p.dueTime.isNotEmpty()) {
            try { ReminderScheduler.schedule(this, task) } catch (ignored: Exception) {}
        }

        val feedback = buildString {
            append(if (saved) "已记下：${p.title}" else "速记已暂存，未能写入本机")
            if (whenHint.isNotEmpty()) append("\n$whenHint")
            if (truncated) append("\n内容过长，已截取前 200 字")
            if (!saved) append("\n本地数据异常，原始副本已保留")
        }
        Toast.makeText(this, feedback, Toast.LENGTH_LONG).show()

        showConfirmation(if (saved) p.title else "（未写入）${p.title}", dueDate, p.dueTime, saved)
    }

    /**
     * 写入 SharedPreferences("xiaodida") 的 "data"，同步 commit() 防进程被杀丢数据。
     * 已有数据原样保留 lists/templates/deletions；损坏时先备份原始串再写入，避免静默毁数据。
     */
    private fun saveTask(task: JSONObject): Boolean {
        val prefs = getSharedPreferences("xiaodida", Context.MODE_PRIVATE)
        val raw = prefs.getString("data", null)
        val root = if (raw.isNullOrEmpty()) {
            JSONObject()
        } else {
            try {
                JSONObject(raw)
            } catch (e: Exception) {
                // 与 MainActivity 数据损坏保护同款 key，留原始副本供恢复
                try { prefs.edit().putString("data_corrupt_${System.currentTimeMillis()}", raw).apply() } catch (ignored: Exception) {}
                JSONObject()
            }
        }
        val tasks = root.optJSONArray("tasks") ?: JSONArray().also { root.put("tasks", it) }
        tasks.put(task)
        if (root.optJSONArray("lists") == null) root.put("lists", JSONArray())
        if (root.optJSONArray("templates") == null) root.put("templates", JSONArray())
        if (root.optJSONObject("deletions") == null) root.put("deletions", JSONObject())
        root.put("schemaVersion", 2)
        return try {
            prefs.edit().putString("data", root.toString()).commit()
        } catch (e: Exception) {
            false
        }
    }

    /** 简洁确认界面：展示已记录内容，点"完成"或按返回即回到原 App */
    private fun showConfirmation(title: String, dueDate: String, dueTime: String, saved: Boolean) {
        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((24 * dp).toInt(), (28 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt())
        }
        root.addView(TextView(this).apply {
            text = if (saved) "✓ 已记到小滴答" else "⚠ 速记未写入"
            textSize = 19f
            gravity = Gravity.CENTER
            setTextColor(if (saved) 0xFF2E7D32.toInt() else 0xFFB3261E.toInt())
        })
        root.addView(TextView(this).apply {
            text = title
            textSize = 16f
            gravity = Gravity.CENTER
            maxLines = 4
            setPadding(0, (16 * dp).toInt(), 0, 0)
        })
        if (dueDate.isNotEmpty() || dueTime.isNotEmpty()) {
            root.addView(TextView(this).apply {
                text = "时间：$dueDate ${dueTime}".trim()
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(0xFF6B7280.toInt())
                setPadding(0, (8 * dp).toInt(), 0, 0)
            })
        }
        root.addView(Button(this).apply {
            text = "完成"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (20 * dp).toInt() }
            setOnClickListener { finish() }
        })
        setContentView(root)
    }

    /**
     * 自然语言解析：识别日期词（今天/明天/后天/N天后/周X）与时间点（下午3点/15:00/早上9点半）。
     * 与 MainActivity.parseQuick 逐行等价，仅作用域不同；标题里会剔除已识别的时间词。
     */
    private fun parseQuick(text: String): Parsed {
        var t = text.trim()
        var date = ""
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        val cal = Calendar.getInstance()

        // --- 日期 ---
        when {
            Regex("大后天").containsMatchIn(t) -> { cal.add(Calendar.DATE, 3); date = fmt.format(cal.time); t = t.replace("大后天", " ") }
            Regex("后天").containsMatchIn(t) -> { cal.add(Calendar.DATE, 2); date = fmt.format(cal.time); t = t.replace("后天", " ") }
            Regex("明天|明日").containsMatchIn(t) -> { cal.add(Calendar.DATE, 1); date = fmt.format(cal.time); t = t.replace(Regex("明天|明日"), " ") }
            Regex("今天|今日").containsMatchIn(t) -> { date = fmt.format(cal.time); t = t.replace(Regex("今天|今日"), " ") }
        }
        if (date.isEmpty()) {
            Regex("(\\d{1,3})\\s*天后").find(t)?.let { m ->
                val c = Calendar.getInstance(); c.add(Calendar.DATE, m.groupValues[1].toInt())
                date = fmt.format(c.time); t = t.replace(m.value, " ")
            }
        }
        // 周几（本周或下周，取最近的未来日期）
        if (date.isEmpty()) {
            Regex("(下{1,2})?(?:周|星期)([一二三四五六日天1-7])").find(t)?.let { m ->
                val map = mapOf("一" to 1, "二" to 2, "三" to 3, "四" to 4, "五" to 5, "六" to 6, "日" to 0, "天" to 0)
                val target = m.groupValues[2].toIntOrNull() ?: (map[m.groupValues[2]] ?: 1)
                val c = Calendar.getInstance()
                var delta = (target - c.get(Calendar.DAY_OF_WEEK) + 7) % 7
                if (m.groupValues[1].isNotEmpty()) delta += 7 * m.groupValues[1].length  // "下"或"下下"
                if (delta == 0) delta = 7
                c.add(Calendar.DATE, delta)
                date = fmt.format(c.time); t = t.replace(m.value, " ")
            }
        }

        // --- 时间点 ---
        var time = ""
        // 上午/下午/晚上 + 数字[:点]分[半]；"半"单独捕获，无显式分钟时折算成 30 分
        Regex("(凌晨|早上|上午|中午|下午|晚上|夜里)\\s*(\\d{1,2})\\s*[:点时]\\s*(\\d{1,2})?\\s*分?\\s*(半)?").find(t)?.let { m ->
            var h = m.groupValues[2].toInt()
            val hasHalf = m.groupValues[4].isNotEmpty()
            val min = if (m.groupValues[3].isNotEmpty()) m.groupValues[3].toInt() else if (hasHalf) 30 else 0
            val period = m.groupValues[1]
            if ((period == "下午" || period == "晚上" || period == "夜里") && h < 12) h += 12
            if (period == "中午" && h < 11) h += 12
            if (period == "凌晨" && h == 12) h = 0
            if (h in 0..23 && min in 0..59) time = "%02d:%02d".format(h, min)
            t = t.replace(m.value, " ")
        }
        // 纯 24 小时制 15:00 / 15点 / 9点半（同样处理"半"=30分）
        if (time.isEmpty()) {
            Regex("(\\d{1,2})\\s*[:点时]\\s*(\\d{1,2})?\\s*分?\\s*(半)?").find(t)?.let { m ->
                val h = m.groupValues[1].toInt()
                val hasHalf = m.groupValues[3].isNotEmpty()
                val min = if (m.groupValues[2].isNotEmpty()) m.groupValues[2].toInt() else if (hasHalf) 30 else 0
                if (h in 0..23 && min in 0..59) time = "%02d:%02d".format(h, min)
                t = t.replace(m.value, " ")
            }
        }
        // 只剩"上午/下午"没有具体数字时不误造时间，仅剔除词
        t = t.replace(Regex("凌晨|早上|上午|中午|下午|晚上|夜里"), " ")

        return Parsed(t.replace(Regex("\\s+"), " ").trim(), date, time)
    }
}
