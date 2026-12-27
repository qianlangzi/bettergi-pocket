package com.bettergi.pocket.feature.fishing

import com.bettergi.pocket.recognition.ocr.IOcrService
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import kotlin.math.abs

internal enum class Mark(val label: String, val optional: Boolean = false, val inMenu: Boolean = false) {
    Anchor("退出钓鱼图标"), Cast("抛竿键"), Rod("等待时的收竿键"), Lift("咬钩时的提竿键（可选）", true),
    Menu("换饵键"), Dialog("换饵面板标题", inMenu = true), Primary("首选鱼饵图标", inMenu = true),
    Confirm("换饵确认键", inMenu = true), Backup("备选鱼饵图标（可选）", optional = true, inMenu = true);

    fun required(loop: Boolean) = !optional && (loop || (!inMenu && this != Menu))
}

/** 样本由本机本次服务采集，仅在内存中存放小块灰度图，不能跨分辨率使用。 */
internal class FishingProfile(val size: Pair<Int, Int>) {
    private class Sample(val point: Point, val pixels: ByteArray)
    private val samples = mutableMapOf<Mark, Sample>()
    private val minSimilarity = 0.83
    private val radius = maxOf(10, size.second / 43)
    private val side = radius * 2
    private val rodMarks = setOf(Mark.Cast, Mark.Rod, Mark.Lift)

    fun has(mark: Mark) = mark in samples
    fun point(mark: Mark): Point = samples.getValue(mark).point
    fun forget(mark: Mark) { samples.remove(mark) }
    fun fits(mat: Mat) = mat.cols() == size.first && mat.rows() == size.second

    fun learn(mark: Mark, point: Point, mat: Mat) {
        require(fits(mat) && mat.cols() > mat.rows()) { "请在当前横屏尺寸重新标记" }
        require(point.x in radius..mat.cols() - radius && point.y in radius..mat.rows() - radius) {
            "请点图标中心，避开屏幕边缘"
        }
        for ((other, sample) in samples) {
            if (mark == other || mark.inMenu != other.inMenu) continue
            if (mark in rodMarks && other in rodMarks) {
                require(!matches(other, mat)) { "与${other.label}图案相同，请在对应状态重标" }
            } else {
                require(abs(point.x - sample.point.x) >= side || abs(point.y - sample.point.y) >= side) {
                    "与${other.label}重叠，请重标"
                }
            }
        }
        val gray = patch(mat, point, radius)
        val mean = MatOfDouble()
        val deviation = MatOfDouble()
        try {
            Core.meanStdDev(gray, mean, deviation)
            require(deviation.toArray().first() >= 18.0) { "图案对比度不足，请重标" }
            val bytes = ByteArray(side * side)
            gray.get(0, 0, bytes)
            samples[mark] = Sample(point, bytes)
        } finally {
            mean.release()
            deviation.release()
            gray.release()
        }
    }

    fun matches(mark: Mark, mat: Mat): Boolean {
        val sample = samples[mark] ?: return false
        if (!fits(mat)) return false
        val p = sample.point
        val extent = minOf(radius + radius / 3, p.x, p.y, mat.cols() - p.x, mat.rows() - p.y)
        val gray = patch(mat, p, extent)
        val template = Mat(side, side, CvType.CV_8UC1)
        val scores = Mat()
        try {
            template.put(0, 0, sample.pixels)
            Imgproc.matchTemplate(gray, template, scores, Imgproc.TM_CCOEFF_NORMED)
            val best = Core.minMaxLoc(scores)
            if (best.maxVal < minSimilarity) return false
            // 相关系数对整体变暗不敏感。弹窗的半透明遮罩可能透出原按钮，
            // 因此还要检查同一位置的归一化像素差，不能点穿遮罩。
            val match = gray.submat(Rect(best.maxLoc.x.toInt(), best.maxLoc.y.toInt(), side, side))
            try {
                Imgproc.matchTemplate(match, template, scores, Imgproc.TM_SQDIFF_NORMED)
                return scores.get(0, 0).first() <= 1.0 - minSimilarity
            } finally {
                match.release()
            }
        } finally {
            gray.release()
            template.release()
            scores.release()
        }
    }

    private fun patch(mat: Mat, p: Point, radius: Int): Mat {
        val region = mat.submat(Rect(p.x - radius, p.y - radius, radius * 2, radius * 2))
        val gray = Mat()
        try {
            Imgproc.cvtColor(region, gray, Imgproc.COLOR_BGR2GRAY)
            return gray
        } catch (e: Exception) {
            gray.release()
            throw e
        } finally {
            region.release()
        }
    }
}

internal class FishingVision(private val profile: FishingProfile, private val ocr: IOcrService) {
    private val prompt = Regex("([鱼魚][儿兒]?)?上[钩鉤][了啦拉]?")
    private var nextOcr = 0L

    fun read(mat: Mat, phase: FishingSession.Phase, now: Long): ViewState {
        if (!profile.fits(mat)) return ViewState.Unknown
        if (phase == FishingSession.Phase.Hook || phase == FishingSession.Phase.Fight) {
            GaugeReader.read(mat)?.let { return ViewState.Fight(it) }
        }
        if (phase == FishingSession.Phase.Choose || phase == FishingSession.Phase.Confirm) {
            if (!profile.matches(Mark.Dialog, mat)) return ViewState.Unknown
            return ViewState.Baits(matchPoint(Mark.Primary, mat), matchPoint(Mark.Backup, mat), matchPoint(Mark.Confirm, mat))
        }
        if (phase == FishingSession.Phase.Return && profile.matches(Mark.Dialog, mat)) return ViewState.Unknown
        if (!profile.matches(Mark.Anchor, mat)) return ViewState.Unknown
        val cast = profile.matches(Mark.Cast, mat)
        val waiting = profile.matches(Mark.Rod, mat)
        if (cast && waiting) return ViewState.Unknown
        if (cast) return ViewState.Ready(profile.point(Mark.Cast), matchPoint(Mark.Menu, mat))
        if (phase == FishingSession.Phase.Wait) {
            if (!waiting && profile.matches(Mark.Lift, mat)) return ViewState.Bite(profile.point(Mark.Lift))
            if (now >= nextOcr) {
                nextOcr = now + 180
                if (biteText(mat)) return ViewState.Bite(profile.point(Mark.Rod))
            }
        }
        return if (waiting) ViewState.Waiting(profile.point(Mark.Rod)) else ViewState.Unknown
    }

    private fun matchPoint(mark: Mark, mat: Mat): Point? =
        if (profile.matches(mark, mat)) profile.point(mark) else null

    private fun biteText(mat: Mat): Boolean {
        val roi = mat.submat(0, mat.rows() / 2, mat.cols() / 3, mat.cols() * 2 / 3)
        val white = Mat()
        try {
            Core.inRange(roi, Scalar.all(245.0), Scalar.all(255.0), white)
            if (Core.countNonZero(white) < mat.rows() / 12) return false
            return ocr.recognize(roi).regions.any {
                roi.cols() / 2 in it.rect.left..it.rect.right && prompt.matches(it.text.filter(Char::isLetter))
            }
        } finally {
            white.release()
            roi.release()
        }
    }
}
