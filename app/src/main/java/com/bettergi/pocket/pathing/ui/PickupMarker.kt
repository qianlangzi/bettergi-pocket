package com.bettergi.pocket.pathing.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.Toast
import com.bettergi.pocket.R
import com.bettergi.pocket.pathing.ControlPoint
import com.bettergi.pocket.pathing.settings.PathingSettingsRepository
import com.bettergi.pocket.ui.OverlayUi

/** 只接收选点，不向游戏注入试点。共享画面与标记层必须完全重合。 */
internal class PickupMarker(
    context: Context,
    private val size: Pair<Int, Int>,
    private val settings: PathingSettingsRepository,
    private val captureSize: () -> Pair<Int, Int>?,
    private val close: () -> Unit,
) : FrameLayout(context) {
    private var point = settings.pickupAt(size.first, size.second)
    private val radius = resources.displayMetrics.density * 12
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val label = OverlayUi.text(context, "", 12f)
    private val save = OverlayUi.button(context, "保存", true) {
        if (aligned() && point != null) settings.setPickup(size.first, size.second, point)
        else Toast.makeText(context, "共享与屏幕尺寸不一致，未保存", Toast.LENGTH_SHORT).show()
        close()
    }

    init {
        setBackgroundColor(0x33000000)
        val bar = OverlayUi.row(context).apply {
            setBackgroundResource(R.drawable.bg_pocket_window)
            addView(label)
            addView(save)
            addView(OverlayUi.button(context, "恢复默认") {
                settings.setPickup(size.first, size.second, null)
                close()
            })
            addView(OverlayUi.button(context, "取消", click = close))
        }
        addView(bar, LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = radius.toInt()
        })
        refresh()
    }

    private fun aligned(): Boolean {
        val origin = IntArray(2)
        getLocationOnScreen(origin)
        return origin[0] == 0 && origin[1] == 0 && width == size.first && height == size.second && captureSize() == size
    }

    private fun refresh() {
        label.text = point?.let { "拾取点 (${it.x}, ${it.y})" } ?: "点选物品条下方拾取区"
        save.isEnabled = point != null
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            if (!aligned()) {
                Toast.makeText(context, "请使用全屏横屏共享，尺寸不一致无法标定", Toast.LENGTH_SHORT).show()
            } else if (event.x >= 0 && event.y >= 0 && event.x < width && event.y < height) {
                point = ControlPoint(event.x.toInt(), event.y.toInt())
                refresh()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = point ?: return
        val x = p.x.toFloat()
        val y = p.y.toFloat()
        for (color in intArrayOf(Color.BLACK, Color.YELLOW)) {
            paint.color = color
            paint.strokeWidth = radius / if (color == Color.BLACK) 3f else 6f
            canvas.drawCircle(x, y, radius, paint)
            canvas.drawLine(x - radius, y, x + radius, y, paint)
            canvas.drawLine(x, y - radius, x, y + radius, paint)
        }
    }
}
