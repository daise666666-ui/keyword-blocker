package com.example.keywordblocker.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 遮罩层。
 *
 * 关键点：
 *  - 用 TYPE_ACCESSIBILITY_OVERLAY，不需要 SYSTEM_ALERT_WINDOW（悬浮窗）权限。
 *  - 整个屏幕只挂一个全屏透明的 View，所有卡片矩形在它的 onDraw 里画，
 *    避免 N 个 Window 带来的闪烁和开销。
 *  - FLAG_NOT_TOUCHABLE：点击穿透，遮罩本身不吃触摸。
 */
class OverlayLayer(private val context: Context) {

    data class Box(val rect: Rect, val label: String)

    private val wm: WindowManager = context.getSystemService(WindowManager::class.java)
    private var view: BoxView? = null
    private var attached = false

    fun render(boxes: List<Box>) {
        if (boxes.isEmpty()) {
            clear()
            return
        }
        ensureAttached()
        view?.update(boxes)
    }

    fun clear() {
        view?.update(emptyList())
    }

    fun detach() {
        val v = view ?: return
        runCatching { wm.removeView(v) }
        view = null
        attached = false
    }

    private fun ensureAttached() {
        if (attached) return
        val v = BoxView(context)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 显式铺满整个物理屏幕，避免被状态栏/导航栏裁掉
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                width = bounds.width()
                height = bounds.height()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        runCatching { wm.addView(v, lp) }
        view = v
        attached = true
    }

    private class BoxView(context: Context) : View(context) {

        private val density = resources.displayMetrics.density
        private val scaled = resources.displayMetrics.scaledDensity

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF1F1F1.toInt()
        }
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            color = 0x22000000
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF8A8A8A.toInt()
            textSize = 13f * scaled
            textAlign = Paint.Align.CENTER
        }

        private val tmp = RectF()
        private val location = IntArray(2)
        private var boxes: List<Box> = emptyList()

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
            isClickable = false
        }

        fun update(newBoxes: List<Box>) {
            boxes = newBoxes
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            // 真实屏幕坐标 → 本窗口局部坐标。窗口不一定从 (0,0) 开始
            // （挖孔屏 / 状态栏 / 导航栏内缩），不做补偿就会整体偏移。
            getLocationOnScreen(location)
            val ox = location[0].toFloat()
            val oy = location[1].toFloat()

            val radius = 10f * density
            for (box in boxes) {
                val r = box.rect
                // 防御：异常矩形不画
                if (r.right <= r.left || r.bottom <= r.top) continue
                tmp.set(r.left - ox, r.top - oy, r.right - ox, r.bottom - oy)
                canvas.drawRoundRect(tmp, radius, radius, fill)
                canvas.drawRoundRect(tmp, radius, radius, border)

                if (r.height() >= 90 * density) {
                    val text = if (box.label.isEmpty()) "已屏蔽" else "已屏蔽 · ${box.label}"
                    canvas.drawText(
                        text,
                        tmp.centerX(),
                        tmp.centerY() + labelPaint.textSize / 3f,
                        labelPaint
                    )
                }
            }
        }
    }
}
