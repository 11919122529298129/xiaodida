package com.xiaodida.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.*
import java.text.SimpleDateFormat
import java.util.*

/**
 * 小滴答 Android 端
 * - 待办：添加 / 勾选 / 删除 / 子任务
 * - 配对：输入电脑端显示的 6 位数字，UDP 发现 + TCP 直连
 * - 同步：与电脑端互传数据（按时间戳合并 + 删除墓碑），不经过任何服务器
 */
class MainActivity : AppCompatActivity() {

    private lateinit var recycler: RecyclerView
    private lateinit var input: EditText
    private lateinit var statusText: TextView
    private lateinit var adapter: TaskAdapter

    private val tasks = mutableListOf<Task>()
    private var lists = JSONArray()
    private var templates = JSONArray()
    private val deletions = HashMap<String, Long>()

    private var socket: Socket? = null
    private var writer: DataOutputStream? = null
    private var connected = false
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val prefs by lazy { getSharedPreferences("xiaodida", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        recycler = findViewById(R.id.recycler)
        input = findViewById(R.id.input)
        statusText = findViewById(R.id.statusText)

        adapter = TaskAdapter(tasks,
            onToggle = { toggleTask(it.id) },
            onDelete = { deleteTask(it.id) },
            onAddSub = { taskId, title -> addSubtask(taskId, title) }
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        loadLocal()
        adapter.notifyDataSetChanged()

        findViewById<Button>(R.id.addBtn).setOnClickListener { addTask() }
        input.setOnEditorActionListener { _, _, _ -> addTask(); true }
        findViewById<Button>(R.id.pairBtn).setOnClickListener { showPairDialog() }

        // 通知权限与渠道
        ReminderReceiver.createChannel(this)
        requestNotifyPermissionIfNeeded()
        // 重建未完成提醒（应用重启后闹钟可能已失效）
        ReminderScheduler.rescheduleAll(this)
    }

    private fun requestNotifyPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            Toast.makeText(this,
                if (granted) "已开启提醒通知" else "未授权通知，到点提醒将无法显示（可在设置里开启）",
                Toast.LENGTH_LONG).show()
        }
    }

    // ---------- 数据 ----------
    /** 与电脑端/网页端一致的完整任务结构（schemaVersion=2） */
    data class Task(
        val id: String, var title: String, var done: Boolean,
        var dueDate: String = "", var dueTime: String = "",
        var remind: Int = 15, var priority: Int = 0, var listId: String = "inbox",
        var note: String = "", var repeat: String = "none",
        var completedAt: String = "", var notified: Boolean = false,
        var updatedAt: Long = 0,
        val subtasks: MutableList<Sub> = mutableListOf()
    ) {
        data class Sub(val id: String, var title: String, var done: Boolean)
    }

    private fun taskFromJson(t: JSONObject): Task {
        val task = Task(
            id = t.optString("id", uid()),
            title = t.optString("title", ""),
            done = t.optBoolean("done", false),
            dueDate = t.optString("dueDate", ""),
            dueTime = t.optString("dueTime", ""),
            remind = t.optInt("remind", 15),
            priority = t.optInt("priority", 0),
            listId = t.optString("listId", "inbox"),
            note = t.optString("note", ""),
            repeat = t.optString("repeat", "none"),
            completedAt = t.optString("completedAt", ""),
            notified = t.optBoolean("notified", false),
            updatedAt = t.optLong("updatedAt", 0)
        )
        val subs = t.optJSONArray("subtasks") ?: JSONArray()
        for (j in 0 until subs.length()) {
            val s = subs.getJSONObject(j)
            task.subtasks.add(Task.Sub(s.optString("id", uid()), s.optString("title", ""), s.optBoolean("done", false)))
        }
        return task
    }

