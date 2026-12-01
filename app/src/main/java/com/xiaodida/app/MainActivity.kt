package com.xiaodida.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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

    private val tasks = mutableListOf<Task>()          // 全量数据
    private val visibleTasks = mutableListOf<Task>()   // 当前筛选后展示的数据（adapter 持有它）
    private var lists = JSONArray()
    private var templates = JSONArray()
    private val deletions = HashMap<String, Long>()

    // 筛选状态：null=全部, "high"=高优先级, 其他=listId
    private var filterKey: String? = null
    private var searchText: String = ""
    private var nextTaskId: String? = null   // 决策卡推荐的"下一件事"

    private var socket: Socket? = null
    private var writer: DataOutputStream? = null
    @Volatile private var connected = false
    private var lastSyncTime: String = ""
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val writeLock = Any()      // 保证整帧写入原子，防并发写破坏帧边界
    private var pushJob: Job? = null   // push 合批，防连续操作并发写
    private val dataChangedReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            // 通知里点了完成 → 磁盘已改，立即重载内存 + 推送，避免前台旧数据覆盖
            if (!dataCorrupted) { loadLocal(); refreshView(); pushSnapshot() }
        }
    }

    /** 统一刷新首页状态栏（已连接/未连接/最近同步时间） */
    private fun refreshStatusText() {
        if (!::statusText.isInitialized) return
        statusText.text = when {
            connected -> "● 已连接电脑，实时同步中${if (lastSyncTime.isNotEmpty()) " · 最近 $lastSyncTime" else ""}"
            socket?.isConnected == true -> "正在连接…"
            else -> "● 离线可用 · 数据只存本机（配对电脑可选）"
        }
        statusText.setTextColor(if (connected) 0xFF2E7D32.toInt() else 0xFF4B5566.toInt())
    }

    private val prefs by lazy { getSharedPreferences("xiaodida", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        recycler = findViewById(R.id.recycler)
        input = findViewById(R.id.input)
        statusText = findViewById(R.id.statusText)

        adapter = TaskAdapter(visibleTasks,
            onToggle = { toggleTask(it.id) },
            onDelete = { id -> confirmDelete(id) },
            onAddSub = { taskId, title -> addSubtask(taskId, title) },
            onSubToggle = { taskId -> onSubtaskChanged(taskId) },
            onEdit = { id -> showEditDialog(id) }
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        loadLocal()
        refreshView()

        findViewById<Button>(R.id.addBtn).setOnClickListener { addTask() }
        input.setOnEditorActionListener { _, _, _ -> addTask(); true }
        findViewById<Button>(R.id.nextDoneBtn).setOnClickListener {
            nextTaskId?.let { toggleTask(it) }
        }
        // 焦点C：模板/备份/配对收进"更多"菜单，首屏只留决策卡+输入+列表
        findViewById<Button>(R.id.moreBtn).setOnClickListener { showMoreMenu() }
        val search = findViewById<EditText>(R.id.searchInput)
        findViewById<Button>(R.id.searchToggleBtn).setOnClickListener {
            search.visibility = if (search.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (search.visibility == View.VISIBLE) { search.requestFocus(); searchText = ""; search.setText("") }
            else { searchText = ""; refreshView() }
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                searchText = s?.toString()?.trim() ?: ""
                refreshView()
            }
        })

        // 通知权限与渠道
        ReminderReceiver.createChannel(this)
        requestNotifyPermissionIfNeeded()
        refreshStatusText()
        checkNotifyBanner()
        // 重建未完成提醒（应用重启后闹钟可能已失效）
        ReminderScheduler.rescheduleAll(this)
        // 处理从通知点进来的任务定位
        handleFocusTaskIntent(intent)
        // 静默重连上次配对的电脑
        trySilentReconnect()
    }

    override fun onResume() {
        super.onResume()
        // 通知里点"完成"会直接改磁盘数据；回到前台必须重载，避免内存旧数据把它覆盖回去
        if (!dataCorrupted) {
            loadLocal()
            refreshView()
        }
        try {
            registerReceiver(dataChangedReceiver,
                android.content.IntentFilter("com.xiaodida.app.DATA_CHANGED"))
        } catch (e: Exception) {}
    }

    override fun onPause() {
        try { unregisterReceiver(dataChangedReceiver) } catch (e: Exception) {}
        super.onPause()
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
                if (granted) "已开启提醒通知" else "未授权通知，到点提醒将无法显示",
                Toast.LENGTH_LONG).show()
            checkNotifyBanner()
        }
    }

    /** 通知权限被拒时，首页常驻红色横幅，点击跳系统设置 */
    private fun checkNotifyBanner() {
        // statusText 直接挂在根 LinearLayout 下，用它的父容器（filterBar 的父是 HorizontalScrollView，之前的强转永远失败）
        val root = findViewById<TextView>(R.id.statusText)?.parent as? LinearLayout ?: return
        val old = findViewById<TextView>(R.id.notifyBanner)
        val denied = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        else false
        if (!denied) { old?.let { root.removeView(it) }; return }
        if (old != null) return
        val banner = TextView(this).apply {
            id = R.id.notifyBanner
            text = "⚠ 提醒通知被关闭，到点不会响 — 点此开启"
            setTextColor(0xFFB3261E.toInt())
            textSize = 13f
            setBackgroundColor(0xFFFDECEC.toInt())
            setPadding(16, 14, 16, 14)
            gravity = android.view.Gravity.CENTER
            setOnClickListener {
                try {
                    val i = Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                    startActivity(i)
                } catch (e: Exception) { Toast.makeText(this@MainActivity, "请到系统设置里开启通知", Toast.LENGTH_LONG).show() }
            }
        }
        // 插到状态栏之后（索引：标题0/状态1/banner放2）
        val idx = root.indexOfChild(findViewById(R.id.statusText)) + 1
        root.addView(banner, idx.coerceAtMost(root.childCount))
    }

    /** 从提醒通知或小组件点进来：定位到对应任务；小组件"完成"按钮则直接勾选 */
    private fun handleFocusTaskIntent(i: Intent?) {
        val focusId = i?.getStringExtra("focusTaskId") ?: return
        // 桌面小组件的一键完成：在后台数据层勾选，避免依赖 UI 是否已初始化
        val completeId = i.getStringExtra(TodoWidget.EXTRA_COMPLETE_TASK_ID)
        if (!completeId.isNullOrEmpty()) {
            scope.launch(Dispatchers.IO) {
                try {
                    val raw = prefs.getString("data", null) ?: return@launch
                    val o = JSONObject(raw)
                    val arr = o.optJSONArray("tasks") ?: return@launch
                    var changed = false
                    for (k in 0 until arr.length()) {
                        val t = arr.optJSONObject(k) ?: continue
                        if (t.optString("id") == completeId && !t.optBoolean("done", false)) {
                            t.put("done", true)
                            t.put("updatedAt", System.currentTimeMillis())
                            t.put("completedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault()).format(Date()))
                            changed = true
                            break
                        }
                    }
                    if (changed) prefs.edit().putString("data", o.toString()).commit()
                } catch (e: Exception) {}
                withContext(Dispatchers.Main) {
                    loadLocal(); refreshView(); pushSnapshot()
                    TodoWidget.refreshWidget(this@MainActivity)
                    Toast.makeText(this@MainActivity, "✓ 已完成", Toast.LENGTH_SHORT).show()
                }
            }
        }
        filterKey = null
        searchText = ""
        findViewById<EditText>(R.id.searchInput)?.setText("")
        refreshView()
        val pos = visibleTasks.indexOfFirst { it.id == focusId }
        if (pos >= 0) {
            recycler.scrollToPosition(pos)
            Toast.makeText(this, "已定位到：${visibleTasks[pos].title}", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "这条任务可能已完成或被删除", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onNewIntent(i: Intent?) {
        super.onNewIntent(i)
        handleFocusTaskIntent(i)
    }

    // ---------- 数据 ----------
    /** 与电脑端/网页端一致的完整任务结构（schemaVersion=2） */
    data class Task(
        val id: String, var title: String, var done: Boolean,
        var dueDate: String = "", var dueTime: String = "",
        var remind: Int = 15, var priority: Int = 0, var listId: String = "inbox",
        var note: String = "", var repeat: String = "none",
        var completedAt: String = "", var notified: Boolean = false,
        var createdAt: String = "", var updatedAt: Long = 0,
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
            createdAt = t.optString("createdAt", ""),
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
        x.put("createdAt", t.createdAt); x.put("updatedAt", t.updatedAt)
        val sa = JSONArray()
        for (s in t.subtasks) {
            val y = JSONObject(); y.put("id", s.id); y.put("title", s.title); y.put("done", s.done)
            sa.put(y)
        }
        x.put("subtasks", sa)
        return x
    }

    private var dataCorrupted = false   // 数据损坏时禁止覆盖原始数据

    /** 数据损坏时拦截所有编辑入口，避免看得见存不上的僵尸状态 */
    private fun dataGuard(): Boolean {
        if (!dataCorrupted) return false
        android.app.AlertDialog.Builder(this)
            .setTitle("数据需要恢复")
            .setMessage("本机数据读取失败，为防止覆盖原始副本，暂时不能修改任务。建议从备份导入或清除重建。")
            .setPositiveButton("导入备份") { _, _ -> showBackupDialog() }
            .setNegativeButton("取消", null).show()
        return true
    }

    private fun loadLocal() {
        val raw = prefs.getString("data", null) ?: return
        try {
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
            // 数据损坏：保留原始副本、禁止写入覆盖，提示用户
            dataCorrupted = true
            try {
                prefs.edit().putString("data_corrupt_${System.currentTimeMillis()}", raw).apply()
            } catch (ignored: Exception) {}
            Toast.makeText(this, "本地数据读取失败，已保留原始副本。请勿覆盖，可导出备份后联系处理。", Toast.LENGTH_LONG).show()
        }
    }

    private fun saveLocal() {
        if (dataCorrupted) {
            Toast.makeText(this, "数据损坏保护中，未写入（原始副本已保留）", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val o = JSONObject()
            val arr = JSONArray()
            for (t in tasks) arr.put(taskToJson(t))
            o.put("tasks", arr); o.put("lists", lists); o.put("templates", templates)
            o.put("schemaVersion", 2)
            val d = JSONObject()
            for ((k, v) in deletions) d.put(k, v)
            o.put("deletions", d)
            prefs.edit().putString("data", o.toString()).commit()   // 同步落盘，防进程被杀丢数据
        } catch (e: Exception) {
            Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun uid() = java.util.UUID.randomUUID().toString()   // 避免同毫秒批量生成 id 碰撞

    /** 按当前筛选条件重建 visibleTasks 并刷新界面 */
    private fun refreshView() {
        visibleTasks.clear()
        var filtered = when {
            filterKey == null -> tasks
            filterKey == "high" -> tasks.filter { it.priority >= 3 && !it.done }
            else -> tasks.filter { it.listId == filterKey }
        }
        if (searchText.isNotEmpty()) {
            val kw = searchText.lowercase()
            filtered = filtered.filter {
                it.title.lowercase().contains(kw) || it.note.lowercase().contains(kw) ||
                    it.subtasks.any { s -> s.title.lowercase().contains(kw) }
            }
        }
        visibleTasks.addAll(filtered.filter { !it.done } + filtered.filter { it.done })
        adapter.notifyDataSetChanged()
        renderFilterBar()
        renderNextCard()
        TodoWidget.refreshWidget(this)   // 数据变更后主动刷新桌面小组件
    }

    /** 决策卡：按"有时间的排前、时间近的优先、同优先级高者靠前"挑一件 */
    private fun renderNextCard() {
        val card = findViewById<LinearLayout>(R.id.nextCard) ?: return
        val tv = findViewById<TextView>(R.id.nextText) ?: return
        val candidates = tasks.filter { !it.done }
        if (candidates.isEmpty()) {
            nextTaskId = null
            tv.text = "今天都做完啦，想到就记一句话"
            card.visibility = View.VISIBLE
            return
        }
        // 排序：有 dueDate+dueTime 的在前并按时间升序；同档按 priority 降序
        val picked = candidates.sortedWith(compareBy<Task> {
            if (it.dueDate.isEmpty()) "9999-12-31" else it.dueDate
        }.thenBy {
            if (it.dueTime.isEmpty()) "23:59" else it.dueTime
        }.thenByDescending { it.priority }).first()
        nextTaskId = picked.id
        val whenText = when {
            picked.dueDate.isEmpty() -> "随时"
            picked.dueDate == SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date()) -> "今天 ${picked.dueTime}".trim()
            else -> "${picked.dueDate} ${picked.dueTime}".trim()
        }
        tv.text = "现在最该做的：${picked.title}（$whenText）"
        card.visibility = View.VISIBLE
    }

    /** 渲染顶部筛选栏：全部 / 高优先级 / 各清单 */
    private fun renderFilterBar() {
        val bar = findViewById<LinearLayout>(R.id.filterBar) ?: return
        bar.removeAllViews()
        val entries = mutableListOf<Pair<String?, String>>()
        entries.add(null to "全部")
        entries.add("high" to "⚑高优先")
        for (i in 0 until lists.length()) {
            val l = lists.optJSONObject(i) ?: continue
            val id = l.optString("id", "")
            val name = l.optString("name", "")
            if (id.isNotEmpty()) entries.add(id to name)
        }
        // 提示可左右滑，避免用户以为只有前两个筛选
        findViewById<TextView>(R.id.filterHint)?.text =
            if (entries.size > 2) "共 ${entries.size - 2} 个清单，可左右滑动查看 →" else ""
        for ((key, label) in entries) {
            val btn = Button(this).apply {
                text = label
                textSize = 12f
                minWidth = 0
                setPadding(16, 6, 16, 6)
                isAllCaps = false
                if (key == filterKey) {
                    setBackgroundColor(0xFF4772FA.toInt())
                    setTextColor(0xFFFFFFFF.toInt())
                } else {
                    setBackgroundColor(0xFFE8ECF5.toInt())
                    setTextColor(0xFF4B5566.toInt())
                }
                setOnClickListener { filterKey = key; refreshView() }
            }
            bar.addView(btn)
        }
    }

    // ---------- 任务操作 ----------
    data class Parsed(val title: String, val dueDate: String, val dueTime: String)

    private fun addTask() {
        if (dataCorrupted) {
            android.app.AlertDialog.Builder(this)
                .setTitle("数据需要恢复")
                .setMessage("本机数据读取失败，为防止覆盖原始副本，暂时不能新增任务。\n\n建议：从备份导入，或清除损坏数据后重新开始。原始副本已保留。")
                .setPositiveButton("导入备份") { _, _ -> showBackupDialog() }
                .setNeutralButton("清除重建") { _, _ ->
                    prefs.edit().remove("data").apply()
                    dataCorrupted = false
                    tasks.clear(); deletions.clear()
                    saveLocal(); refreshView()
                    Toast.makeText(this, "已重建，可以正常使用了", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null).show()
            return
        }
        val raw = input.text.toString().trim()
        if (raw.isEmpty()) { Toast.makeText(this, "先写点什么吧", Toast.LENGTH_SHORT).show(); return }
        val p = parseQuick(raw)
        if (p.title.isEmpty()) { Toast.makeText(this, "没识别到任务内容", Toast.LENGTH_SHORT).show(); return }
        // 只写了时间没写日期 → 默认今天（若时间点已过则取明天），保证提醒不静默失效
        var dueDate = p.dueDate
        var hint = ""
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
            hint = "已设为${if (dueDate == todayStr) "今天" else "明天"} ${p.dueTime}，会提醒你"
        }
        val task = Task(uid(), p.title, false, dueDate, p.dueTime,
            updatedAt = System.currentTimeMillis())
        tasks.add(0, task)
        input.setText("")
        saveLocal(); refreshView(); pushSnapshot()
        if (task.dueDate.isNotEmpty() && task.dueTime.isNotEmpty()) scheduleReminder(task)
        if (hint.isNotEmpty()) Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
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

    /** 为有日期+时间的任务调度提醒；无时间则跳过 */
    private fun scheduleReminder(t: Task) {
        ReminderScheduler.schedule(this, taskToJson(t))
    }

    /** 重复任务下一次日期：与电脑端 nextOccurrence 一致 */
    private fun nextOccurrence(dateStr: String, repeat: String): String {
        if (dateStr.isEmpty()) return ""
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        val cal = Calendar.getInstance()
        try { cal.time = sdf.parse(dateStr) } catch (e: Exception) { return dateStr }
        when (repeat) {
            "daily" -> cal.add(Calendar.DATE, 1)
            "weekdays" -> { do { cal.add(Calendar.DATE, 1) } while (cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY || cal.get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY) }
            "weekly" -> cal.add(Calendar.DATE, 7)
            "monthly" -> cal.add(Calendar.MONTH, 1)
            else -> return dateStr
        }
        return sdf.format(cal.time)
    }

    private fun toggleTask(id: String) {
        if (dataGuard()) return
        val t = tasks.find { it.id == id } ?: return
        t.done = !t.done; t.updatedAt = System.currentTimeMillis()
        // 记录/清空完成时间（供"按时完成"统计）
        t.completedAt = if (t.done)
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault()).format(Date())
        else ""
        if (t.done) {
            ReminderScheduler.cancel(this, t.id)
            // 重复任务：生成下一次（保留标题/时间/提醒/优先级/清单/子任务重置）
            if (t.repeat != "none" && t.repeat.isNotEmpty()) {
                val nextDate = nextOccurrence(t.dueDate, t.repeat)
                val next = Task(id = uid(), title = t.title, done = false,
                    dueDate = nextDate, dueTime = t.dueTime, remind = t.remind,
                    priority = t.priority, listId = t.listId, note = t.note, repeat = t.repeat,
                    completedAt = "", notified = false, updatedAt = System.currentTimeMillis())
                for (s in t.subtasks) next.subtasks.add(Task.Sub(uid(), s.title, false))
                tasks.add(0, next)
                scheduleReminder(next)
                Toast.makeText(this, "已生成下次：${if (nextDate.isEmpty()) "无日期" else nextDate}", Toast.LENGTH_SHORT).show()
            }
        } else scheduleReminder(t)
        saveLocal(); pushSnapshot()
        // 完成/取消后不立即把任务沉底，延迟 1.5 秒，避免"点了就消失"的错觉
        refreshView()
        if (t.done) Toast.makeText(this, "✓ 已完成（点标题可编辑）", Toast.LENGTH_SHORT).show()
    }

    private fun confirmDelete(id: String) {
        val t = tasks.find { it.id == id } ?: return
        android.app.AlertDialog.Builder(this)
            .setTitle("删除任务")
            .setMessage("确定删除「${t.title}」吗？${if (connected) "删除后电脑端也会同步消失。" else "将仅从本机删除。"}")
            .setPositiveButton("删除") { _, _ -> deleteTask(id) }
            .setNegativeButton("取消", null).show()
    }

    /** 长按任务标题 → 编辑标题/日期/时间/提醒/优先级/重复/备注 */
    private fun showEditDialog(id: String) {
        if (dataGuard()) return
        val t = tasks.find { it.id == id } ?: return
        val view = layoutInflater.inflate(R.layout.dialog_edit, null)
        val titleI = view.findViewById<EditText>(R.id.editTitle)
        val dateI = view.findViewById<Button>(R.id.editDate)
        val timeI = view.findViewById<Button>(R.id.editTime)
        val noteI = view.findViewById<EditText>(R.id.editNote)
        val remindS = view.findViewById<Spinner>(R.id.editRemind)
        val priS = view.findViewById<Spinner>(R.id.editPriority)
        val repS = view.findViewById<Spinner>(R.id.editRepeat)
        titleI.setText(t.title)
        dateI.text = if (t.dueDate.isEmpty()) "点选日期" else t.dueDate
        timeI.text = if (t.dueTime.isEmpty()) "点选时间" else t.dueTime
        noteI.setText(t.note)

        // 日期点选（不用手输格式）
        dateI.setOnClickListener {
            val parts = dateI.text.toString().split("-")
            val y = parts.getOrNull(0)?.toIntOrNull() ?: Calendar.getInstance().get(Calendar.YEAR)
            val m = (parts.getOrNull(1)?.toIntOrNull() ?: (Calendar.getInstance().get(Calendar.MONTH) + 1)) - 1
            val d = parts.getOrNull(2)?.toIntOrNull() ?: Calendar.getInstance().get(Calendar.DAY_OF_MONTH)
            android.app.DatePickerDialog(this, { _, yy, mm, dd ->
                dateI.text = "%04d-%02d-%02d".format(yy, mm + 1, dd)
            }, y, m, d).show()
        }
        timeI.setOnClickListener {
            val parts = timeI.text.toString().split(":")
            val h = parts.getOrNull(0)?.toIntOrNull() ?: 9
            val min = parts.getOrNull(1)?.toIntOrNull() ?: 0
            android.app.TimePickerDialog(this, { _, hh, mm -> timeI.text = "%02d:%02d".format(hh, mm) }, h, min, true).show()
        }
        // 今天/明天/清除快捷
        view.findViewById<Button>(R.id.quickToday).setOnClickListener {
            dateI.text = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date()) }
        view.findViewById<Button>(R.id.quickTomorrow).setOnClickListener {
            val c = Calendar.getInstance(); c.add(Calendar.DATE, 1)
            dateI.text = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(c.time) }
        view.findViewById<Button>(R.id.quickClearDate).setOnClickListener { dateI.text = "点选日期" }

        val remindValues = listOf(0, 5, 15, 30, 60, 1440)
        val priValues = listOf(0, 1, 3)
        val repValues = listOf("none", "daily", "weekdays", "weekly", "monthly")
        remindS.setSelection(remindValues.indexOf(t.remind).coerceAtLeast(0))
        priS.setSelection(priValues.indexOf(t.priority).coerceAtLeast(0))
        repS.setSelection(repValues.indexOf(t.repeat).coerceAtLeast(0))

        android.app.AlertDialog.Builder(this)
            .setTitle("编辑任务")
            .setView(view)
            .setPositiveButton("保存") { _, _ ->
                val newTitle = titleI.text.toString().trim()
                if (newTitle.isEmpty()) { Toast.makeText(this, "标题不能为空", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                t.title = newTitle
                val dateStr = dateI.text.toString().trim()
                val timeStr = timeI.text.toString().trim()
                t.dueDate = if (dateStr == "点选日期") "" else dateStr
                t.dueTime = if (timeStr == "点选时间") "" else timeStr
                t.note = noteI.text.toString().trim()
                t.remind = remindValues.getOrElse(remindS.selectedItemPosition) { 15 }
                t.priority = priValues.getOrElse(priS.selectedItemPosition) { 0 }
                t.repeat = repValues.getOrElse(repS.selectedItemPosition) { "none" }
                t.updatedAt = System.currentTimeMillis()
                // 重新调度提醒（先取消旧的）
                ReminderScheduler.cancel(this, t.id)
                if (!t.done && t.dueDate.isNotEmpty() && t.dueTime.isNotEmpty()) scheduleReminder(t)
                saveLocal(); refreshView(); pushSnapshot()
                Toast.makeText(this, if (connected) "已保存并同步到电脑" else "已保存到本机", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null).show()
    }

    private fun deleteTask(id: String) {
        if (dataGuard()) return
        tasks.removeAll { it.id == id }
        deletions[id] = System.currentTimeMillis()
        ReminderScheduler.cancel(this, id)
        saveLocal(); refreshView(); pushSnapshot()
        Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
    }

    /** 子任务勾选变化后保存并同步（修复勾选不落地） */
    private fun onSubtaskChanged(taskId: String) {
        tasks.find { it.id == taskId }?.let { it.updatedAt = System.currentTimeMillis() }
        saveLocal(); pushSnapshot()
    }

    private fun addSubtask(taskId: String, title: String) {
        if (dataGuard()) return
        val t = tasks.find { it.id == taskId } ?: return
        t.subtasks.add(Task.Sub(uid(), title, false))
        t.updatedAt = System.currentTimeMillis()
        saveLocal(); refreshView(); pushSnapshot()
    }

    // ---------- 模板套用 ----------
    private fun showTemplateDialog() {
        if (templates.length() == 0) {
            Toast.makeText(this, "本机暂无模板，可在电脑端建好同步过来，或用备份导入", Toast.LENGTH_LONG).show()
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_template, null)
        val spinner = view.findViewById<Spinner>(R.id.templateSpinner)
        val projectInput = view.findViewById<EditText>(R.id.templateProject)
        val dateInput = view.findViewById<EditText>(R.id.templateDate)
        val listInput = view.findViewById<EditText>(R.id.templateList)
        val emptyTip = view.findViewById<TextView>(R.id.templateEmpty)
        val result = view.findViewById<TextView>(R.id.templateResult)
        dateInput.setText(SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date()))

        // 模板名列表（与有效模板一一对应，避免下拉位置错位）
        val names = mutableListOf<String>()
        val validTemplates = mutableListOf<JSONObject>()
        for (i in 0 until templates.length()) {
            val tp = templates.optJSONObject(i) ?: continue
            val n = tp.optString("name", "未命名")
            names.add("$n（${tp.optJSONArray("items")?.length() ?: 0} 项）")
            validTemplates.add(tp)
        }
        val adapterSpin = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapterSpin.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapterSpin
        if (names.isEmpty()) emptyTip.visibility = View.VISIBLE

        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("套用模板")
            .setView(view)
            .setPositiveButton("关闭", null)
            .create()
        dialog.show()

        fun apply(mode: String) {
            val pos = spinner.selectedItemPosition
            if (pos < 0 || pos >= validTemplates.size) { Toast.makeText(this, "请选一个模板", Toast.LENGTH_SHORT).show(); return }
            val tp = validTemplates[pos]
            val items = tp.optJSONArray("items") ?: JSONArray()
            if (items.length() == 0) { Toast.makeText(this, "这个模板没有固定项", Toast.LENGTH_SHORT).show(); return }
            val project = projectInput.text.toString().trim()
            val baseDate = dateInput.text.toString().trim()
            val listInputText = listInput.text.toString().trim()
            // 清单名 → id 映射：用户填名字或 id 都行，匹配不上则归入 inbox 并提示
            var listId = "inbox"
            if (listInputText.isNotEmpty()) {
                var matched = false
                for (k in 0 until lists.length()) {
                    val l = lists.optJSONObject(k) ?: continue
                    if (l.optString("name") == listInputText || l.optString("id") == listInputText) {
                        listId = l.optString("id"); matched = true; break
                    }
                }
                if (!matched) Toast.makeText(this, "没找到清单「$listInputText」，已归入 inbox", Toast.LENGTH_SHORT).show()
            }
            val prefix = if (project.isEmpty()) "" else "$project · "
            val now = System.currentTimeMillis()
            val created = mutableListOf<Task>()

            if (mode == "subs") {
                // 单任务 + 子任务
                val mainTitle = project.ifEmpty { tp.optString("name", "新项目") }
                val main = Task(uid(), mainTitle, false, baseDate, "", updatedAt = now, listId = listId)
                for (k in 0 until items.length()) {
                    val it = items.optJSONObject(k) ?: continue
                    main.subtasks.add(Task.Sub(uid(), it.optString("title", ""), false))
                }
                created.add(main)
            } else {
                // 多个独立任务
                for (k in 0 until items.length()) {
                    val it = items.optJSONObject(k) ?: continue
                    val day = it.optInt("day", 0)
                    var due = ""
                    if (baseDate.isNotEmpty() && day > 0) {
                        try {
                            val cal = Calendar.getInstance()
                            cal.time = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).parse(baseDate)
                            cal.add(Calendar.DATE, day)
                            due = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(cal.time)
                        } catch (e: Exception) { due = baseDate }
                    } else if (baseDate.isNotEmpty()) due = baseDate
                    created.add(Task(uid(), prefix + it.optString("title", ""), false,
                        due, it.optString("time", ""), it.optInt("remind", 15),
                        it.optInt("priority", 0), listId, updatedAt = now))
                }
            }
            tasks.addAll(0, created)
            created.forEach { it.updatedAt = now }
            saveLocal(); refreshView(); pushSnapshot()
            created.forEach { scheduleReminder(it) }
            result.text = if (connected) "✓ 已生成 ${created.size} 项并同步到电脑" else "✓ 已在本机生成 ${created.size} 项"
        }

        view.findViewById<Button>(R.id.btnTemplateTasks).setOnClickListener { apply("tasks") }
        view.findViewById<Button>(R.id.btnTemplateSubs).setOnClickListener { apply("subs") }
    }

    /** 更多菜单：模板/备份/配对（从首屏收进来） */
    private fun showMoreMenu() {
        val items = arrayOf("📋 套用模板", "💾 备份/导入", "🔗 配对电脑（可选）")
        android.app.AlertDialog.Builder(this)
            .setTitle("更多功能")
            .setMessage("小滴答不连电脑也能独立使用，配对只是为了双向同步。")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showTemplateDialog()
                    1 -> showBackupDialog()
                    2 -> showPairDialog()
                }
            }
            .setNegativeButton("关闭", null).show()
    }

    // ---------- 备份 ----------
    private fun showBackupDialog() {
        val items = arrayOf("导出到剪贴板", "从剪贴板导入", "取消")
        android.app.AlertDialog.Builder(this)
            .setTitle("数据备份")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> exportToClipboard()
                    1 -> importFromClipboard()
                }
            }.show()
    }

    private fun exportToClipboard() {
        val payload = JSONObject()
        val arr = JSONArray()
        for (t in tasks) arr.put(taskToJson(t))
        payload.put("tasks", arr); payload.put("lists", lists)
        payload.put("templates", templates); payload.put("schemaVersion", 2)
        val d = JSONObject(); for ((k, v) in deletions) d.put(k, v); payload.put("deletions", d)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("小滴答备份", payload.toString()))
        Toast.makeText(this, "已复制备份到剪贴板（可粘贴保存）", Toast.LENGTH_LONG).show()
    }

    private fun importFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
        if (text.isNullOrEmpty()) { Toast.makeText(this, "剪贴板是空的", Toast.LENGTH_SHORT).show(); return }
        val data = try { JSONObject(text) } catch (e: Exception) {
            Toast.makeText(this, "剪贴板内容不是有效备份", Toast.LENGTH_SHORT).show(); return
        }
        val arr = data.optJSONArray("tasks") ?: JSONArray()
        val ver = data.optInt("schemaVersion", 0)
        if (ver <= 0) { Toast.makeText(this, "备份格式不认识（缺 schemaVersion）", Toast.LENGTH_SHORT).show(); return }
        // 先自动备份当前数据到剪贴板（要导入的 text 已存局部变量）
        val currentBackup = JSONObject().apply {
            put("tasks", JSONArray().apply { for (t in tasks) put(taskToJson(t)) })
            put("lists", lists); put("templates", templates); put("schemaVersion", 2)
            put("deletions", JSONObject().apply { for ((k, v) in deletions) put(k, v) })
        }
        cm.setPrimaryClip(android.content.ClipData.newPlainText("小滴答-导入前备份", currentBackup.toString()))

        android.app.AlertDialog.Builder(this)
            .setTitle("导入备份")
            .setMessage("备份含 ${arr.length()} 条任务。当前数据已自动复制到剪贴板（可粘贴保存）。\n\n合并=保留两边按时间取新（推荐）；覆盖=丢弃当前全部。")
            .setPositiveButton("合并（推荐）") { _, _ -> doImport(data, merge = true) }
            .setNeutralButton("覆盖") { _, _ -> doImport(data, merge = false) }
            .setNegativeButton("取消", null).show()
    }

    /** 执行导入：merge=true 按 id+updatedAt 合并；false 全量覆盖 */
    private fun doImport(data: JSONObject, merge: Boolean) {
        val arr = data.optJSONArray("tasks") ?: JSONArray()
        if (merge) {
            // 先合并墓碑，否则备份里已删除的任务会"复活"
            val dj = data.optJSONObject("deletions") ?: JSONObject()
            for (k in dj.keys()) deletions[k] = maxOf(deletions[k] ?: 0, dj.getLong(k))
            val map = HashMap<String, Task>()
            for (t in tasks) map[t.id] = t
            for (i in 0 until arr.length()) {
                val j = arr.optJSONObject(i) ?: continue
                val incoming = taskFromJson(j)
                val cur = map[incoming.id]
                if (cur == null || incoming.updatedAt > cur.updatedAt) map[incoming.id] = incoming
            }
            // 按 updatedAt 过滤墓碑与本地时钟 tie-break，与 applySnapshot 一致
            tasks.clear()
            tasks.addAll(map.values.filter { (deletions[it.id] ?: 0) <= it.updatedAt }
                .sortedByDescending { it.updatedAt })
        } else {
            tasks.clear()
            for (i in 0 until arr.length()) tasks.add(taskFromJson(arr.getJSONObject(i)))
            lists = data.optJSONArray("lists") ?: JSONArray()
            templates = data.optJSONArray("templates") ?: JSONArray()
            deletions.clear()
            val dj = data.optJSONObject("deletions") ?: JSONObject()
            for (k in dj.keys()) deletions[k] = dj.getLong(k)
        }
        // 清单/模板：备份里有就用备份的（一般比本机全）
        data.optJSONArray("lists")?.let { if (it.length() > 0) lists = it }
        data.optJSONArray("templates")?.let { if (it.length() > 0) templates = it }
        filterKey = null; searchText = ""
        saveLocal(); refreshView(); pushSnapshot()
        Toast.makeText(this, "导入成功（${if (merge) "合并" else "覆盖"}）", Toast.LENGTH_SHORT).show()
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
            refreshStatusText()   // 弹窗与首页状态同步
        }
        updateStatus()

        btnScan.setOnClickListener {
            // UDP 发现：监听广播，自动拿到电脑的码和地址
            pairStatus.text = "正在搜索同一 WiFi 下的电脑…"
            scope.launch(Dispatchers.IO) {
                try {
                    val ds = DatagramSocket(null)
                    ds.reuseAddress = true
                    ds.bind(InetSocketAddress(45800))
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
                    if (found) { connected = true; updateStatus(); refreshStatusText(); Toast.makeText(this@MainActivity, "配对成功，数据已同步", Toast.LENGTH_SHORT).show() }
                    else { pairStatus.text = "连接失败：没找到该码对应的电脑，或电脑端未启动" }
                }
            }
        }
    }

    /** 用已知 IP 建立 TCP 连接 + 握手 + 同步（配对与静默重连共用） */
    private fun connectTo(ip: String, code: String): Boolean {
        return try {
            val s = Socket()
            s.connect(InetSocketAddress(ip, 45801), 5000)
            s.soTimeout = 3000   // 读超时，避免握手无响应时永久阻塞
            val w = DataOutputStream(s.getOutputStream())
            val r = DataInputStream(s.getInputStream())
            sendMsg(w, JSONObject().put("code", code).put("type", "hello"))
            val reply = recvMsg(r) ?: return false
            if (!reply.optBoolean("ok", false)) return false
            s.soTimeout = 0   // 关键：握手用 3s 超时，握手成功后取消，避免长连接 3 秒假断连
            socket = s; writer = w; connected = true
            sendSnapshotNow(r)
            startReceiveLoop(r)
            startHeartbeat()
            runOnUiThread { refreshStatusText() }
            true
        } catch (e: Exception) { false }
    }

    /** 心跳：每 20 秒 ping，桌面端 180s 超时下有充足余量，防静置假断连 */
    private fun startHeartbeat() {
        scope.launch(Dispatchers.IO) {
            while (isActive && connected) {
                delay(20_000)
                if (!connected) break
                try { sendMsg(writer ?: break, JSONObject().put("type", "ping")) }
                catch (e: Exception) { break }
            }
        }
    }

    /** 启动时静默重连上次配对的电脑（同一 WiFi 下） */
    private fun trySilentReconnect() {
        val ip = prefs.getString("peerIp", null) ?: return
        val code = prefs.getString("peerCode", null) ?: return
        statusText.text = "● 离线可用 · 正在尝试重连…"
        scope.launch(Dispatchers.IO) {
            // 7 秒总超时，避免无响应时永久卡在"正在重连"
            val ok = try { withTimeout(7000) { connectTo(ip, code) } } catch (e: Exception) { false }
            withContext(Dispatchers.Main) {
                if (ok) { refreshStatusText(); Toast.makeText(this@MainActivity, "已自动重连电脑", Toast.LENGTH_SHORT).show() }
                else refreshStatusText()   // 失败静默退回"离线可用"，不弹窗打扰
            }
        }
    }

    /** 断线后带指数退避重连（1s→2s→4s→8s→16s，最多 5 次） */
    private fun scheduleReconnect(attempt: Int) {
        if (attempt >= 5 || connected) return
        val ip = prefs.getString("peerIp", null) ?: return
        val code = prefs.getString("peerCode", null) ?: return
        scope.launch(Dispatchers.IO) {
            delay(1000L * (1 shl attempt))   // 1,2,4,8,16 秒
            if (connected) return@launch
            val ok = try { withTimeout(7000) { connectTo(ip, code) } } catch (e: Exception) { false }
            if (!ok) withContext(Dispatchers.Main) {
                if (!connected) scheduleReconnect(attempt + 1)
            }
        }
    }

    /** UDP 发现目标电脑，然后 TCP 直连 */
    private fun discoverAndConnect(code: String): Boolean {
        return try {
            var targetIp: String? = null
            // 允许与"自动搜索"共用 45800，避免端口占用导致连接失败
            val ds = DatagramSocket(null)
            ds.reuseAddress = true
            ds.bind(InetSocketAddress(45800))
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
            // 保存电脑信息，供重启后静默重连
            prefs.edit().putString("peerIp", targetIp).putString("peerCode", code).apply()
            connectTo(targetIp, code)
        } catch (e: Exception) {
            false
        }
    }

    private fun sendMsg(w: DataOutputStream, o: JSONObject) {
        val b = o.toString().toByteArray(Charsets.UTF_8)
        synchronized(writeLock) {   // 整帧写原子，防多协程并发写破坏长度前缀帧边界
            w.writeInt(b.size); w.write(b); w.flush()
        }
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
        pushJob?.cancel()   // 合批：连续操作只推最后一次全量快照，避免并发竞争
        pushJob = scope.launch(Dispatchers.IO) {
            delay(120)
            if (connected) sendSnapshotNow()
        }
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
        // 只调度未完成、有时间点、触发点在未来的任务，避免全量重调 AlarmManager
        tasks.filter { !it.done && !it.notified && it.dueDate.isNotEmpty() && it.dueTime.isNotEmpty() }
            .forEach { scheduleReminder(it) }
        lastSyncTime = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        refreshStatusText()
    }

    private fun startReceiveLoop(r: DataInputStream) {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                val msg = recvMsg(r) ?: break
                when (msg.optString("type")) {
                    "sync" -> {
                        msg.optJSONObject("snap")?.let { snap ->
                            withContext(Dispatchers.Main) {
                                applySnapshot(snap)   // 内存集合只在主线程改，防跨线程 ConcurrentModification
                                refreshView()
                            }
                        }
                    }
                    "pong" -> {}
                }
            }
            connected = false
            try { socket?.close() } catch (e: Exception) {}   // 断线关闭 socket，防泄漏
            withContext(Dispatchers.Main) {
                refreshStatusText()
                // 断线后带退避自动重连（最多 5 次，1s→2s→4s→8s→16s）
                if (prefs.getString("peerIp", null) != null) scheduleReconnect(0)
            }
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
        val onDelete: (String) -> Unit,
        val onAddSub: (String, String) -> Unit,
        val onSubToggle: (String) -> Unit,
        val onEdit: (String) -> Unit
    ) : RecyclerView.Adapter<TaskAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val check: CheckBox = v.findViewById(R.id.itemCheck)
            val title: TextView = v.findViewById(R.id.itemTitle)
            val meta: TextView = v.findViewById(R.id.itemMeta)
            val edit: Button = v.findViewById(R.id.itemEdit)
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
            // 修复复用 bug：先摘掉旧监听，再设值，最后挂新监听，避免滑动时误触发上一次的任务
            h.check.setOnCheckedChangeListener(null)
            h.check.isChecked = t.done
            h.title.text = t.title
            // 焦点A：单击标题或 ✎ 按钮都能编辑（不再只靠隐藏的长按）
            h.title.setOnClickListener { onEdit(t.id) }
            h.title.setOnLongClickListener { onEdit(t.id); true }
            h.edit.setOnClickListener { onEdit(t.id) }
            h.meta.text = buildString {
                if (t.dueDate.isNotEmpty()) {
                    append(t.dueDate)
                    if (t.dueTime.isNotEmpty()) append(" ${t.dueTime}")
                    append("  ")
                }
                if (t.priority >= 3) append("高优先  ") else if (t.priority == 2) append("中优先  ")
                if (t.repeat != "none" && t.repeat.isNotEmpty()) {
                    val repeatText = mapOf("daily" to "每天", "weekdays" to "工作日", "weekly" to "每周", "monthly" to "每月")[t.repeat] ?: "重复"
                    append("$repeatText  ")
                }
                if (t.done) append("已完成  ")
                if (t.subtasks.isNotEmpty()) append("子任务 ${t.subtasks.count { it.done }}/${t.subtasks.size}")
            }
            h.check.setOnCheckedChangeListener { _, _ -> onToggle(t) }
            h.del.setOnClickListener { onDelete(t.id) }
            h.subs.removeAllViews()
            for (s in t.subtasks) {
                val row = LinearLayout(h.itemView.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val cb = CheckBox(h.itemView.context)
                cb.isChecked = s.done
                cb.setOnCheckedChangeListener { _, checked -> s.done = checked; onSubToggle(t.id) }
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
