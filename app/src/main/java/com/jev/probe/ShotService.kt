package com.jev.probe

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONObject
import java.util.UUID

/**
 * 正式版核心：悬浮球 → 无障碍截屏 → ML Kit 中文离线 OCR → DeepSeek 判断 →
 * 悬浮面板展示意图/风险/3 条候选 → 点候选填入输入框（失败退剪贴板）。
 * 悬浮层用 TYPE_ACCESSIBILITY_OVERLAY，不需要"显示在其他应用上层"权限。
 */
class ShotService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var bubble: FloatingBubble? = null
    private var panel: FloatingPanel? = null
    private var panelPosition: Point? = null
    private var busy = false
    private var panelDismissed = false
    private var panelMinimized = false
    private var panelRevision = 0
    private var panelSource: ChatWindow? = null
    private var pastedPanel = false
    private var memoryPick: MemoryPick? = null
    private val capturesWindow get() = Build.VERSION.SDK_INT >= 34
    private var windowVersion = 0
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private val bubbleHidden get() = prefs.getBoolean(KEY_BUBBLE_HIDDEN, false)
    private val history by lazy { ChatHistory.open(this) }
    private data class ChatTarget(val app: String, val id: Int, val version: Int)
    internal data class ChatWindow(
        val app: String, val id: Int, val version: Int, val title: String, val inputTop: Int?, val media: List<Rect>,
        val group: Boolean, val titleBounds: Rect?, val headerBottom: Int?,
    ) {
        fun matches(current: ChatWindow?): Boolean {
            if (current == null || current.app != app || current.id != id ||
                current.title != title || current.group != group) return false
            // 标题相同即可视为同一个聊天；标题读不到时才依赖窗口版本。
            return current.version == version || title.isNotBlank()
        }

        fun canVerifyAgain(current: ChatWindow): Boolean = current.app == app && current.id == id

        fun recognizedTitle(frame: ChatFrame): String = ChatFrame.resolveTitle(title, frame.title)
    }
    private data class Turn(
        val source: ChatWindow?, val frame: ChatFrame, val name: String? = null, val fresh: Int = 0, val cached: Boolean = false,
    ) {
        val title: String get() = source?.recognizedTitle(frame) ?: ChatFrame.resolveTitle("", frame.title)
        val label: String get() = title.ifBlank { "未确认标题" }
        val supportsMemory: Boolean get() = source != null && !source.group && !frame.group &&
            (source.inputTop != null || frame.titleKey != null) &&
            (title.isNotBlank() || frame.titleKey != null)
    }

    private data class Regeneration(val previous: Turn, val purpose: String)
    private data class MemoryPick(val token: String, val turn: Turn, val purpose: String, val back: (Turn) -> Unit)
    private data class StarterChat(val window: ChatWindow, val title: String, val titleKey: String? = null)
    private data class TitleCandidate(val text: String, val distance: Int, val bounds: Rect)

    private fun chatWindow(expected: ChatTarget? = null): ChatWindow? {
        val root = rootInActiveWindow ?: return null
        val app = root.packageName?.toString() ?: return null
        if (app == packageName || app == "com.android.systemui") return null
        if (expected != null && ChatTarget(app, root.windowId, windowVersion) != expected) return null
        val rect = Rect()
        root.getBoundsInScreen(rect)
        val width = rect.width()
        val height = rect.height()
        if (width <= 0 || height <= 0) return null
        val density = resources.displayMetrics.density
        var inputTop: Int? = null
        var group = false
        val titles = mutableListOf<TitleCandidate>()
        val media = mutableListOf<Rect>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        repeat(360) {
            val node = queue.removeFirstOrNull() ?: return@repeat
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            bounds.offset(-rect.left, -rect.top)
            if (node.isVisibleToUser) {
                if (node.isEditable && bounds.top >= height * 0.40) {
                    if (node.isPassword) return null
                    inputTop = maxOf(inputTop ?: 0, bounds.top)
                }
                if (bounds.centerY() in (23 * density).toInt()..(91 * density).toInt()) {
                    val value = ChatFrame.header(node.text?.toString().orEmpty())
                    val description = ChatFrame.header(node.contentDescription?.toString().orEmpty())
                    group = group || ChatFrame.isGroupHeader(value) || ChatFrame.isGroupHeader(description)
                    val title = value.ifBlank {
                        if (node.className?.toString()?.endsWith("TextView") == true && !node.isClickable) description else ""
                    }
                    if (ChatFrame.isTitleCandidate(title, bounds, width, density) && !node.isEditable) {
                        titles.add(TitleCandidate(title, kotlin.math.abs(bounds.centerX() - width / 2), Rect(bounds)))
                    }
                }
                if (node.className?.toString()?.endsWith("ImageView") == true && bounds.top >= 80 * density &&
                    bounds.width() in (60 * density).toInt()..(width * 0.8).toInt() && bounds.height() >= 54 * density) {
                    media.add(bounds)
                }
            }
            for (i in 0 until minOf(node.childCount, 60)) node.getChild(i)?.let(queue::add)
        }
        // 通用聊天识别：页面下半部有可编辑输入框，才认为是聊天对话。
        val composerTop = inputTop ?: return null
        val best = titles.minByOrNull { it.distance }
        val title = best?.text.orEmpty()
        val titleBounds = best?.bounds
        val headerBottom = titleBounds?.bottom?.plus((10 * density).toInt())
            ?.takeIf { it >= 56 * density && it < height * 0.35 }
        return ChatWindow(app, root.windowId, windowVersion, title, composerTop, media,
            group || ChatFrame.isGroupHeader(title), titleBounds, headerBottom)
    }

    private fun stillIn(source: ChatWindow): Boolean {
        if (instance !== this) return false
        if (bubbleHidden || panelDismissed) {
            busy = false
            return false
        }
        val current = chatWindow()
        if (source.matches(current)) return true
        Log.d("ChatCapture", "chat validation lost: activeChat=${current != null} sameWindow=${current?.id == source.id} sameVersion=${current?.version == source.version}")
        showChatChanged()
        return false
    }

    private fun showChatChanged() {
        showPanel("没能确认还是同一个聊天。请回到刚才的聊天后重试。", listOf(
            "重新读取聊天画面" to { onBubbleTap() },
            "粘贴聊天消息" to { showPastedInput() },
        ))
    }

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    // ---------- 生命周期 ----------

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        showBubble()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) windowVersion++
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        removeOverlays()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------- 悬浮球 ----------

    fun showFloatingBubble() {
        prefs.edit().putBoolean(KEY_BUBBLE_HIDDEN, false).apply()
        showBubble()
    }

    private fun showBubble() {
        if (bubbleHidden || bubble != null) return
        val w = wm ?: getSystemService(WindowManager::class.java).also { wm = it }
        val lastPosition = if (prefs.contains(KEY_BUBBLE_X) && prefs.contains(KEY_BUBBLE_Y)) {
            Point(prefs.getInt(KEY_BUBBLE_X, 0), prefs.getInt(KEY_BUBBLE_Y, 0))
        } else null
        val icon = FloatingBubble(this, w, ::onFloatingBubbleTap, ::closeFloatingBubble) { point ->
            prefs.edit().putInt(KEY_BUBBLE_X, point.x).putInt(KEY_BUBBLE_Y, point.y).apply()
        }
        icon.show(lastPosition)
        bubble = icon
    }

    private fun closeFloatingBubble() {
        prefs.edit().putBoolean(KEY_BUBBLE_HIDDEN, true).apply()
        hideBubble()
        if (!busy && panel != null && (pastedPanel || panelSource != null)) minimizePanel() else dismissPanel()
    }

    private fun hideBubble() {
        bubble?.let { runCatching { wm?.removeView(it) } }
        bubble = null
    }

    private fun removeOverlays() {
        hideBubble()
        hidePanel()
        wm = null
    }

    // ---------- 主链路 ----------

    private fun onFloatingBubbleTap() {
        if (panelMinimized && (pastedPanel || panelSource?.matches(chatWindow()) == true)) {
            panelMinimized = false
            panel?.visibility = View.VISIBLE
            return
        }
        if (busy) {
            toast("正在处理当前聊天，请稍等")
            return
        }
        panelPosition = null
        showPastedInput()
    }

    private fun showPastedInput(
        text: String = "",
        error: String = "",
        memoryId: String? = null,
    ) {
        pastedPanel = true
        panelDismissed = false
        panelMinimized = false
        panelSource = null
        memoryPick = null
        val entry = memoryId?.let { ReplyMemory.entries(this)[it] }
        val memoryLabel = entry?.let { "保存到「${it.label}」" } ?: "未选记忆"
        val summary = listOf(
            "粘贴聊天消息",
            "可连续追加，最后一行优先回复。点生成后，文字会发给 DeepSeek。",
            memoryLabel,
            error,
        ).filter(String::isNotBlank).joinToString("\n")
        val textActions = mutableListOf<Pair<String, (String) -> Unit>>()
        textActions += (if (entry == null) "选择记忆" else "更换记忆") to { current ->
            showPastedMemoryPicker(current, entry?.id)
        }
        if (entry != null) textActions += "仅保存到记忆" to { current ->
            submitPasted(current, entry.id, generate = false)
        }
        val input = FloatingPanel.TextInput(
            hint = "把复制的消息贴在这里",
            submit = "生成回复",
            initial = text,
            limit = PASTED_MESSAGE_LIMIT,
            emptyError = "请先粘贴消息",
            appendClipboard = true,
            topAction = "读取聊天画面" to { onBubbleTap() },
            extraTopAction = "主动聊聊" to { onBubbleTap(offerRewrite = false, starter = true) },
            textActions = textActions,
        ) { message ->
            submitPasted(message, entry?.id, generate = true)
        }
        showPanel(summary, input = input)
    }

    private fun showPastedMemoryPicker(text: String, selected: String?) {
        val entries = ReplyMemory.entries(this).values.sortedBy { it.label }
        if (entries.isEmpty()) {
            showPastedInput(text, "记忆库还是空的，可在句伴主页新建记忆。")
            return
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            "返回" to { showPastedInput(text, memoryId = selected) },
            "本次不存记忆" to { showPastedInput(text) },
        )
        actions += entries.map { entry ->
            val label = if (entry.id == selected) "${entry.label}（当前使用）" else entry.label
            label to { showPastedInput(text, memoryId = entry.id) }
        }
        showPanel("选择记忆\n这次粘贴的消息会保存到你选的记忆。", actions)
    }

    private fun startConversation(chat: StarterChat?, selected: String? = null, previous: List<String> = emptyList()) {
        val source = chat?.window
        if (source != null && !stillIn(source)) return
        val entries = ReplyMemory.entries(this)
        val memoryId = if (selected != null || chat == null) selected else {
            val bindings = history.bindings()
            val chosen = chat.titleKey?.let { history.chosenMemory(chat.window.app, it) }
                ?: history.chosenMemory(chat.window.app, chat.title)
            chosen?.takeIf { it in entries } ?: ReplyMemory.matchName(chat.title, chat.window.app, entries, bindings) {
                ReplyMemory.autoMatchEnabled(this, it, bindings[it])
            }
        }
        val entry = memoryId?.let(entries::get)
        if (selected != null && entry == null) {
            showPanel("这份记忆已删除，请重新选择。", listOf("返回" to { startConversation(chat) }))
            return
        }
        val key = prefs.getString(KEY_DS, "").orEmpty()
        if (key.isBlank()) {
            showPanel("请先在句伴保存 DeepSeek API Key。", listOf("返回" to { showPastedInput() }))
            return
        }
        val recent = memoryId?.let { history.recent(it, 100).joinToString("\n") { line -> line.rendered } }.orEmpty()
        val pending = memoryId?.let { history.followUps(it).take(4).map { item -> item.text } }.orEmpty()
        val memory = (entry?.note.orEmpty().takeLast(8000) + "\n" + recent.takeLast(4000)).trim()
        val style = memoryId?.let { history.recent(it, 20, ownOnly = true).takeLast(5).map { line -> line.text.take(180) } }.orEmpty()
        val memoryStatus = entry?.let { "记忆：使用「${it.label}」" } ?: "未使用记忆"
        pastedPanel = source == null
        panelSource = source
        showPanel("主动聊聊\n$memoryStatus\n正在想话题…", working = true)
        val revision = panelRevision
        Thread {
            val news = StarterNews.find(memory)
            val input = ChatAdvice.starterInput(memory, pending, style, previous, news.map { it.title })
            val result = runCatching { ChatAdvice.request(key, ChatAdvice.STARTER_INSTRUCTIONS, input, 700) }
            handler.post {
                if (revision != panelRevision || instance !== this || panelDismissed || bubbleHidden) return@post
                if (source != null && !stillIn(source)) return@post
                result.onSuccess { response ->
                    val candidates = ChatAdvice.options(response, "candidates")
                    if (candidates == null) {
                        showPanel("开场白返回不完整，请重试。", listOf("重试" to { startConversation(chat, memoryId, previous) }))
                        return@onSuccess
                    }
                    showStarters(chat, memoryId, memoryStatus, candidates, news, response)
                }.onFailure {
                    showPanel("开场白生成失败，请重试。", listOf("重试" to { startConversation(chat, memoryId, previous) }))
                }
            }
        }.start()
    }

    private fun showStarters(chat: StarterChat?, memoryId: String?, memoryStatus: String, candidates: List<String>,
                             news: List<StarterNews.Article>, response: JSONObject) {
        val source = chat?.window
        fun back() = showStarters(chat, memoryId, memoryStatus, candidates, news, response)
        val replies = candidates.mapIndexed { index, candidate ->
            fun use(text: String) {
                if (source != null) onPick(text, source)
                else {
                    copyToClipboard(text)
                    dismissPanel()
                    toast("已复制开场白，可在聊天里粘贴")
                }
            }
            FloatingPanel.Reply("开场 " + (index + 1), candidate, onEdit = {
                editReply(candidate, "", ::use, { source == null || stillIn(source) }, ::back)
            }) { use(candidate) }
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            "换一组" to { startConversation(chat, memoryId, candidates) },
            "选择记忆" to {
                val entries = ReplyMemory.entries(this).values.sortedBy { it.label }
                val choices = entries.map { item ->
                    item.label to {
                        if (source != null && !stillIn(source)) return@to
                        if (chat != null) {
                            history.chooseMemory(chat.window.app, chat.titleKey ?: chat.title, item.id)
                        }
                        startConversation(chat, item.id)
                    }
                }
                showPanel("选择记忆", listOf("返回" to ::back) + choices)
            },
        )
        val indices = response.optJSONArray("source_index")
        if (indices != null) for (index in candidates.indices) {
            val article = news.getOrNull(indices.optInt(index, 0) - 1) ?: continue
            actions.add(("开场 " + (index + 1) + " 的来源") to {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(article.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { toast("无法打开来源") }
            })
        }
        val identity = when {
            chat == null -> "\n联系人未确认，点选可复制"
            memoryId != null -> ""
            chat.title.isNotBlank() -> "\n${chat.title}"
            else -> "\n昵称较难辨认，可以选择记忆"
        }
        showPanel("主动聊聊\n$memoryStatus$identity", actions, replies)
    }

    private fun submitPasted(text: String, memoryId: String?, generate: Boolean) {
        val frame = ChatFrame.fromPastedText(text)
        if (frame.lines.isEmpty()) {
            showPastedInput(text, "请先粘贴消息", memoryId)
            return
        }
        val fresh = if (memoryId == null) 0 else {
            if (memoryId !in ReplyMemory.entries(this)) {
                showPastedInput(text, "这份记忆已删除，请重新选择。")
                return
            }
            try {
                history.append(memoryId, frame.lines)
            } catch (_: android.database.sqlite.SQLiteException) {
                showPastedInput(text, "没能保存到本机记忆，请重试。", memoryId)
                return
            }
        }
        if (generate) {
            callDeepSeek(Turn(null, frame, name = memoryId, fresh = fresh))
        } else {
            val saved = if (fresh == 0) "这些消息已在记忆里。" else "已保存 $fresh 条到本机记忆。"
            showPastedInput(text, saved, memoryId)
        }
    }

    private fun onBubbleTap(offerRewrite: Boolean = true, regeneration: Regeneration? = null, starter: Boolean = false) {
        if (panelMinimized && regeneration == null) {
            panelMinimized = false
            val source = panelSource
            if (source != null && source.matches(chatWindow())) {
                panel?.visibility = View.VISIBLE
                return
            }
            hidePanel()
        }
        Log.d("ChatCapture", "bubble tapped busy=$busy")
        if (busy) return toast("正在处理当前聊天，请稍等")
        memoryPick = null
        pastedPanel = false
        panelMinimized = false
        panelSource = null
        panelDismissed = false
        if (regeneration == null) panelPosition = null
        showPanel("正在读取当前聊天…", working = true)
        if (!capturesWindow) panel?.visibility = View.INVISIBLE
        hideBubble()
        val delay = if (regeneration == null) 150L else 420L
        val revision = panelRevision
        handler.postDelayed({ doCapture(offerRewrite, regeneration, starter, revision) }, delay)
    }

    private fun doCapture(offerRewrite: Boolean, regeneration: Regeneration?, starter: Boolean, revision: Int) {
        fun pending() = instance === this && revision == panelRevision && !bubbleHidden && !panelDismissed
        if (!pending()) return
        if (regeneration != null && activeTurn(regeneration.previous) == null) {
            restoreAfterCapture()
            return
        }
        val root = rootInActiveWindow
        val app = root?.packageName?.toString()
        if (root == null || app == null || app == packageName || app == "com.android.systemui") {
            restoreAfterCapture()
            if (starter) startConversation(null)
            else showPastedInput(error = "请打开一个聊天对话，再点「读取聊天画面」。")
            return
        }
        val target = ChatTarget(app, root.windowId, windowVersion)
        val beforeShot = if (capturesWindow) chatWindow(target) else null
        if (beforeShot == null) {
            restoreAfterCapture()
            if (starter) startConversation(null)
            else showPastedInput(error = "当前页面没有找到聊天输入框。请进入一个聊天对话，再点悬浮球。")
            return
        }
        try {
            takeChatScreenshot(target.id, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    if (!pending()) {
                        result.hardwareBuffer.close()
                        return
                    }
                    handleShot(result, target, offerRewrite, regeneration, starter, beforeShot)
                }

                override fun onFailure(errorCode: Int) {
                    if (!pending()) return
                    Log.w("ChatCapture", "capture failed code=$errorCode")
                    restoreAfterCapture()
                    if (starter) {
                        if (instance === this@ShotService && !panelDismissed && !bubbleHidden) startConversation(null)
                    } else if (errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                        showPastedInput(error = getString(R.string.capture_secure))
                    } else {
                        fail("没能读取当前聊天画面\n${errText(errorCode)}")
                    }
                }
            })
        } catch (error: Exception) {
            Log.w("ChatCapture", "screenshot call rejected: ${error.javaClass.simpleName}")
            restoreAfterCapture()
            if (starter) startConversation(null)
            else fail("无法读取聊天画面，请确认仍在聊天对话中，再点一次悬浮球。")
        }
    }

    private fun takeChatScreenshot(windowId: Int, callback: TakeScreenshotCallback) {
        if (Build.VERSION.SDK_INT >= 34) takeScreenshotOfWindow(windowId, mainExecutor, callback)
        else takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor, callback)
    }

    private fun readBitmap(result: ScreenshotResult): Bitmap? {
        val buffer = result.hardwareBuffer
        try {
            val wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
            return when {
                wrapped == null -> null
                wrapped.config == Bitmap.Config.HARDWARE ->
                    wrapped.copy(Bitmap.Config.ARGB_8888, false)
                else -> wrapped
            }
        } finally {
            runCatching { buffer.close() }
        }
    }

    private fun handleShot(
        result: ScreenshotResult,
        target: ChatTarget,
        offerRewrite: Boolean,
        regeneration: Regeneration?,
        starter: Boolean,
        beforeShot: ChatWindow?,
    ) {
        val bitmap = runCatching { readBitmap(result) }.getOrNull()
        restoreAfterCapture()

        if (instance !== this || bubbleHidden || panelDismissed) {
            bitmap?.recycle()
            busy = false
            return
        }
        if (bitmap == null) {
            if (starter) startConversation(null)
            else fail("没有拿到聊天画面，请回到聊天对话后重试。")
            return
        }
        if (isBlackCapture(bitmap)) {
            bitmap.recycle()
            if (starter) startConversation(null) else fail(getString(R.string.capture_blank))
            return
        }

        val source = chatWindow(target) ?: beforeShot?.takeIf { before ->
            chatWindow()?.let(before::canVerifyAgain) == true
        }
        if (source == null) {
            bitmap.recycle()
            fail("聊天窗口已切换，请在当前聊天重新点悬浮球。")
            return
        }
        panelSource = source
        if (offerRewrite && focusedDraft().isNotEmpty()) {
            bitmap.recycle()
            showPanel(getString(R.string.draft_actions), listOf(
                getString(R.string.rewrite_draft) to { if (stillIn(source)) onRewriteTap(source) },
                getString(R.string.generate_reply) to { if (stillIn(source)) onBubbleTap(offerRewrite = false) },
            ))
            return
        }

        showPanel("正在识别当前聊天…", working = true)
        val revision = panelRevision
        // ML Kit 中文离线 OCR（本机识别，不上传图片）
        recognizeFrame(bitmap, source)
            .addOnSuccessListener { frame ->
                if (revision != panelRevision || panelDismissed || instance !== this) return@addOnSuccessListener
                Log.d("ChatCapture", "parsed messages=${frame.lines.size} media=${source.media.size} title=${frame.title.isNotBlank()}")
                if (!starter && frame.lines.isEmpty()) {
                    busy = false
                    showPanel("没有识别到文字消息。聊天中的图片和输入框草稿不会用于生成回复。")
                    return@addOnSuccessListener
                }
                fun useFrame(confirmed: ChatWindow, confirmedFrame: ChatFrame) {
                    if (starter) {
                        val title = confirmed.recognizedTitle(confirmedFrame)
                        val chat = StarterChat(confirmed, title, confirmedFrame.titleKey).takeIf {
                            !confirmed.group && !confirmedFrame.group && title !in setOf("聊天", "聊天信息") &&
                                (confirmed.inputTop != null || confirmedFrame.lines.isNotEmpty()) &&
                                (title.isNotBlank() || confirmedFrame.titleKey != null)
                        }
                        startConversation(chat)
                    } else {
                        useRecognizedFrame(confirmed, confirmedFrame, regeneration)
                    }
                }
                if (stillIn(source)) useFrame(source, frame)
            }
            .addOnFailureListener { e ->
                Log.w("ChatCapture", "OCR failed: ${e.javaClass.simpleName}")
                if (revision == panelRevision && !panelDismissed) {
                    if (starter) startConversation(null) else fail("文字识别失败，请重新点悬浮球。")
                }
            }
            .addOnCompleteListener { bitmap.recycle() }
    }

    private fun useRecognizedFrame(source: ChatWindow, frame: ChatFrame, regeneration: Regeneration?) {
        val title = source.recognizedTitle(frame)
        val turn = Turn(source, frame.copy(title = title))
        val previous = regeneration?.previous
        val sameTitle = previous == null || previous.frame.title == title ||
            (frame.titleKey != null && frame.titleKey == previous.frame.titleKey) ||
            (previous.name != null && (previous.title.isBlank() || turn.title.isBlank()) &&
                previous.frame.sharesRecentMessage(turn.frame))
        if (previous != null && (!sameTitle || previous.frame.group != frame.group)) {
            fail("聊天标题已变，请在当前聊天重新点悬浮球。")
            return
        }
        val match = if (turn.supportsMemory) {
            val entries = ReplyMemory.entries(this)
            val bindings = history.bindings()
            val chosen = frame.titleKey?.let { history.chosenMemory(source.app, it) }
                ?: history.chosenMemory(source.app, turn.title)
            previous?.name?.takeIf { it in entries } ?: ReplyMemory.matchName(
                turn.title, source.app, entries, bindings, chosen,
            ) { id ->
                ReplyMemory.autoMatchEnabled(this, id, bindings[id])
            }
        } else null
        callDeepSeek(if (match == null) turn else withMemory(turn, match), regeneration?.purpose ?: ChatAdvice.DEFAULT_PURPOSE)
    }

    private fun recognizeFrame(bitmap: Bitmap, source: ChatWindow): Task<ChatFrame> {
        val insets = wm?.currentWindowMetrics?.windowInsets
        val statusBottom = insets?.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars())?.top ?: 0
        val bottomInset = insets?.getInsets(android.view.WindowInsets.Type.navigationBars() or android.view.WindowInsets.Type.ime())?.bottom ?: 0
        return ChatFrame.recognize(recognizer, bitmap, resources.displayMetrics.density,
            source.inputTop, source.media, source.headerBottom, statusBottom, bottomInset).onSuccessTask { frame ->
            val key = source.titleBounds?.takeIf { source.title.isBlank() && !source.group && !frame.group }
                ?.let { ChatFrame.visualTitleKey(bitmap, it) }
            Tasks.forResult(frame.copy(titleKey = key ?: frame.titleKey))
        }
    }

    private fun restoreAfterCapture() {
        if (instance !== this) return
        if (!panelMinimized) panel?.visibility = View.VISIBLE
        showBubble()
    }

    // ---------- DeepSeek 判断 ----------


    private fun withMemory(turn: Turn, name: String): Turn {
        if (!turn.supportsMemory) return turn
        return turn.copy(name = name, fresh = history.append(name, turn.frame.lines))
    }

    private fun chooseMemory(turn: Turn, purpose: String, back: (Turn) -> Unit) {
        if (!turn.supportsMemory) return
        val current = activeTurn(turn) ?: return
        showPanel("聊天记忆\n${current.label}\n${memoryStatus(current)}", listOf(
            "返回" to { back(current) },
            "新建记忆" to { openMemoryLibrary(current, purpose, true, back) },
            "选择记忆" to { openMemoryLibrary(current, purpose, false, back) },
        ))
    }

    private fun openMemoryLibrary(turn: Turn, purpose: String, create: Boolean, back: (Turn) -> Unit) {
        val current = activeTurn(turn) ?: return
        val token = UUID.randomUUID().toString()
        memoryPick = MemoryPick(token, current, purpose, back)
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            .putExtra(MainActivity.MEMORY_PICK, token)
            .putExtra(MainActivity.MEMORY_CREATE, create)
        try {
            startActivity(intent)
            panel?.visibility = View.INVISIBLE
        } catch (_: RuntimeException) {
            memoryPick = null
            toast("没能打开记忆库，请到句伴主页打开。")
        }
    }

    internal fun memoryPickTitle(token: String): String? = memoryPick?.takeIf { it.token == token }?.turn?.title
    internal fun memoryPickActiveId(token: String): String? = memoryPick?.takeIf { it.token == token }?.turn?.name

    internal fun finishMemoryPick(token: String, name: String?) {
        val pick = memoryPick?.takeIf { it.token == token } ?: return
        fun resume(attempts: Int) {
            if (instance !== this || bubbleHidden || panelDismissed || memoryPick !== pick) return
            val turn = snapshotTurn(pick.turn.copy(cached = true))
            if (turn == null) {
                if (attempts > 0) handler.postDelayed({ resume(attempts - 1) }, 150)
                else {
                    memoryPick = null
                    dismissPanel()
                    toast("请回到刚才的聊天。")
                }
                return
            }
            memoryPick = null
            panelSource = turn.source
            panel?.visibility = View.VISIBLE
            when {
                name == null -> pick.back(turn)
                name == turn.name -> {
                    pick.back(turn)
                    toast("当前已经在用这份记忆")
                }
                name !in ReplyMemory.entries(this) -> {
                    pick.back(turn)
                    toast("这份记忆已删除，请重新选择")
                }
                else -> {
                    val app = turn.source?.app ?: return
                    history.chooseMemory(app, turn.title, name)
                    turn.frame.titleKey?.let { history.chooseMemory(app, it, name) }
                    callDeepSeek(withMemory(turn, name), pick.purpose)
                }
            }
        }
        handler.postDelayed({ resume(20) }, 150)
    }

    private fun snapshotTurn(turn: Turn): Turn? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != turn.source?.app) return null
        val current = chatWindow() ?: return turn
        if (current.group || current.title.isNotBlank() && turn.title.isNotBlank() && current.title != turn.title) return null
        // The OCR stays fixed. Only refresh the fill destination when the native title agrees.
        return if (current.inputTop != null && current.title.isNotBlank() && current.title == turn.title) {
            turn.copy(source = current)
        } else turn
    }

    private fun activeTurn(turn: Turn): Turn? {
        val source = turn.source ?: return turn.takeIf { instance === this && pastedPanel && !panelDismissed && !bubbleHidden }
        if (!turn.cached) return turn.takeIf { stillIn(source) }
        if (instance !== this || bubbleHidden || panelDismissed) return null
        return snapshotTurn(turn) ?: run {
            fail("请回到刚才的聊天。")
            null
        }
    }

    private fun callDeepSeek(turn: Turn, purpose: String = ChatAdvice.DEFAULT_PURPOSE) {
        if (activeTurn(turn) == null) return
        val key = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_DS, "").orEmpty()
        fun showError(current: Turn, message: String) {
            if (current.source == null) {
                showPastedInput(current.frame.screen, message, memoryId = current.name)
                return
            }
            fun render(restored: Turn) {
                val actions = if (restored.supportsMemory) {
                    listOf("聊天记忆" to { chooseMemory(restored, purpose, ::render) })
                } else emptyList()
                showPanel("${turnSummary(restored)}\n$message", actions)
            }
            render(current)
        }
        if (key.isBlank()) {
            showError(turn, "请在句伴保存 DeepSeek API Key。")
            return
        }
        val name = turn.name
        val recent = turn.frame.lines.takeLast(3).joinToString("\n") { it.rendered }
        val ignored = name?.let(history::ignoredLines).orEmpty()
        val memory = if (name == null) "" else {
            val imported = ReplyMemory.entries(this)[name]?.note.orEmpty()
            val observed = history.recent(name, 500).joinToString("\n") { it.rendered }
            val available = "$imported\n$observed".lineSequence()
                .filter { ChatHistory.normal(it.trim().removePrefix("我方：")) !in ignored }.joinToString("\n")
            ReplyMemory.excerpt(available, recent)
        }
        val style = name?.let { history.recent(it, 20, ownOnly = true)
            .filterNot { line -> ChatHistory.normal(line.text) in ignored }.takeLast(5).map { line -> line.text.take(180) } }.orEmpty()
        val pending = name?.let { history.followUps(it).take(4).map { item -> item.text } }.orEmpty()
        val input = ChatAdvice.replyInput(turn.frame, memory, style, purpose, pending)
        showPanel("${turnSummary(turn)}\n正在生成回复…", working = true)
        val revision = panelRevision
        Thread {
            val result = runCatching { ChatAdvice.request(key, ChatAdvice.replyInstructions(purpose), input, 1250) }
            handler.post {
                if (revision != panelRevision) return@post
                val current = activeTurn(turn)
                if (current == null) {
                    busy = false
                    return@post
                }
                panelSource = current.source
                result.onSuccess { showAdvice(current, purpose, it, memory) }
                    .onFailure { showError(current, "回复生成失败：${it.message.orEmpty()}") }
            }
        }.start()
    }

    private fun memoryStatus(turn: Turn): String {
        val label = turn.name?.let { ReplyMemory.entries(this)[it]?.label }
        return when {
            label != null -> "记忆：使用「$label」 · 新增 ${turn.fresh} 条"
            turn.supportsMemory -> "记忆：未匹配"
            else -> "记忆：仅用于私聊"
        }
    }

    private fun turnSummary(turn: Turn): String = buildString {
        val source = turn.source
        if (source == null) {
            append("粘贴的消息 · ${turn.frame.lines.size} 条")
            append("\n${turn.name?.let { memoryStatus(turn) } ?: "记忆：未保存"}")
            turn.frame.latest?.let { append("\n${it.rendered.take(80)}") }
            return@buildString
        }
        append(turn.label)
        append("\n${memoryStatus(turn)}")
        turn.frame.latest?.let { append("\n画面末尾：${it.rendered.take(80)}") }
    }

    private fun showAdvice(turn: Turn, purpose: String, result: JSONObject, memory: String) {
        val screen = turn.frame.screen
        val candidates = ChatAdvice.options(result, "candidates")
        val intent = ChatAdvice.text(result, "intent", 130)
        val reason = ChatAdvice.text(result, "reason", 180)
        val hint = ChatAdvice.text(result, "hint", 180)
        val hintQuote = ChatAdvice.quote(result, "hint_quote", screen)
        val followUp = ChatAdvice.text(result, "follow_up", 150)
        val followQuote = ChatAdvice.quote(result, "follow_quote", screen)
        val recall = ChatAdvice.text(result, "recall", 180)
        val recallQuote = ChatAdvice.quote(result, "recall_quote", memory)
        val unanswered = ChatAdvice.text(result, "unanswered", 160)
        val coach = ChatAdvice.text(result, "coach", 450)
        val summary = buildString {
            append(turnSummary(turn))
            if (intent.isNotBlank()) append("\n表面意思：$intent")
            if (reason.isNotBlank()) append("\n理由：$reason")
            val risk = result.optInt("risk", 0)
            if (risk in 1..9) append("\n风险：$risk/9")
            if (result.has("reply_now") && !result.optBoolean("reply_now")) append("\n建议：可以先缓一缓")
            if (unanswered.isNotBlank()) append("\n可能还没回：$unanswered")
            if (recall.isNotBlank() && recallQuote.isNotBlank()) append("\n回忆提示：$recall")
            if (hint.isNotBlank() && hintQuote.isNotBlank()) append("\n可能有暗示 · 点下方查看依据")
            if (purpose != ChatAdvice.DEFAULT_PURPOSE) append("\n回复目的：$purpose")
            if (candidates == null) append("\n三档回复返回不完整，请重试。")
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (turn.source != null) actions.add("重新读取聊天画面" to { onBubbleTap(offerRewrite = false) })
        fun restore(restored: Turn) = showAdvice(restored, purpose, result, memory)
        fun back() = restore(turn)
        fun use(text: String) {
            val active = activeTurn(turn) ?: return
            val source = active.source
            if (source != null && (!turn.cached || source.title.isNotBlank() && source.matches(chatWindow()))) {
                onPick(text, source)
            } else {
                copyToClipboard(text)
                if (source == null) {
                    dismissPanel()
                    toast("已复制回复，请回到聊天粘贴")
                } else {
                    hidePanel()
                    toast(getString(R.string.chat_reply_copied))
                }
            }
        }
        fun detail(text: String, buttons: List<Pair<String, () -> Unit>> = emptyList()) {
            showPanel(text, buttons + ("返回回复" to { back() }))
        }
        val replies = candidates.orEmpty().mapIndexed { index, candidate ->
            FloatingPanel.Reply(TONE_LABELS[index], candidate, onEdit = {
                editReply(candidate, turn.frame.latest?.text.orEmpty(), ::use, { activeTurn(turn) != null }, ::back)
            }) { use(candidate) }
        }
        actions.add("可能的暗示" to {
            if (hint.isNotBlank() && hintQuote.isNotBlank()) {
                val confidence = result.optString("hint_confidence").takeIf { it in listOf("低", "中", "高") } ?: "低"
                val alternative = ChatAdvice.text(result, "hint_alternative", 180)
                val clarify = ChatAdvice.text(result, "clarify", 180)
                val text = buildString {
                    append("可能的暗示（把握：$confidence）\n$hint\n\n原话：「$hintQuote」")
                    if (alternative.isNotBlank()) append("\n另一种解释：$alternative")
                    if (clarify.isNotBlank()) append("\n可以问：$clarify")
                }
                val buttons = if (clarify.isBlank()) emptyList() else listOf(
                    "使用求证问法" to { use(clarify) }
                )
                detail(text, buttons)
            } else {
                detail("可能的暗示\n\n这段对话里没有足够的原话支持进一步推测。")
            }
        })
        if (coach.isNotBlank()) actions.add("教我怎么说话" to { detail("教我怎么说话\n\n$coach") })
        actions.add("按目的重新生成" to {
            activeTurn(turn)?.let { showPurposes(it, ::back) }
        })
        if (memory.isNotBlank()) actions.add("查看这次用的旧聊天原话" to {
            val cited = if (recallQuote.isBlank()) "" else "引用：「$recallQuote」\n\n"
            val sourceLine = recallQuote.takeIf(String::isNotBlank)?.let { quote ->
                memory.lineSequence().firstOrNull { it.contains(quote) }
            }
            val buttons = if (sourceLine == null || turn.name == null) emptyList() else listOf(
                "忽略这条引用，以后不再用" to {
                    if (activeTurn(turn) != null) {
                        history.ignoreLine(turn.name, sourceLine)
                        callDeepSeek(turn, purpose)
                    }
                }
            )
            val label = ReplyMemory.entries(this)[turn.name]?.label ?: "聊天记忆"
            detail("$label · 旧聊天原话\n\n$cited$memory", buttons)
        })
        if (turn.supportsMemory && followUp.isNotBlank() && followQuote.isNotBlank()) {
            actions.add("待跟进建议：$followUp" to {
                detail("待跟进：$followUp\n原话：「$followQuote」", listOf(
                    (if (turn.name == null) "先选择要归档的会话" else "保存为待跟进") to {
                        if (activeTurn(turn) != null) {
                            if (turn.name == null) chooseMemory(turn, purpose, ::restore)
                            else {
                                history.addFollowUp(turn.name, followUp, followQuote)
                                toast("已存到本机待跟进")
                                back()
                            }
                        }
                    }
                ))
            })
        }
        if (turn.name != null) actions.add("查看本会话待跟进" to { showFollowUps(turn, ::back) })
        if (turn.supportsMemory) actions.add("聊天记忆" to { chooseMemory(turn, purpose, ::restore) })
        if (turn.source == null) actions.add("修改粘贴内容" to { showPastedInput(turn.frame.screen, memoryId = turn.name) })
        showPanel(summary, actions, replies)
    }

    private fun showPurposes(turn: Turn, back: () -> Unit) {
        fun generate(purpose: String) {
            if (turn.cached || turn.source == null) callDeepSeek(turn, purpose)
            else onBubbleTap(offerRewrite = false, regeneration = Regeneration(turn, purpose))
        }
        val presets = ChatAdvice.purposes.keys.map { goal -> goal to { generate(goal) } }
        showPanel("这次想怎么回", listOf("自己写目的" to {
            showPanel(
                "自己写目的",
                listOf("返回选目的" to { showPurposes(turn, back) }),
                input = FloatingPanel.TextInput("比如想婉拒，但别把话说死", "按这个目的生成", onSubmit = ::generate),
            )
        }) + presets + ("返回回复" to back))
    }

    private fun showFollowUps(turn: Turn, back: () -> Unit) {
        val name = turn.name ?: return
        if (activeTurn(turn) == null) return
        val pending = history.followUps(name)
        val actions = pending.map { task ->
            task.text to {
                showPanel("${task.text}\n原话：「${task.quote}」", listOf(
                    "标为已完成" to {
                        if (activeTurn(turn) != null) {
                            history.finishFollowUp(name, task.id)
                            showFollowUps(turn, back)
                        }
                    },
                    "返回待跟进" to { showFollowUps(turn, back) }
                ))
            }
        } + ("返回回复" to back)
        val label = ReplyMemory.entries(this)[name]?.label ?: "聊天记忆"
        showPanel(if (pending.isEmpty()) "$label · 暂无待跟进" else "$label · 待跟进", actions)
    }

    private fun fail(msg: String) {
        busy = false
        if (instance === this) showPanel(msg)
    }

    // ---------- 悬浮面板 ----------

    private fun showCandidates(summary: String, candidates: List<String>, labels: Array<String>, source: ChatWindow) {
        val replies = candidates.mapIndexed { i, candidate ->
            fun use(text: String) = onPick(text, source)
            FloatingPanel.Reply(labels[i], candidate, onEdit = {
                editReply(candidate, "", ::use, { stillIn(source) }) { showCandidates(summary, candidates, labels, source) }
            }) { use(candidate) }
        }
        showPanel(summary, replies = replies)
    }

    private fun editReply(original: String, target: String, use: (String) -> Unit, isActive: () -> Boolean, back: () -> Unit) {
        fun edit(candidate: String, request: String = "", error: String = "") {
            if (!isActive()) return
            val summary = if (error.isBlank()) "怎么改这条\n$candidate" else "怎么改这条\n$candidate\n$error"
            val input = FloatingPanel.TextInput("写下怎么改，比如再短一点，保留问时间", "按要求改写", request) { instruction ->
                showPanel("正在改写这条…\n$candidate", listOf("返回候选" to back), working = true)
                val revision = panelRevision
                // Give the non-focusable panel time to return focus to the chat after typing.
                handler.postDelayed({
                    if (revision != panelRevision || !isActive()) return@postDelayed
                    val key = prefs.getString(KEY_DS, "").orEmpty()
                    if (key.isBlank()) {
                        edit(candidate, instruction, "请先在句伴保存 DeepSeek API Key。")
                        return@postDelayed
                    }
                    Thread {
                        val result = runCatching {
                            val response = ChatAdvice.request(key, ChatAdvice.REVISE_INSTRUCTIONS,
                                ChatAdvice.reviseInput(candidate, instruction, target), 350)
                            val revised = ChatAdvice.text(response, "revised", 1000)
                            check(revised.isNotBlank()) { "没有返回改写结果。" }
                            revised
                        }
                        handler.post {
                            if (revision != panelRevision || !isActive()) return@post
                            result.onSuccess { revised ->
                                showPanel("对比这一条", listOf("继续改这条" to { edit(revised) }, "返回候选" to back), listOf(
                                    FloatingPanel.Reply("改后", revised) { use(revised) },
                                    FloatingPanel.Reply("原版", original) { use(original) },
                                ))
                            }.onFailure { edit(candidate, instruction, "改写失败，可以按原要求重试。") }
                        }
                    }.start()
                }, 180)
            }
            showPanel(summary, listOf("返回候选" to back), input = input)
        }
        edit(original)
    }

    private fun showPanel(
        summary: String,
        actions: List<Pair<String, () -> Unit>> = emptyList(),
        replies: List<FloatingPanel.Reply> = emptyList(),
        working: Boolean = false,
        input: FloatingPanel.TextInput? = null,
    ) {
        if (instance !== this || bubbleHidden || panelDismissed) {
            busy = false
            return
        }
        panelRevision++
        busy = working
        val position = if (input == null) panelPosition else null
        val current = panel
        if (current != null) {
            current.update(summary, replies, actions, input, position)
            return
        }
        val w = wm ?: getSystemService(WindowManager::class.java).also { wm = it }
        val savedWidth = prefs.getInt(KEY_PANEL_WIDTH, 0)
        val savedHeight = prefs.getInt(KEY_PANEL_HEIGHT, 0)
        val size = if (savedWidth > 0 && savedHeight > 0) Point(savedWidth, savedHeight) else null
        panel = FloatingPanel(this, w, summary, replies, actions, ::dismissPanel, input, ::minimizePanel,
            initialSize = size, onResize = {
                prefs.edit().putInt(KEY_PANEL_WIDTH, it.x).putInt(KEY_PANEL_HEIGHT, it.y).apply()
            }) {
            panelPosition = it
        }.also { it.show(position) }
    }

    private fun dismissPanel() {
        panelRevision++
        busy = false
        panelDismissed = true
        pastedPanel = false
        panelMinimized = false
        panelSource = null
        hidePanel()
        showBubble()
    }

    private fun minimizePanel() {
        panel?.hideKeyboard()
        panel?.visibility = View.INVISIBLE
        panelMinimized = true
    }

    private fun hidePanel() {
        panel?.let { runCatching { wm?.removeView(it) } }
        panel = null
    }

    private fun onPick(text: String, source: ChatWindow) {
        if (!stillIn(source)) return
        busy = false
        hidePanel()
        if (source.inputTop != null && fillInput(text)) {
            toast("已填入输入框，检查后发送")
            return
        }
        copyToClipboard(text)
        toast(getString(R.string.chat_reply_copied))
    }

    /** 只写不读：找焦点输入框执行 ACTION_SET_TEXT，不读任何节点文本 */
    private fun fillInput(text: String): Boolean {
        return try {
            val target = findInput() ?: return false
            val args = Bundle()
            args.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
            )
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (t: Throwable) {
            false
        }
    }

    private fun findInput(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let {
            if (it.isEditable) return it.takeUnless { node -> node.isPassword }
        }
        val rect = Rect().also(root::getBoundsInScreen)
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        for (count in 0 until 360) {
            val node = queue.removeFirstOrNull() ?: break
            if (node.isEditable && node.isVisibleToUser) {
                val bounds = Rect().also(node::getBoundsInScreen)
                if (bounds.top >= rect.top + rect.height() * 0.40) {
                    if (node.isPassword) return null
                    candidates.add(node)
                }
            }
            for (index in 0 until minOf(node.childCount, 60)) node.getChild(index)?.let(queue::add)
        }
        return candidates.singleOrNull()
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("", text))
    }

    private fun toast(msg: String) {
        handler.post {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    // ---------- 改写输入框草稿 ----------

    private fun focusedDraft(): String {
        val target = try {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (t: Throwable) {
            null
        }
        return target?.takeIf { it.isEditable && !it.isPassword && !it.isShowingHintText }
            ?.text?.toString()?.trim().orEmpty()
    }

    private fun onRewriteTap(source: ChatWindow) {
        if (busy) return
        val src = focusedDraft()
        if (src.isEmpty()) {
            toast("请先把光标放进有草稿的输入框")
            return
        }
        busy = true
        val key = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_DS, "") ?: ""
        if (key.isBlank()) {
            busy = false
            showPanel("打开句伴，保存 DeepSeek API Key 后再试。")
            return
        }
        showPanel("正在改写草稿…", working = true)
        Thread {
            try {
                val result = ChatAdvice.request(key, ChatAdvice.REWRITE_INSTRUCTIONS, src, 350)
                val versions = ChatAdvice.options(result, "versions")
                handler.post {
                    if (!stillIn(source)) return@post
                    if (versions == null) fail("模型没有返回完整的三档改写，请重试")
                    else showCandidates("原句：$src", versions, REWRITE_LABELS, source)
                }

            } catch (t: Throwable) {
                handler.post { fail("改写失败：" + (t.message ?: t.javaClass.simpleName)) }
            }
        }.start()
    }

    private fun errText(code: Int): String = when (code) {
        1 -> "内部错误"
        2 -> "没有无障碍访问权限"
        3 -> "距上次截图太近（333ms 限速）"
        4 -> "displayId 无效"
        5 -> "窗口 id 无效"
        else -> "未知错误"
    }

    companion object {
        internal fun isBlackCapture(bitmap: Bitmap): Boolean {
            val row = IntArray(bitmap.width)
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                if (row.any { (it and 0x00FFFFFF) != 0 }) return false
            }
            return true
        }

        @Volatile
        var instance: ShotService? = null
            private set
        const val PREFS = "probe"
        const val KEY_DS = "ds_key"
        const val KEY_BUBBLE_HIDDEN = "bubble_hidden"
        private const val PASTED_MESSAGE_LIMIT = 5000
        private const val KEY_BUBBLE_X = "bubble_x"
        private const val KEY_BUBBLE_Y = "bubble_y"
        private const val KEY_PANEL_WIDTH = "panel_width"
        private const val KEY_PANEL_HEIGHT = "panel_height"
        val TONE_LABELS = arrayOf("正经", "俏皮", "简短")
        val REWRITE_LABELS = arrayOf("委婉", "简短", "俏皮")
    }
}