    private fun taskToJson(t: Task): JSONObject {
        val x = JSONObject()
        x.put("id", t.id); x.put("title", t.title); x.put("done", t.done)
        x.put("dueDate", t.dueDate); x.put("dueTime", t.dueTime)
        x.put("remind", t.remind); x.put("priority", t.priority); x.put("listId", t.listId)
        x.put("note", t.note); x.put("repeat", t.repeat)
        x.put("completedAt", t.completedAt); x.put("notified", t.notified)
        x.put("updatedAt", t.updatedAt)
        val sa = JSONArray()
        for (s in t.subtasks) {
            val y = JSONObject(); y.put("id", s.id); y.put("title", s.title); y.put("done", s.done)
            sa.put(y)
        }
        x.put("subtasks", sa)
        return x
    }

    private fun loadLocal() {
        try {
            val raw = prefs.getString("data", null) ?: return
            val o = JSONObject(raw)
            tasks.clear()
            val arr = o.optJSONArray("tasks") ?: JSONArray()
            for (i in 0 until arr.length()) tasks.add(taskFromJson(arr.getJSONObject(i)))
            lists = o.optJSONArray("lists") ?: JSONArray()
            templates = o.optJSONArray("templates") ?: JSONArray()
            val dels = o.optJSONObject("deletions") ?: JSONObject()
            deletions.clear()
            for (k in dels.keys()) deletions[k] = dels.getLong(k)
        } catch (e: Exception) {
            // 数据损坏时忽略，用空列表
        }
    }

