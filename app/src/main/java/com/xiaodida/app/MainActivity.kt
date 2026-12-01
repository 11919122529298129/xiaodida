package com.xiaodida.app

import android.content.Context
import android.os.Bundle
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
    }

    // ---------- 数据 ----------
    data class Task(
        val id: String, var title: String, var done: Boolean,
        var dueDate: String, var updatedAt: Long,
        val subtasks: MutableList<Sub> = mutableListOf()
    ) {
        data class Sub(val id: String, var title: String, var done: Boolean)
    }

    private fun loadLocal() {
        try {
            val raw = prefs.getString("data", null) ?: return
            val o = JSONObject(raw)
            tasks.clear()
            val arr = o.optJSONArray("tasks") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i)
                val task = Task(
                    id = t.optString("id", uid()),
                    title = t.optString("title", ""),
                    done = t.optBoolean("done", false),
                    dueDate = t.optString("dueDate", ""),
                    updatedAt = t.optLong("updatedAt", 0)
                )
                val subs = t.optJSONArray("subtasks") ?: JSONArray()
                for (j in 0 until subs.length()) {
                    val s = subs.getJSONObject(j)
                    task.subtasks.add(Task.Sub(
                        s.optString("id", uid()),
                        s.optString("title", ""),
                        s.optBoolean("done", false)
                    ))
                }
                tasks.add(task)
            }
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
            for (t in tasks) {
                val x = JSONObject()
                x.put("id", t.id); x.put("title", t.title); x.put("done", t.done)
                x.put("dueDate", t.dueDate); x.put("updatedAt", t.updatedAt)
                val sa = JSONArray()
                for (s in t.subtasks) {
                    val y = JSONObject()
                    y.put("id", s.id); y.put("title", s.title); y.put("done", s.done)
                    sa.put(y)
                }
                x.put("subtasks", sa)
                arr.put(x)
            }
            o.put("tasks", arr); o.put("lists", lists); o.put("templates", templates)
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
    private fun addTask() {
        val raw = input.text.toString().trim()
        if (raw.isEmpty()) return
        val parsed = parseQuick(raw)
        val task = Task(uid(), parsed.first, false, parsed.second, System.currentTimeMillis())
        tasks.add(0, task)
        input.setText("")
        saveLocal(); adapter.notifyDataSetChanged(); pushSnapshot()
    }

    /** 简易自然语言解析：识别"今天/明天/后天/N天后"和"上午/下午X点" */
    private fun parseQuick(text: String): Pair<String, String> {
        var t = text.trim()
        var date = ""
        val today = Calendar.getInstance()
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        when {
            Regex("大后天").containsMatchIn(t) -> { today.add(Calendar.DATE, 3); date = fmt.format(today.time); t = t.replace("大后天", " ") }
            Regex("后天").containsMatchIn(t) -> { today.add(Calendar.DATE, 2); date = fmt.format(today.time); t = t.replace("后天", " ") }
            Regex("明天|明日").containsMatchIn(t) -> { today.add(Calendar.DATE, 1); date = fmt.format(today.time); t = t.replace(Regex("明天|明日"), " ") }
            Regex("今天|今日").containsMatchIn(t) -> { date = fmt.format(today.time); t = t.replace(Regex("今天|今日"), " ") }
        }
        if (date.isEmpty()) {
            Regex("(\\d+)天后").find(t)?.let { m ->
                val c = Calendar.getInstance(); c.add(Calendar.DATE, m.groupValues[1].toInt())
                date = fmt.format(c.time); t = t.replace(m.value, " ")
            }
        }
        // 去掉时间描述，保留标题
        t = t.replace(Regex("(上午|下午|晚上|早上|中午)?\\s*\\d{1,2}\\s*[:点时]\\s*\\d{0,2}\\s*分?"), " ")
        t = t.replace(Regex("凌晨|早上|上午|中午|下午|晚上|夜里"), " ")
        return Pair(t.replace(Regex("\\s+"), " ").trim(), date)
    }

    private fun toggleTask(id: String) {
        val t = tasks.find { it.id == id } ?: return
        t.done = !t.done; t.updatedAt = System.currentTimeMillis()
        saveLocal(); adapter.notifyDataSetChanged(); pushSnapshot()
    }

    private fun deleteTask(id: String) {
        tasks.removeAll { it.id == id }
        deletions[id] = System.currentTimeMillis()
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
        for (t in tasks) {
            val x = JSONObject()
            x.put("id", t.id); x.put("title", t.title); x.put("done", t.done)
            x.put("dueDate", t.dueDate); x.put("updatedAt", t.updatedAt)
            val sa = JSONArray()
            for (s in t.subtasks) {
                val y = JSONObject(); y.put("id", s.id); y.put("title", s.title); y.put("done", s.done)
                sa.put(y)
            }
            x.put("subtasks", sa); arr.put(x)
        }
        o.put("tasks", arr); o.put("lists", lists); o.put("templates", templates)
        val d = JSONObject(); for ((k, v) in deletions) d.put(k, v); o.put("deletions", d)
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
            val incoming = Task(
                id, j.optString("title", ""), j.optBoolean("done", false),
                j.optString("dueDate", ""), j.optLong("updatedAt", 0)
            )
            val subs = j.optJSONArray("subtasks") ?: JSONArray()
            for (k in 0 until subs.length()) {
                val s = subs.getJSONObject(k)
                incoming.subtasks.add(Task.Sub(s.optString("id", uid()), s.optString("title", ""), s.optBoolean("done", false)))
            }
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
                if (t.dueDate.isNotEmpty()) append("◷ ${t.dueDate}  ")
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
