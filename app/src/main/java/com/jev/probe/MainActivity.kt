package com.jev.probe

import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.SwitchCompat
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences(ShotService.PREFS, MODE_PRIVATE) }
    private val onPreferenceChange = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == ShotService.KEY_BUBBLE_HIDDEN) updateAccStatus()
    }
    private val accessibilityManager by lazy { getSystemService(AccessibilityManager::class.java) }
    private val accessibilityServicesListener by lazy {
        AccessibilityManager.AccessibilityServicesStateChangeListener { updateAccStatus() }
    }
    private var importResult: ((String, String) -> Unit)? = null
    private var pickToken: String? = null
    private var suggestedName = ""
    private var guideDialog: AlertDialog? = null
    private var guideFirstRun = false
    private var resumeGuideAfterSettings = false
    private val pickScreenshots = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { images ->
        if (images.isNotEmpty()) importScreenshots(images)
        else importResult = null
    }
    private val pickText = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) importText(uri)
        else importResult = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        setContentView(R.layout.activity_main)
        findViewById<ScrollView>(R.id.homeScroll).setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        findViewById<Button>(R.id.btnAccSettings).setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        findViewById<Button>(R.id.btnShowBubble).setOnClickListener {
            val service = ShotService.instance
            if (service == null) {
                findViewById<Button>(R.id.btnAccSettings).performClick()
            } else {
                service.showFloatingBubble()
                Toast.makeText(this, R.string.bubble_is_open, Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnMemory).setOnClickListener { showMemoryList() }
        findViewById<Button>(R.id.btnGuide).setOnClickListener { showGuide(0, firstRun = false) }

        val editKey = findViewById<EditText>(R.id.editKey)
        editKey.setText(prefs.getString(ShotService.KEY_DS, ""))
        findViewById<Button>(R.id.btnSaveKey).setOnClickListener {
            prefs.edit()
                .putString(ShotService.KEY_DS, editKey.text.toString().trim())
                .apply()
            Toast.makeText(this, "Key 已存到本机", Toast.LENGTH_SHORT).show()
        }

        val token = intent.getStringExtra(MEMORY_PICK)
        if (token != null) {
            val title = ShotService.instance?.memoryPickTitle(token)
            if (title == null) {
                finish()
                return
            }
            pickToken = token
            suggestedName = title
            if (intent.getBooleanExtra(MEMORY_CREATE, false)) {
                editMemory(onCancel = ::showMemoryList)
            } else showMemoryList()
        }
        if (token == null && !prefs.getBoolean(KEY_GUIDE_DONE, false)) {
            findViewById<ScrollView>(R.id.homeScroll).post { showGuide(0, firstRun = true) }
        }
    }

    private fun showMemoryList() {
        val entries = ReplyMemory.entries(this).values.toList()
        val activeId = pickToken?.let { ShotService.instance?.memoryPickActiveId(it) }
        val builder = AlertDialog.Builder(this).setTitle(if (pickToken == null) "记忆库" else "选择记忆")
            .setPositiveButton("新建记忆") { _, _ -> editMemory(onCancel = ::showMemoryList) }
            .setNegativeButton(if (pickToken == null) "关闭" else "返回") { _, _ -> completePick() }
            .setNeutralButton("导入 TXT", null)
            .setOnCancelListener { completePick() }
        if (entries.isEmpty()) builder.setMessage("还没有聊天记忆。")
        else builder.setItems(entries.map { if (it.id == activeId) "${it.label}（当前使用）" else it.label }.toTypedArray()) { _, index ->
            val entry = entries[index]
            if (pickToken != null) completePick(entry.id)
            else editMemory(entry, onCancel = ::showMemoryList)
        }
        val library = builder.show()
        library.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            importResult = { text, status ->
                if (library.isShowing) {
                    library.dismiss()
                    editMemory(initialText = text, importStatus = status, onCancel = ::showMemoryList)
                }
            }
            pickText.launch("text/plain")
        }
    }

    private fun completePick(name: String? = null) {
        val token = pickToken ?: return
        pickToken = null
        finish()
        ShotService.instance?.finishMemoryPick(token, name)
    }

    private fun editMemory(
        existing: MemoryEntry? = null,
        initialText: String = "",
        importStatus: String = "",
        onCancel: () -> Unit = {},
    ) {
        val name = EditText(this).apply {
            hint = "记忆名称（如：联系人）"
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(ReplyMemory.NAME_LIMIT))
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setText(existing?.label ?: suggestedName)
        }
        val note = EditText(this).apply {
            hint = "记忆正文，可直接填写或修改"
            minLines = 3
            maxLines = 8
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(InputFilter.LengthFilter(ReplyMemory.NOTE_LIMIT))
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setText(existing?.note ?: initialText)
        }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(name)
            addView(note)
        }
        val status = TextView(this).apply { text = importStatus }
        val importButton = Button(this).apply { text = "添加旧聊天截图" }
        val importTextButton = Button(this).apply { text = "导入聊天 TXT" }
        fields.addView(importTextButton)
        fields.addView(importButton)
        fields.addView(TextView(this).apply { text = "本机读不清时，所选截图会交给 DeepSeek 复核。" })
        fields.addView(status)
        val builder = AlertDialog.Builder(this)
            .setTitle("聊天记忆")
            .setMessage(if (pickToken != null) "可以导入旧聊天，也可以直接保存，让句伴从这次聊天开始记录。"
                else "名称和正文都可以修改。同一份记忆可以给不同聊天应用里的私聊使用。")
            .setView(ScrollView(this).apply { addView(fields) })
            .setPositiveButton("保存", null)
            .setNegativeButton("返回") { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
        if (existing != null) {
            builder.setNeutralButton("删除", null)
        }
        val dialog = builder.show()
        if (existing != null) {
            val binding = ChatHistory.open(this).bindings()[existing.id]
            fields.addView(SwitchCompat(this).apply {
                text = "自动匹配这份记忆"
                isChecked = ReplyMemory.autoMatchEnabled(this@MainActivity, existing.id, binding)
                setOnCheckedChangeListener { _, enabled ->
                    ReplyMemory.setAutoMatchEnabled(this@MainActivity, existing.id, enabled)
                }
            })
            fields.addView(TextView(this).apply { text = "关闭后仍可手动选择。" })
            fields.addView(Button(this).apply {
                text = "查看和编辑聊天记录"
                setOnClickListener { showRecorded(existing.id) }
            })
        }
        fun prepareImport() {
            importResult = { recognized, result ->
                if (dialog.isShowing) {
                    val previous = note.text.toString().trimEnd()
                    val combined = listOf(previous, recognized).filter { it.isNotBlank() }.joinToString("\n\n")
                    if (combined.length <= ReplyMemory.NOTE_LIMIT) {
                        note.setText(combined)
                        status.text = result
                    } else {
                        status.text = "$result 合并后超过 ${ReplyMemory.NOTE_LIMIT} 字，请导入到另一份记忆。"
                    }
                }
            }
        }
        importTextButton.setOnClickListener {
            prepareImport()
            pickText.launch("text/plain")
        }
        importButton.setOnClickListener {
            prepareImport()
            pickScreenshots.launch("image/*")
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val label = name.text.toString().trim()
            val summary = note.text.toString().trim()
            when {
                label.isEmpty() -> name.error = "请填写记忆名称"
                summary.isEmpty() && existing == null && pickToken == null -> note.error = "请导入 TXT、添加截图或填写聊天文字"
                ReplyMemory.entries(this).values.any { it.id != existing?.id && it.label == label } ->
                    name.error = "已有同名记忆，请改名或从列表编辑"
                else -> {
                    val id = ReplyMemory.save(this, existing?.id, label, summary)
                    dialog.dismiss()
                    if (pickToken != null) completePick(id)
                    else {
                        Toast.makeText(this, "记忆已保存", Toast.LENGTH_SHORT).show()
                        onCancel()
                    }
                }
            }
        }
        if (existing != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                AlertDialog.Builder(this)
                    .setMessage("删除「${existing.label}」、自动记录、手选关联和待跟进？")
                    .setPositiveButton("删除") { _, _ ->
                        ReplyMemory.delete(this, existing.id)
                        dialog.dismiss()
                        onCancel()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun showRecorded(id: String, before: Long = Long.MAX_VALUE) {
        val history = ChatHistory.open(this)
        val rows = history.recorded(id, 51, before)
        val page = rows.take(50)
        val builder = AlertDialog.Builder(this).setTitle("自动记录 · 点一条修改")
            .setNegativeButton("返回", null)
        if (page.isEmpty()) builder.setMessage("还没有自动记录。")
        else builder.setItems(page.map { it.line.rendered }.toTypedArray()) { _, index ->
            val record = page[index]
            val edit = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                filters = arrayOf(InputFilter.LengthFilter(600))
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                setText(record.line.text)
                setSelection(length())
            }
            val editor = AlertDialog.Builder(this).setTitle("编辑聊天文字").setView(edit)
                .setNegativeButton("返回") { _, _ -> showRecorded(id, before) }
                .setOnCancelListener { showRecorded(id, before) }
                .setPositiveButton("保存", null).show()
            editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val corrected = edit.text.toString().trim()
                if (corrected.isNotBlank() && history.editRecorded(id, record.id, corrected)) {
                    editor.dismiss()
                    showRecorded(id, before)
                } else edit.error = "请输入非空且不重复的记录"
            }
        }
        if (rows.size > page.size) builder.setPositiveButton("更早记录") { _, _ -> showRecorded(id, page.last().id) }
        if (before != Long.MAX_VALUE) builder.setNeutralButton("最新记录") { _, _ -> showRecorded(id) }
        builder.show()
    }

    private fun showGuide(step: Int, firstRun: Boolean) {
        if (isDestroyed || isFinishing) return
        guideFirstRun = firstRun
        guideDialog?.dismiss()
        val builder = AlertDialog.Builder(this)
        var keyInput: EditText? = null
        when (step) {
            0 -> builder.setTitle("欢迎使用句伴")
                .setMessage("句伴是一个悬浮聊天助手。你打开任意聊天，点悬浮球，再点「读取聊天画面」，它读完当前画面后给你三条回复草稿；发不发、发哪条由你决定。\n\n截图只在本机识别。只有你点「读取聊天画面」或「生成」时，相关文字才会发给 DeepSeek。")
                .setPositiveButton("开始设置", null)
                .setNegativeButton(if (firstRun) "稍后再说" else "关闭", null)
            1 -> {
                val input = EditText(this).apply {
                    hint = "输入 DeepSeek API Key"
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    setText(prefs.getString(ShotService.KEY_DS, ""))
                    isSingleLine = true
                    imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                }
                keyInput = input
                val layout = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val padding = (24 * resources.displayMetrics.density).toInt()
                    setPadding(padding, 0, padding, 0)
                    addView(TextView(this@MainActivity).apply {
                        text = "回复草稿由 DeepSeek 生成。Key 只保存在这台手机上；不想填也可以先用「粘贴消息」模式。"
                    })
                    addView(input)
                    addView(TextView(this@MainActivity).apply {
                        text = "获取地址：platform.deepseek.com"
                        setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
                    })
                }
                builder.setTitle("1 / 3 · 保存 API Key")
                    .setView(ScrollView(this).apply { addView(layout) })
                    .setPositiveButton("保存并继续", null)
                    .setNeutralButton("下一步", null)
                    .setNegativeButton("稍后", null)
            }
            2 -> {
                val connected = ShotService.instance != null
                builder.setTitle("2 / 3 · 开启无障碍")
                    .setMessage("句伴通过无障碍服务读取当前聊天画面和输入框。不开就无法读屏，但主页仍可粘贴文字使用。\n\n当前状态：" +
                        if (connected) "已连接" else "未连接")
                    .setPositiveButton(if (connected) "下一步" else "去开启", null)
                    .setNeutralButton("重新检测", null)
                    .setNegativeButton("稍后", null)
            }
            3 -> {
                val connected = ShotService.instance != null
                builder.setTitle("3 / 3 · 打开悬浮球")
                    .setMessage(if (connected) "悬浮球会停在其他应用上层。回到任意聊天，点它打开面板，再点「读取聊天画面」；拖动可换位置，长按可隐藏。"
                        else "还没有连接无障碍服务。先在系统设置里开启句伴，再回来打开悬浮球。")
                    .setPositiveButton(if (connected) "打开悬浮球" else "去开启", null)
                    .setNegativeButton(if (firstRun) "完成" else "关闭", null)
            }
            else -> builder.setTitle("开始使用")
                .setMessage("1. 打开任意聊天对话\n2. 点悬浮球，再点「读取聊天画面」，等它读完当前画面\n3. 选一条草稿，点一下会尝试填入输入框；填不进去会自动复制\n\n没有聊天画面时，也可以在句伴主页用「粘贴消息」生成。\n\n隐私：截图只在本机识别；只有点「读取聊天画面」或「生成」时，相关文字才会发给 DeepSeek。记忆和 Key 都只存在本机。")
                .setPositiveButton("完成", null)
                .setNegativeButton("再看一遍", null)
        }
        val dialog = builder.create()
        guideDialog = dialog
        dialog.setOnDismissListener { if (guideDialog === dialog) guideDialog = null }
        dialog.setOnShowListener {
            fun completeGuide() {
                if (firstRun) prefs.edit().putBoolean(KEY_GUIDE_DONE, true).apply()
                dialog.dismiss()
            }
            fun openAccessibilitySettings() {
                resumeGuideAfterSettings = true
                dialog.dismiss()
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .onFailure {
                        resumeGuideAfterSettings = false
                        Toast.makeText(this@MainActivity, "没能打开系统设置，请手动开启无障碍。", Toast.LENGTH_LONG).show()
                    }
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                if (step == 4) showGuide(0, firstRun) else completeGuide()
            }
            when (step) {
                0 -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    showGuide(1, firstRun)
                }
                1 -> {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val key = keyInput?.text?.toString()?.trim().orEmpty()
                        if (key.isBlank()) {
                            keyInput?.error = "请填入 API Key；也可以点「下一步」先跳过"
                            return@setOnClickListener
                        }
                        prefs.edit().putString(ShotService.KEY_DS, key).apply()
                        findViewById<EditText>(R.id.editKey).setText(key)
                        showGuide(2, firstRun)
                    }
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        showGuide(2, firstRun)
                    }
                }
                2 -> {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        if (ShotService.instance != null) showGuide(3, firstRun) else openAccessibilitySettings()
                    }
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        showGuide(2, firstRun)
                    }
                }
                3 -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val service = ShotService.instance
                    if (service == null) openAccessibilitySettings()
                    else {
                        service.showFloatingBubble()
                        showGuide(4, firstRun)
                    }
                }
                4 -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    completeGuide()
                }
            }
        }
        dialog.show()
    }

    companion object {
        internal const val MEMORY_PICK = "memory_pick"
        internal const val MEMORY_CREATE = "memory_create"
        private const val KEY_GUIDE_DONE = "guide_done"
    }

    private fun importText(uri: Uri) {
        val onResult = importResult
        importResult = null
        Thread {
            val result = runCatching {
                contentResolver.openInputStream(uri)?.use(ReplyMemory::readText)
                    ?: throw java.io.IOException("无法打开文件")
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                result.onSuccess { text ->
                    val status = "已读取 ${text.length} 字，请校对后保存。"
                    if (onResult == null) editMemory(initialText = text, importStatus = status)
                    else onResult(text, status)
                }.onFailure { error ->
                    val message = (error as? IllegalArgumentException)?.message ?: "无法读取 TXT，请重新选择文件。"
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun importScreenshots(images: List<Uri>) {
        val onResult = importResult
        importResult = null
        if (images.size > 12) {
            Toast.makeText(this, "每次最多添加 12 张截图，可以分批添加。", Toast.LENGTH_LONG).show()
            return
        }
        val progress = AlertDialog.Builder(this)
            .setTitle("正在识别截图")
            .setMessage("0 / ${images.size}")
            .setCancelable(false)
            .show()
        val key = prefs.getString(ShotService.KEY_DS, "").orEmpty()
        Thread {
            val results = mutableListOf<String>()
            val unread = mutableListOf<Int>()
            val needsReview = mutableListOf<Int>()
            var cloudCount = 0
            var cloudUnavailable = false
            val ocr = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            try {
                for ((index, uri) in images.withIndex()) {
                    val local = runCatching { MemoryScreenshot.readLocal(contentResolver, uri, ocr) }.getOrNull()
                    var text = local?.text.orEmpty()
                    if (local == null || local.uncertain) {
                        val cloud = if (key.isBlank() || cloudUnavailable) null else {
                            runCatching { MemoryScreenshot.readDeepSeek(contentResolver, uri, key) }
                                .onFailure {
                                    if (it is java.net.SocketTimeoutException || it is java.net.UnknownHostException) cloudUnavailable = true
                                }.getOrNull()?.takeIf(String::isNotBlank)
                        }
                        if (cloud != null) {
                            text = cloud
                            cloudCount++
                            if ("[看不清]" in text) needsReview.add(index + 1)
                        } else if (text.isNotBlank()) {
                            needsReview.add(index + 1)
                        }
                    }
                    if (text.isBlank()) unread.add(index + 1) else results.add(text)
                    runOnUiThread { if (!isDestroyed) progress.setMessage("${index + 1} / ${images.size}") }
                }
            } finally {
                ocr.close()
            }
            val status = buildString {
                append("${results.size} / ${images.size} 张读到文字。请校对后保存。")
                if (cloudCount > 0) append("\nDeepSeek 识别 $cloudCount 张。")
                if (unread.isNotEmpty()) append("\n第 ${unread.joinToString("、")} 张没读到文字。")
                if (needsReview.isNotEmpty()) append("\n请重点核对第 ${needsReview.joinToString("、")} 张。")
            }
            val text = results.joinToString("\n\n")
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                progress.dismiss()
                if (text.length > ReplyMemory.NOTE_LIMIT) {
                    Toast.makeText(this, "识别文字超过单份上限，请分批导入不同记忆。", Toast.LENGTH_LONG).show()
                } else if (onResult != null) {
                    onResult(text, status)
                } else if (text.isNotBlank()) {
                    editMemory(initialText = text, importStatus = status)
                } else {
                    Toast.makeText(this, status, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    override fun onStart() {
        super.onStart()
        prefs.registerOnSharedPreferenceChangeListener(onPreferenceChange)
        if (Build.VERSION.SDK_INT >= 33) {
            accessibilityManager.addAccessibilityServicesStateChangeListener(accessibilityServicesListener)
        }
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= 33) {
            accessibilityManager.removeAccessibilityServicesStateChangeListener(accessibilityServicesListener)
        }
        prefs.unregisterOnSharedPreferenceChangeListener(onPreferenceChange)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        updateAccStatus()
        if (resumeGuideAfterSettings) {
            resumeGuideAfterSettings = false
            window.decorView.postDelayed({
                if (isDestroyed || isFinishing) return@postDelayed
                showGuide(if (ShotService.instance != null) 3 else 2, guideFirstRun)
            }, 400)
        }
    }

    private fun updateAccStatus() {
        val status = when {
            !isServiceListed() -> getString(R.string.accessibility_disabled)
            ShotService.instance == null -> getString(R.string.accessibility_disconnected)
            else -> {
                val hidden = prefs.getBoolean(ShotService.KEY_BUBBLE_HIDDEN, false)
                val bubbleStatus = if (hidden) R.string.bubble_is_hidden else R.string.bubble_is_open
                getString(R.string.bubble_connection_status, getString(R.string.accessibility_connected), getString(bubbleStatus))
            }
        }
        findViewById<TextView>(R.id.txtAccStatus).text = status
    }

    private fun isServiceListed(): Boolean {
        if (Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 0) return false
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val service = ComponentName(this, ShotService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == service }
    }
}