    private fun saveLocal() {
        try {
            val o = JSONObject()
            val arr = JSONArray()
            for (t in tasks) arr.put(taskToJson(t))
            o.put("tasks", arr); o.put("lists", lists); o.put("templates", templates)
            o.put("schemaVersion", 2)
            val d = JSONObject()
            for ((k, v) in deletions) d.put(k, v)
            o.put("deletions", d)
            prefs.edit().putString("data", o.toString()).apply()
        } catch (e: Exception) {
            Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun uid() = "${System.currentTimeMillis()}_${(1000..9999).random()}"

    // ---------- 任务操作 ----------
    data class Parsed(val title: String, val dueDate: String, val dueTime: String)

    private fun addTask() {
        val raw = input.text.toString().trim()
        if (raw.isEmpty()) { Toast.makeText(this, "先写点什么吧", Toast.LENGTH_SHORT).show(); return }
        val p = parseQuick(raw)
        if (p.title.isEmpty()) { Toast.makeText(this, "没识别到任务内容", Toast.LENGTH_SHORT).show(); return }
        val task = Task(uid(), p.title, false, p.dueDate, p.dueTime,
            updatedAt = System.currentTimeMillis())
        tasks.add(0, task)
        input.setText("")
        saveLocal(); adapter.notifyDataSetChanged(); pushSnapshot()
        if (task.dueDate.isNotEmpty() && task.dueTime.isNotEmpty()) scheduleReminder(task)
    }

    /**
     * 自然语言解析：识别日期词（今天/明天/后天/N天后/周X）与时间点（下午3点/15:00/早上9点半）。
     * 返回 (标题, 日期 yyyy-MM-dd, 时间 HH:mm)。标题里会剔除已识别的时间词。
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
        // 上午/下午/晚上 + 数字[:点]分[半]，"半"并入正则一次性吞掉
        Regex("(凌晨|早上|上午|中午|下午|晚上|夜里)\\s*(\\d{1,2})\\s*[:点时]\\s*(\\d{1,2})?\\s*分?\\s*半?").find(t)?.let { m ->
            var h = m.groupValues[2].toInt()
            val min = m.groupValues[3].ifEmpty { "0" }.toInt()
            val period = m.groupValues[1]
            if ((period == "下午" || period == "晚上" || period == "夜里") && h < 12) h += 12
            if (period == "中午" && h < 11) h += 12
            if (period == "凌晨" && h == 12) h = 0
            if (h in 0..23 && min in 0..59) time = "%02d:%02d".format(h, min)
            t = t.replace(m.value, " ")
        }
        // 纯 24 小时制 15:00 / 15点 / 9点半
        if (time.isEmpty()) {
            Regex("(\\d{1,2})\\s*[:点时]\\s*(\\d{1,2})?\\s*分?\\s*半?").find(t)?.let { m ->
                val h = m.groupValues[1].toInt()
                val min = m.groupValues[2].ifEmpty { "0" }.toInt()
                if (h in 0..23 && min in 0..59) time = "%02d:%02d".format(h, min)
                t = t.replace(m.value, " ")
            }
        }
        // 只剩"上午/下午"没有具体数字时不误造时间，仅剔除词
        t = t.replace(Regex("凌晨|早上|上午|中午|下午|晚上|夜里"), " ")

        return Parsed(t.replace(Regex("\\s+"), " ").trim(), date, time)
    }

    /** 为有日期+时间的任务调度提醒；无时间则跳过 */
    private fun scheduleReminder(t: Task) {
        ReminderScheduler.schedule(this, taskToJson(t))
    }

    private fun toggleTask(id: String) {
        val t = tasks.find { it.id == id } ?: return
        t.done = !t.done; t.updatedAt = System.currentTimeMillis()
        if (t.done) ReminderScheduler.cancel(this, t.id) else scheduleReminder(t)
        saveLocal(); adapter.notifyDataSetChanged(); pushSnapshot()
    }

    private fun deleteTask(id: String) {
        tasks.removeAll { it.id == id }
        deletions[id] = System.currentTimeMillis()
        ReminderScheduler.cancel(this, id)
        saveLocal(); adapter.notifyDataSetChanged(); pushSnapshot()
    }

    private fun addSubtask(taskId: String, title: String) {
        val t = tasks.find { it.id == taskId } ?: return
        t.subtasks.add(Task.Sub(uid(), title, false))
        t.updatedAt = System.currentTimeMillis()
        saveLocal(); adapter.notifyDataSetChanged(); pushSnapshot()
    }

    // ---------- 配对界面 ----------
    private fun showPairDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_pair, null)
        val codeInput = view.findViewById<EditText>(R.id.codeInput)
        val pairStatus = view.findViewById<TextView>(R.id.pairStatus)
        val btnScan = view.findViewById<Button>(R.id.btnScan)
        val btnPair = view.findViewById<Button>(R.id.btnPair)

        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("与电脑配对")
            .setView(view)
            .setPositiveButton("关闭", null)
            .create()
        dialog.show()

        fun updateStatus() {
            pairStatus.text = if (connected) "● 已连接电脑，数据实时同步中"
            else if (socket?.isConnected == true) "正在连接…"
            else "未连接 — 在电脑端程序里查看 6 位码"
            btnScan.isEnabled = !connected
            btnPair.isEnabled = !connected
        }
        updateStatus()

        btnScan.setOnClickListener {
            // UDP 发现：监听广播，自动拿到电脑的码和地址
            pairStatus.text = "正在搜索同一 WiFi 下的电脑…"
            scope.launch(Dispatchers.IO) {
                try {
                    val ds = DatagramSocket(45800)
                    ds.broadcast = true; ds.soTimeout = 6000
                    val buf = ByteArray(256)
                    val pkt = DatagramPacket(buf, buf.size)
                    ds.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length).trim()
                    val parts = msg.split("|")
                    ds.close()
                    if (parts.size >= 4 && parts[0] == "XDD") {
                        withContext(Dispatchers.Main) {
                            codeInput.setText(parts[1])
                            pairStatus.text = "发现电脑：${parts[2]}（码 ${parts[1]}），点连接即可"
                        }
                    } else {
                        withContext(Dispatchers.Main) { pairStatus.text = "没搜到电脑，请确认电脑端已启动" }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { pairStatus.text = "搜索失败：${e.message}" }
                }
            }
        }

        btnPair.setOnClickListener {
            val code = codeInput.text.toString().trim()
            if (code.length != 6 || !code.all { it.isDigit() }) {
                Toast.makeText(this, "请输入 6 位数字", Toast.LENGTH_SHORT).show(); return@setOnClickListener
            }
            pairStatus.text = "正在连接…"
            scope.launch(Dispatchers.IO) {
                val found = discoverAndConnect(code)
                withContext(Dispatchers.Main) {
                    if (found) { connected = true; updateStatus(); Toast.makeText(this@MainActivity, "配对成功", Toast.LENGTH_SHORT).show() }
                    else { pairStatus.text = "连接失败：没找到该码对应的电脑，或电脑端未启动" }
                }
            }
        }
    }

