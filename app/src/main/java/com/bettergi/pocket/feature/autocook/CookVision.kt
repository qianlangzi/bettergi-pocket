package com.bettergi.pocket.feature.autocook

import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class CookTarget(val left: Int, val right: Int, val y: Int, val buttonX: Int, val buttonY: Int) {
    val center get() = (left + right) / 2
    fun sameZone(other: CookTarget) = abs(left - other.left) <= 3 && abs(right - other.right) <= 3 &&
        abs(y - other.y) <= 3 && abs(buttonX - other.buttonX) <= 4 && abs(buttonY - other.buttonY) <= 4
}

internal data class CookReading(val target: CookTarget, val cursor: Int, val covered: Boolean)

/** 取下半屏中央区域，按屏高归一化。停止键、弧形色带和白色锅铲须同时可见。 */
internal class CookVision {
    private val pixels = ByteArray(W * H * 3)

    var buttonVisible = false
        private set

    fun read(bgr: Mat, locked: CookTarget?): CookReading? {
        buttonVisible = false
        val h = bgr.rows()
        if (h < 360 || bgr.cols() < h || bgr.channels() != 3) return null
        val x0 = (bgr.cols() - h) / 2
        val crop = bgr.submat(h / 2, h, x0, x0 + h)
        val small = Mat()
        try {
            Imgproc.resize(crop, small, Size(W.toDouble(), H.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            small.get(0, 0, pixels)
        } finally {
            small.release()
            crop.release()
        }
        val (bx, by) = findButton() ?: return null
        buttonVisible = true
        val target = locked ?: findZone(bx, by) ?: return null
        if (abs(bx - target.buttonX) > 4 || abs(by - target.buttonY) > 4) return null
        val cursor = findCursor(target) ?: return null
        // 游标遮住色块时保留已锁定的边界，每帧重新验证两翼和色块内部。
        fun wing(x: Int) = (x - 7..x + 7).count { u ->
            val y = arcY(target, u)
            gold(u, y) && (gold(u, y - 4) || gold(u, y + 4))
        } >= 3
        if (!wing(target.left - 13) || !wing(target.right + 13)) return null
        var orangeCount = 0
        var whiteCount = 0
        for (x in target.left..target.right) {
            val y = arcY(target, x)
            for (dy in -4..4 step 2) {
                if (orange(x, y + dy)) orangeCount++
                if (abs(x - cursor) <= 7 && white(x, y + dy)) whiteCount++
            }
        }
        val area = (target.right - target.left + 1) * 5
        if (orangeCount + whiteCount < area * .72 || orangeCount < area * .14) return null
        return CookReading(target, cursor, whiteCount >= 10 && orangeCount <= area - 9)
    }

    // 中间偏黄的实心方块，周围必须是暗色圆环。取方块内部合格采样点的重心。
    private fun findButton(): Pair<Int, Int>? {
        var sx = 0
        var sy = 0
        var count = 0
        for (y in 157..235 step 2) for (x in H - 32..H + 32 step 2) {
            if (!gold(x, y)) continue
            if (!gold(x - 5, y - 5) || !gold(x + 5, y - 5) ||
                !gold(x - 5, y + 5) || !gold(x + 5, y + 5)) continue
            if (!dark(x - 21, y) || !dark(x + 21, y) || !dark(x, y - 21) || !dark(x, y + 21)) continue
            if (!dark(x - 16, y - 16) || !dark(x + 16, y - 16) ||
                !dark(x - 16, y + 16) || !dark(x + 16, y + 16)) continue
            if (count > 0 && (abs(sx / count - x) > 16 || abs(sy / count - y) > 16)) return null
            sx += x
            sy += y
            count++
        }
        return if (count >= 3) sx / count to sy / count else null
    }

    // 初次锁定需要完整橙色区。多块、过窄或过厚都不猜测。
    private fun findZone(bx: Int, by: Int): CookTarget? {
        var left = -1
        var right = -1
        var sum = 0
        var columns = 0
        for (x in bx - 200..bx + 200) {
            var start = -1
            for (y in maxOf(24, by - 141)..by - 34) {
                if (orange(x, y)) {
                    if (start < 0) start = y
                    continue
                }
                if (start >= 0 && y - start in 8..33) {
                    if (left < 0) left = x else if (x - right !in 1..3) return null
                    right = x
                    sum += (start + y) / 2
                    columns++
                }
                start = -1
            }
        }
        if (right - left !in 10..62) return null
        return CookTarget(left, right, sum / columns, bx, by)
    }

    // 沿圆弧法线找手柄。上下都必须伸出色带，铲头较宽，柄两侧需留空。
    private fun findCursor(t: CookTarget): Int? {
        var first = -1
        var last = -1
        for (x in t.buttonX - 205..t.buttonX + 205) {
            val y = arcY(t, x)
            if (!white(x, y)) continue
            val slope = (x - t.buttonX) / RADIUS
            fun at(dy: Int, dx: Int = 0) = white(x - (slope * dy).roundToInt() + dx, y + dy)
            if ((-30..24 step 3).count { at(it) } < 17) continue
            if (at(10, -9) || at(10, 9)) continue
            if ((-37..-19 step 3).none { at(it, -5) && at(it, 5) }) continue
            if (first < 0) first = x
            if (x - first > 14) return null
            last = x
        }
        return if (first < 0) null else (first + last) / 2
    }

    private fun arcY(t: CookTarget, x: Int): Int {
        val dx = x - t.buttonX
        val offset = t.center - t.buttonX
        return t.y + ((dx * dx - offset * offset) / (2 * RADIUS)).roundToInt()
    }

    private inline fun color(x: Int, y: Int, match: (Int, Int, Int) -> Boolean): Boolean {
        if (x !in 0 until W || y !in 0 until H) return false
        val i = (y * W + x) * 3
        return match(pixels[i + 2].toInt() and 255, pixels[i + 1].toInt() and 255, pixels[i].toInt() and 255)
    }

    // PC AutoCookTask 的 RGB(255,192,64)，容忍移动端缩放及颜色偏差。
    private fun orange(x: Int, y: Int) = color(x, y) { r, g, b ->
        r >= 220 && g in 161..211 && b in 34..99 && r - g >= 34 && g - b >= 85
    }
    private fun gold(x: Int, y: Int) = color(x, y) { r, g, b ->
        r >= 185 && g >= 178 && b >= 115 && abs(r - g) < 33 && g - b in 21..92
    }
    private fun white(x: Int, y: Int) = color(x, y) { r, g, b -> minOf(r, g, b) >= 224 && abs(r - b) <= 25 }
    private fun dark(x: Int, y: Int) = color(x, y) { r, g, b -> maxOf(r, g, b) < 135 }

    companion object {
        const val W = 540
        const val H = W / 2
        private const val RADIUS = 430.0
    }
}
