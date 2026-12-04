package com.jev.probe

import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ImageView
import kotlin.math.hypot
import kotlin.math.roundToInt

internal class FloatingBubble(
    context: Context,
    private val windows: WindowManager,
    onTap: () -> Unit,
    onHide: () -> Unit,
    private val onMove: (Point) -> Unit,
) : ImageView(context) {
    private val window = WindowManager.LayoutParams(
        dp(60), dp(60), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        setFitInsetsTypes(0)
    }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val origin = Point()
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var canceled = false
    private val hideAfterHold = Runnable {
        if (isAttachedToWindow && isPressed && !dragging && !canceled) onHide()
    }

    init {
        background = InsetDrawable(context.getDrawable(R.drawable.ic_companion_bunny), -dp(12))
        contentDescription = context.getString(R.string.bubble_description)
        setOnClickListener { onTap() }
        setOnLongClickListener {
            if (isPressed) postDelayed(hideAfterHold, 1_000L)
            else onHide()
            true
        }
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    origin.set(window.x, window.y)
                    dragging = false
                    canceled = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!canceled && !dragging && hypot(dx, dy) > slop) {
                        dragging = true
                        cancelPress()
                    }
                    if (dragging && !canceled &&
                        place(origin.x + dx.roundToInt(), origin.y + dy.roundToInt())) {
                        windows.updateViewLayout(this, window)
                    }
                    dragging || canceled
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    canceled = true
                    cancelPress()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(hideAfterHold)
                    if (dragging) onMove(Point(window.x, window.y))
                    dragging || canceled
                }
                else -> dragging || canceled
            }
        }
    }

    fun show(previous: Point?) {
        place(previous?.x, previous?.y)
        windows.addView(this, window)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        post {
            if (!isAttachedToWindow) return@post
            window.width = dp(60)
            window.height = dp(60)
            background = InsetDrawable(context.getDrawable(R.drawable.ic_companion_bunny), -dp(12))
            place(window.x, window.y)
            windows.updateViewLayout(this, window)
        }
    }

    override fun onDetachedFromWindow() {
        cancelPress()
        super.onDetachedFromWindow()
    }

    private fun cancelPress() {
        cancelLongPress()
        removeCallbacks(hideAfterHold)
        isPressed = false
    }

    private fun place(x: Int?, y: Int?): Boolean {
        val metrics = windows.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        val maxX = maxOf(insets.left, metrics.bounds.width() - insets.right - window.width)
        val maxY = maxOf(insets.top, metrics.bounds.height() - insets.bottom - window.height)
        val nextX = (x ?: (insets.left + dp(8))).coerceIn(insets.left, maxX)
        val nextY = (y ?: (insets.top + dp(120))).coerceIn(insets.top, maxY)
        val moved = window.x != nextX || window.y != nextY
        window.x = nextX
        window.y = nextY
        return moved
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
