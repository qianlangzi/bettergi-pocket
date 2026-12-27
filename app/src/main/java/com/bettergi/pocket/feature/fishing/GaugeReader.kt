package com.bettergi.pocket.feature.fishing

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import kotlin.math.abs

/** PC AutoFishingImageRecognition 的 HSV_FULL 色域和两段、三段几何，使用原生像素。 */
internal object GaugeReader {
    fun read(frame: Mat): Gauge? {
        val height = frame.rows()
        val roi = frame.submat(0, height / 2, 0, frame.cols())
        val hsv = Mat()
        val mask = Mat()
        val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        try {
            Imgproc.cvtColor(roi, hsv, Imgproc.COLOR_BGR2HSV_FULL)
            Core.inRange(hsv, Scalar(39.0, 43.0, 245.0), Scalar(47.0, 103.0, 255.0), mask)
            Imgproc.findContours(mask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            val boxes = contours.map { Imgproc.boundingRect(it) }.filter {
                it.height in maxOf(3, height / 300)..height / 14 && it.width > it.height / 4
            }
            val widest = boxes.maxByOrNull { it.width } ?: return null
            val row = boxes.filter {
                abs(it.height - widest.height) * 3 < widest.height &&
                    abs(it.cy - widest.cy) * 5 < widest.height
            }.sortedBy { it.x }
            return when (row.size) {
                2 -> {
                    val cursor = row.minBy { it.width }
                    if (cursor.width * 10 > widest.width) return null
                    Gauge(cursor.cx, widest.x, widest.x + widest.width)
                }
                3 -> {
                    val (left, cursor, right) = row
                    if (left.width + right.width < cursor.width * 8 ||
                        cursor.x - left.x - left.width !in 1..cursor.height ||
                        right.x - cursor.x - cursor.width !in 1..cursor.height
                    ) return null
                    Gauge(cursor.cx, left.x, right.x + right.width)
                }
                else -> null
            }
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
            mask.release()
            hsv.release()
            roi.release()
        }
    }

    private val Rect.cx get() = x + width / 2
    private val Rect.cy get() = y + height / 2
}