    /** UDP 发现目标电脑，然后 TCP 直连 */
    private fun discoverAndConnect(code: String): Boolean {
        return try {
            var targetIp: String? = null
            val ds = DatagramSocket(45800)
            ds.broadcast = true; ds.soTimeout = 8000
            val deadline = System.currentTimeMillis() + 8000
            val buf = ByteArray(256)
            while (System.currentTimeMillis() < deadline && targetIp == null) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    ds.receive(pkt)
                    val parts = String(pkt.data, 0, pkt.length).trim().split("|")
                    if (parts.size >= 4 && parts[0] == "XDD" && parts[1] == code) {
                        targetIp = parts[2]
                    }
                } catch (e: SocketTimeoutException) { break }
            }
            ds.close()
            if (targetIp == null) return false

            val s = Socket()
            s.connect(InetSocketAddress(targetIp, 45801), 5000)
            val w = DataOutputStream(s.getOutputStream())
            val r = DataInputStream(s.getInputStream())
            // 握手
            sendMsg(w, JSONObject().put("code", code).put("type", "hello"))
            val reply = recvMsg(r) ?: return false
            if (!reply.optBoolean("ok", false)) return false

            socket = s; writer = w
            // 互发快照
            sendSnapshotNow(r)
            // 启动接收循环
            startReceiveLoop(r)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun sendMsg(w: DataOutputStream, o: JSONObject) {
        val b = o.toString().toByteArray(Charsets.UTF_8)
        w.writeInt(b.size); w.write(b); w.flush()
    }
    private fun recvMsg(r: DataInputStream): JSONObject? {
        return try {
            val n = r.readInt()
            if (n <= 0 || n > 5_000_000) return null
            val b = ByteArray(n); r.readFully(b)
            JSONObject(String(b, Charsets.UTF_8))
        } catch (e: Exception) { null }
    }

    private fun buildSnapshot(): JSONObject {
        val o = JSONObject()
        val arr = JSONArray()
        for (t in tasks) arr.put(taskToJson(t))
        o.put("tasks", arr); o.put("lists", lists); o.put("templates", templates)
        val d = JSONObject(); for ((k, v) in deletions) d.put(k, v); o.put("deletions", d)
        o.put("schemaVersion", 2)
        return o
    }

    private fun sendSnapshotNow(r: DataInputStream? = null) {
        val w = writer ?: return
        try { sendMsg(w, JSONObject().put("type", "sync").put("snap", buildSnapshot())) } catch (e: Exception) {}
    }

    private fun pushSnapshot() {
        if (!connected) return
        scope.launch(Dispatchers.IO) { sendSnapshotNow() }
    }

