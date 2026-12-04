package com.jev.probe

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.hypot
import kotlin.math.roundToInt

internal class FloatingPanel(
    context: Context,
    private val windows: WindowManager,
    summary: String,
    replies: List<Reply>,
    actions: List<Pair<String, () -> Unit>>,
    private val onClose: () -> Unit,
    input: TextInput? = null,
    private val onMinimize: () -> Unit = {},
    initialSize: Point? = null,
    private val onResize: (Point) -> Unit = {},
    private val onMove: (Point) -> Unit,
) : LinearLayout(context) {
    data class Reply(val tone: String, val body: String, val onEdit: (() -> Unit)? = null, val onPick: () -> Unit)
    data class TextInput(
        val hint: String,
        val submit: String,
        val initial: String = "",
        val limit: Int = ChatAdvice.CUSTOM_PURPOSE_LIMIT,
        val emptyError: String = "请先填写要求",
        val appendClipboard: Boolean = false,
        val topAction: Pair<String, () -> Unit>? = null,
        val extraTopAction: Pair<String, () -> Unit>? = null,
        val textActions: List<Pair<String, (String) -> Unit>> = emptyList(),
        val onSubmit: (String) -> Unit,
    )

    private var editingPurpose = false
    private var preferredPosition: Point? = null
    private var preferredSize = initialSize?.let(::Point)
    private val body = LinearLayout(context)
    private val reflow = Runnable { updatePlacement() }

    private val window = WindowManager.LayoutParams(
        LayoutParams.WRAP_CONTENT,
        LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        setTitle("句伴回复小窗")
    }

    init {
        orientation = VERTICAL
        background = rounded(0xFF20192A.toInt(), 24, 0xFF5B4B6D.toInt())
        clipToOutline = true
        elevation = dp(10).toFloat()
        setOnApplyWindowInsetsListener { _, insets ->
            schedulePlacement()
            insets
        }

        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF30233D.toInt())
            setPadding(dp(15), 0, dp(4), 0)
        }
        val grip = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_companion_bunny)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LayoutParams(dp(23), dp(25)))
                addView(label("句伴", 15, 0xFFF5EEFF.toInt(), true).apply { setPadding(dp(7), 0, 0, 0) })
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(View(context).apply { background = rounded(0xFFB5A3D6.toInt(), 4) }, LayoutParams(dp(34), dp(4)))
            addView(View(context), LayoutParams(0, 1, 1f))
            contentDescription = "拖动句伴小窗"
        }
        header.addView(grip, LayoutParams(0, dp(50), 1f))
        header.addView(label("收起", 13, 0xFFE9DFFC.toInt()).apply {
            gravity = Gravity.CENTER
            contentDescription = "收起小窗"
            background = ripple(0x00262033, 14)
            setOnClickListener { onMinimize() }
        }, LayoutParams(dp(48), dp(48)))
        header.addView(label("×", 25, 0xFFE9DFFC.toInt()).apply {
            gravity = Gravity.CENTER
            contentDescription = "关闭小窗"
            background = ripple(0x00262033, 14)
            setOnClickListener { onClose() }
        }, LayoutParams(dp(48), dp(48)))
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, dp(50)))
        attachDrag(grip)
        val edge = FrameLayout(context).apply {
            contentDescription = "拖动右侧调整小窗大小"
            addView(View(context).apply { background = rounded(0xFFB5A3D6.toInt(), 4) },
                FrameLayout.LayoutParams(dp(4), dp(36), Gravity.CENTER))
        }
        attachResize(edge)
        body.addView(edge, LayoutParams(dp(28), LayoutParams.MATCH_PARENT))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 1f))
        render(summary, replies, actions, input)
    }

    fun hideKeyboard() {
        if (editingPurpose) context.getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(windowToken, 0)
    }

    fun update(
        summary: String,
        replies: List<Reply>,
        actions: List<Pair<String, () -> Unit>>,
        input: TextInput?,
        position: Point?,
    ) {
        val previous = WindowManager.LayoutParams().apply { copyFrom(window) }
        preferredPosition = position?.let(::Point)
        render(summary, replies, actions, input)
        place()
        if (previous.copyFrom(window) != 0) windows.updateViewLayout(this, window)
    }

    private fun render(
        summary: String,
        replies: List<Reply>,
        actions: List<Pair<String, () -> Unit>>,
        input: TextInput?,
    ) {
        editingPurpose = input != null
        val notFocusable = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        window.flags = if (editingPurpose) window.flags and notFocusable.inv() else window.flags or notFocusable
        window.setFitInsetsTypes(if (editingPurpose) WindowInsets.Type.ime() else 0)
        window.softInputMode = if (editingPurpose) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            else WindowManager.LayoutParams.SOFT_INPUT_ADJUST_UNSPECIFIED
        if (body.childCount > 1) body.removeViewAt(0)

        val contents = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(14))
        }
        val intro = LinearLayout(context).apply {
            orientation = VERTICAL
            background = rounded(0xFF242030.toInt(), 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        intro.addView(label(summary.substringBefore('\n'), 14, 0xFFF3E9FF.toInt(), true))
        val details = summary.substringAfter('\n', "")
        if (details.isNotBlank()) intro.addView(label(details, 13, 0xFFD2C7E0.toInt()).apply {
            setPadding(0, dp(4), 0, 0)
        })
        contents.addView(intro, row(0))
        input?.topAction?.let { (title, action) ->
            contents.addView(actionButton(title, false, action), row(7))
        }
        input?.extraTopAction?.let { (title, action) ->
            contents.addView(actionButton(title, false, action), row(7))
        }

        val purposeField = input?.let {
            EditText(context).apply {
                hint = input.hint
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                filters = arrayOf(InputFilter.LengthFilter(input.limit))
                minLines = 2
                maxLines = 3
                gravity = Gravity.TOP or Gravity.START
                textSize = 16f
                setTextColor(0xFFF8F3FF.toInt())
                setHintTextColor(0xFFB5A3D6.toInt())
                background = rounded(0xFF2B2136.toInt(), 13, 0xFF8B6FA8.toInt())
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setText(input.initial)
                contents.addView(this, row(9))
            }
        }

        if (replies.isNotEmpty()) {
            contents.addView(label("点选一条回复", 12, 0xFFC8B6EC.toInt(), true).apply {
                setPadding(dp(3), dp(3), 0, 0)
            }, row(9))
        }
        val compactReplies = replies.size == 3
        for (reply in replies) contents.addView(LinearLayout(context).apply {
            orientation = VERTICAL
            background = ripple(0xFF302642.toInt(), 14, 0xFF564670.toInt())
            if (compactReplies) setPadding(dp(10), dp(4), dp(10), dp(6))
            else setPadding(dp(12), dp(9), dp(12), dp(10))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label(reply.tone, 11, 0xFFD5BEFF.toInt(), true), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                reply.onEdit?.let { edit ->
                    addView(label("改这条", 12, 0xFFE9DFFC.toInt(), true).apply {
                        gravity = Gravity.CENTER
                        contentDescription = "修改${reply.tone}回复"
                        minHeight = dp(42)
                        setPadding(dp(10), 0, dp(10), 0)
                        background = ripple(0xFF3C304E.toInt(), 10)
                        setOnClickListener { edit() }
                        isFocusable = true
                    })
                }
            })
            addView(label(reply.body, 14, 0xFFF8F3FF.toInt()).apply {
                if (!compactReplies) setPadding(0, dp(2), 0, 0)
            })
            contentDescription = "${reply.tone}，${reply.body}"
            setOnClickListener { reply.onPick() }
            isFocusable = true
        }, row(if (compactReplies) 4 else 7))

        val visibleActions = if (purposeField == null) actions else {
            val append = if (input.appendClipboard) listOf("追加剪贴板" to {
                appendClipboard(purposeField, input.limit)
            }) else emptyList()
            val textActions = input.textActions.map { (title, callback) ->
                title to { callback(purposeField.text.toString()) }
            }
            listOf(input.submit to {
                val value = purposeField.text.toString().trim()
                if (value.isEmpty()) {
                    purposeField.error = input.emptyError
                } else {
                    purposeField.windowToken?.let { token ->
                        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(token, 0)
                    }
                    input.onSubmit(value)
                }
            }) + append + textActions + actions
        }
        visibleActions.forEachIndexed { index, (title, action) ->
            val primary = editingPurpose && index == 0
            contents.addView(actionButton(title, primary, action), row(7))
        }

        body.addView(ScrollView(context).apply {
            isFillViewport = false
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(contents)
        }, 0, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun actionButton(title: String, primary: Boolean, action: () -> Unit): TextView {
        val tint = if (primary) 0xFF322042.toInt() else 0xFFF0E5FA.toInt()
        return label(title, 14, tint, true).apply {
            minHeight = dp(46)
            gravity = if (primary) Gravity.CENTER else Gravity.CENTER_VERTICAL
            background = ripple(if (primary) 0xFFD9BFF8.toInt() else 0xFF34283F.toInt(), 13)
            setPadding(dp(13), dp(8), dp(13), dp(8))
            setOnClickListener { action() }
            isFocusable = true
        }
    }

    private fun appendClipboard(editor: EditText, limit: Int) {
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        val addition = clipboard.primaryClip?.let { clip ->
            (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).text?.toString()?.trim() }
                .filter(String::isNotBlank).joinToString("\n")
        }.orEmpty()
        val existing = editor.text.toString().trimEnd()
        val combined = if (existing.isBlank()) addition else "$existing\n$addition"
        when {
            addition.isBlank() -> editor.error = "剪贴板里没有可追加的文字"
            combined.length > limit -> editor.error = "超过 $limit 字，先删减一些再追加"
            else -> {
                editor.setText(combined)
                editor.setSelection(editor.length())
            }
        }
    }

    fun show(previous: Point?) {
        preferredPosition = previous?.let(::Point)
        place()
        windows.addView(this, window)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        schedulePlacement()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(reflow)
        super.onDetachedFromWindow()
    }

    private fun schedulePlacement() {
        removeCallbacks(reflow)
        post(reflow)
    }

    private fun updatePlacement() {
        if (!isAttachedToWindow) return
        val previous = Rect(window.x, window.y, window.x + window.width, window.y + window.height)
        place()
        if (window.x != previous.left || window.y != previous.top ||
            window.width != previous.width() || window.height != previous.height()) {
            windows.updateViewLayout(this, window)
        }
    }

    private fun area(): Rect {
        val metrics = windows.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        val keyboard = metrics.windowInsets.getInsets(WindowInsets.Type.ime())
        val padding = dp(12)
        val top = maxOf(insets.top, keyboard.top) + padding
        var bottom = metrics.bounds.height() - maxOf(insets.bottom, keyboard.bottom)
        if (editingPurpose && isAttachedToWindow) {
            val visibleFrame = Rect()
            getWindowVisibleDisplayFrame(visibleFrame)
            val visibleBottom = visibleFrame.bottom - metrics.bounds.top
            if (visibleBottom > top) bottom = minOf(bottom, visibleBottom)
        }
        return Rect(maxOf(insets.left, keyboard.left) + padding, top,
            metrics.bounds.width() - maxOf(insets.right, keyboard.right) - padding,
            (bottom - padding).coerceAtLeast(top + 1))
    }

    private fun place() {
        val area = area()
        val maxWidth = area.width().coerceAtLeast(1)
        val maxHeight = area.height().coerceAtLeast(1)
        val size = preferredSize
        window.width = size?.x?.coerceIn(minOf(dp(245), maxWidth), maxWidth)
            ?: minOf(dp(336), (maxWidth * 0.92f).roundToInt()).coerceAtLeast(1)
        val heightLimit = size?.y?.coerceIn(minOf(dp(150), maxHeight), maxHeight)
            ?: if (editingPurpose) maxHeight else (maxHeight * 0.64f).roundToInt()
        measure(MeasureSpec.makeMeasureSpec(window.width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(heightLimit.coerceAtLeast(1), if (size == null) MeasureSpec.AT_MOST else MeasureSpec.EXACTLY))
        window.height = measuredHeight
        val lowerRight = Point(area.right - window.width, area.bottom - window.height)
        window.x = (preferredPosition?.x ?: (area.left + lowerRight.x) / 2)
            .coerceIn(area.left, maxOf(area.left, lowerRight.x))
        window.y = (preferredPosition?.y ?: area.top).coerceIn(area.top, maxOf(area.top, lowerRight.y))
    }

    private fun attachResize(edge: View) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        val startSize = Point()
        var resizing = false
        edge.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startSize.set(window.width, window.height)
                    resizing = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!resizing && hypot(dx, dy) <= slop) return@setOnTouchListener true
                    if (!resizing) preferredPosition = Point(window.x, window.y)
                    resizing = true
                    preferredSize = Point(startSize.x + dx.roundToInt(), startSize.y + dy.roundToInt())
                    place()
                    windows.updateViewLayout(this, window)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (resizing) {
                        preferredSize = Point(window.width, window.height)
                        onResize(Point(window.width, window.height))
                        if (!editingPurpose) onMove(Point(window.x, window.y))
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun attachDrag(grip: View) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val origin = Point()
        var bounds = Rect()
        var downX = 0f
        var downY = 0f
        var dragging = false
        grip.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    origin.set(window.x, window.y)
                    bounds = area()
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) dragging = true
                    if (dragging) {
                        val x = (origin.x + dx.roundToInt()).coerceIn(bounds.left, maxOf(bounds.left, bounds.right - width))
                        val y = (origin.y + dy.roundToInt()).coerceIn(bounds.top, maxOf(bounds.top, bounds.bottom - height))
                        if (x != window.x || y != window.y) {
                            window.x = x
                            window.y = y
                            windows.updateViewLayout(this, window)
                            preferredPosition = Point(x, y)
                            if (!editingPurpose) onMove(Point(x, y))
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun row(top: Int) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(top)
    }

    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun rounded(fill: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (border != null) setStroke(dp(1), border)
    }

    private fun ripple(fill: Int, radius: Int, border: Int? = null) = RippleDrawable(
        ColorStateList.valueOf(0x30D7C8FC), rounded(fill, radius, border), rounded(-1, radius)
    )
}