    private fun applySnapshot(snap: JSONObject) {
        val remoteTasks = snap.optJSONArray("tasks") ?: JSONArray()
        val dels = HashMap<String, Long>()
        val dj = snap.optJSONObject("deletions") ?: JSONObject()
        for (k in dj.keys()) dels[k] = dj.getLong(k)
        for ((k, v) in dels) deletions[k] = maxOf(deletions[k] ?: 0, v)

        // 按 id 合并，时间戳新的胜出
        val map = HashMap<String, Task>()
        for (t in tasks) map[t.id] = t
        for (i in 0 until remoteTasks.length()) {
            val j = remoteTasks.getJSONObject(i)
            val id = j.optString("id", "")
            if (id.isEmpty()) continue
            val incoming = taskFromJson(j)
            val cur = map[id]
            if (cur == null || incoming.updatedAt > cur.updatedAt) map[id] = incoming
        }
        tasks.clear()
        map.values.filter { (deletions[it.id] ?: 0) <= it.updatedAt }
            .sortedByDescending { it.updatedAt }
            .forEach { tasks.add(it) }
        lists = snap.optJSONArray("lists") ?: lists
        templates = snap.optJSONArray("templates") ?: templates
        saveLocal()
        // 同步过来的新任务也要调度提醒
        tasks.forEach { scheduleReminder(it) }
    }

    private fun startReceiveLoop(r: DataInputStream) {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                val msg = recvMsg(r) ?: break
                when (msg.optString("type")) {
                    "sync" -> {
                        msg.optJSONObject("snap")?.let { snap ->
                            applySnapshot(snap)
                            withContext(Dispatchers.Main) { adapter.notifyDataSetChanged() }
                        }
                    }
                    "pong" -> {}
                }
            }
            connected = false
            withContext(Dispatchers.Main) { statusText.text = "连接已断开" }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        try { socket?.close() } catch (e: Exception) {}
        super.onDestroy()
    }

    // ---------- 列表适配器 ----------
    class TaskAdapter(
        private val items: MutableList<Task>,
        val onToggle: (Task) -> Unit,
        val onDelete: (Task) -> Unit,
        val onAddSub: (String, String) -> Unit
    ) : RecyclerView.Adapter<TaskAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val check: CheckBox = v.findViewById(R.id.itemCheck)
            val title: TextView = v.findViewById(R.id.itemTitle)
            val meta: TextView = v.findViewById(R.id.itemMeta)
            val del: Button = v.findViewById(R.id.itemDel)
            val subs: LinearLayout = v.findViewById(R.id.itemSubs)
            val addSub: EditText = v.findViewById(R.id.addSubInput)
            val addSubBtn: Button = v.findViewById(R.id.addSubBtn)
        }

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_task, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(h: VH, pos: Int) {
            val t = items[pos]
            h.check.isChecked = t.done
            h.title.text = t.title
            h.meta.text = buildString {
                if (t.dueDate.isNotEmpty()) {
                    append("◷ ${t.dueDate}")
                    if (t.dueTime.isNotEmpty()) append(" ${t.dueTime}")
                    append("  ")
                }
                if (t.priority >= 2) append(if (t.priority == 3) "⚑高  " else "⚑中  ")
                if (t.repeat != "none" && t.repeat.isNotEmpty()) append("↻重复  ")
                if (t.remind > 0 && t.dueTime.isNotEmpty()) append("⏰提前${t.remind}分  ")
                if (t.subtasks.isNotEmpty()) append("☑ ${t.subtasks.count { it.done }}/${t.subtasks.size}")
            }
            h.check.setOnCheckedChangeListener { _, _ -> onToggle(t) }
            h.del.setOnClickListener { onDelete(t) }
            h.subs.removeAllViews()
            for (s in t.subtasks) {
                val row = LinearLayout(h.itemView.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val cb = CheckBox(h.itemView.context).apply { isChecked = s.done }
                cb.setOnCheckedChangeListener { _, checked -> s.done = checked; t.updatedAt = System.currentTimeMillis() }
                val tv = TextView(h.itemView.context).apply { text = s.title; textSize = 13f }
                row.addView(cb); row.addView(tv)
                h.subs.addView(row)
            }
            h.addSubBtn.setOnClickListener {
                val v = h.addSub.text.toString().trim()
                if (v.isNotEmpty()) { onAddSub(t.id, v); h.addSub.setText("") }
            }
        }

        override fun getItemCount() = items.size
    }
}
