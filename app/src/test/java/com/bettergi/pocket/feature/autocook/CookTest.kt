package com.bettergi.pocket.feature.autocook

import com.bettergi.pocket.pathing.PathingTestData
import com.bettergi.pocket.pathing.TaskGate
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

class CookTest {
    companion object {
        @JvmStatic @BeforeClass fun load() = PathingTestData.ensureOpenCv()
    }

    private val zone = CookTarget(260, 280, 102, 270, 197)

    private fun runRound(session: CookSession, start: Long): CookTarget? {
        var tap: CookTarget? = null
        for ((i, x) in listOf(225, 234, 243, 252, 261).withIndex()) {
            tap = session.next(start + i * 30, CookReading(zone, x, x == 261), true) ?: tap
        }
        return tap
    }

    @Test fun oneShotCannotFireTwice() {
        val s = CookSession(1, 0)
        assertEquals(zone, runRound(s, 0))
        assertNull(runRound(s, 200))
        assertEquals(1, s.taps)
        assertTrue(s.tapWindowMs in 20L..70L)
    }

    @Test fun threeRoundsRequireExitAndAreBounded() {
        val s = CookSession(3, 0)
        repeat(3) {
            val t = it * 1600L
            assertEquals(zone, runRound(s, t))
            assertNull(runRound(s, t + 200))
            s.next(t + 400, null, false)
            s.next(t + 500, null, true)
            s.next(t + 900, null, false)
            assertNull(runRound(s, t + 950))
            s.next(t + 1100, null, false)
            s.next(t + 1300, null, false)
            s.next(t + 1560, null, false)
        }
        assertNull(runRound(s, 5200))
        assertEquals(3, s.taps)
    }

    @Test fun twoSparseFramesDoNotConfirmExit() {
        val s = CookSession(3, 0)
        assertEquals(zone, runRound(s, 0))
        s.next(500, null, false)
        s.next(1100, null, false)
        assertNull(runRound(s, 1200))
        assertEquals(1, s.taps)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnboundedRuns() {
        CookSession(Int.MAX_VALUE, 0)
    }

    @Test fun frozenButtonDoesNotRearm() {
        val s = CookSession(3, 0)
        assertEquals(zone, runRound(s, 0))
        repeat(20) { s.next(400 + it * 200L, null, true) }
        assertNotNull(s.finished)
        assertEquals(1, s.taps)
    }

    @Test fun noStartOrMissingFramesTimeOut() {
        val s = CookSession(1, 0)
        s.checkTime(15000)
        assertNotNull(s.finished)
        assertNull(runRound(s, 15001))
        val armed = armedSession()
        armed.checkTime(250)
        assertNotNull(armed.finished)
        assertNull(armed.next(260, CookReading(zone, 262, true), true))
    }

    private fun armedSession(): CookSession {
        val s = CookSession(1, 0)
        for (i in 0..2) s.next(30L * i, CookReading(zone, 230 + 10 * i, false), true)
        assertNotNull(s.locked)
        return s
    }

    @Test fun lostButtonChangedZoneAndJumpsStop() {
        for (bad in listOf(null, CookReading(zone.copy(y = 120), 261, true), CookReading(zone, 340, true))) {
            val s = armedSession()
            assertNull(s.next(90, bad, bad != null))
            assertNotNull(s.finished)
            assertNull(runRound(s, 120))
        }
    }

    @Test fun requiresMotionAndActualColorOcclusion() {
        val s = CookSession(1, 0)
        repeat(20) { assertNull(s.next(it * 20L, CookReading(zone, 263, true), true)) }
        val armed = armedSession()
        assertNull(armed.next(90, CookReading(zone, 264, false), true))
        assertNull(armed.next(90, CookReading(zone, 265, true), true))
        assertNull(armed.next(120, CookReading(zone, 282, true), true))
    }

    @Test fun doesNotChaseALateFrame() {
        val s = armedSession()
        assertNull(s.next(100, CookReading(zone, 277, true), true))
        assertNotNull(s.finished)
    }

    @Test fun otherTaskCannotTakeOrReleaseGate() {
        val a = Any()
        val b = Any()
        assertTrue(TaskGate.tryAcquire(a))
        try {
            assertFalse(TaskGate.tryAcquire(b))
            assertFalse(TaskGate.release(b))
            assertTrue(TaskGate.exclusiveRunning)
        } finally {
            assertTrue(TaskGate.release(a))
        }
        assertFalse(TaskGate.exclusiveRunning)
    }

    @Test fun replayActualPixelsBothDirectionsAndAspectRatios() {
        for ((w, h) in listOf(1280 to 720, 1920 to 1080, 2400 to 1080, 3040 to 1904)) {
            for (dir in listOf(-1, 1)) {
                val session = CookSession(1, 0)
                val vision = CookVision()
                val center = 270 + dir * 110
                var tap: Pair<Int, Int>? = null
                for (i in 0..10) {
                    val pos = center + (i - 8) * dir * 8
                    val mat = render(w, h, center, pos)
                    try {
                        val reading = vision.read(mat, session.locked)
                        val target = session.next(i * 30L, reading, vision.buttonVisible)
                        if (target != null) {
                            assertTrue(abs(pos - center) <= 12)
                            assertNull(tap)
                            tap = target.nativeButton(w, h)
                        }
                    } finally { mat.release() }
                }
                val point = requireNotNull(tap) { "$w x $h, direction $dir, ${session.finished}" }
                assertTrue(abs(point.first - w / 2) < h / 80)
                assertTrue(abs(point.second - h * .8667) < h / 80)
            }
        }
    }

    @Test fun rejectPartialOrAmbiguousScenes() {
        val vision = CookVision()
        for (missing in listOf("button", "wings", "cursor", "head", "zone", "duplicate")) {
            val mat = render(1280, 720, 270, 225, missing)
            try { assertNull(missing, vision.read(mat, null)) } finally { mat.release() }
        }
    }

    // 在原生尺寸绘制弧形色带和沿半径转动的铲子，不向识别器传入预期区域。
    private fun render(w: Int, h: Int, center: Int, cursor: Int, missing: String = ""): Mat {
        val mat = Mat(h, w, CvType.CV_8UC3, Scalar(142.0, 134.0, 114.0))
        val scale = h / 540.0
        val gold = Scalar(174.0, 224.0, 236.0)
        val orange = Scalar(64.0, 192.0, 255.0)
        val white = Scalar(249.0, 252.0, 251.0)
        fun point(x: Double, y: Double) = Point(w / 2 + (x - 270) * scale, y * scale)
        fun arc(x: Int) = 790 - sqrt(420.0 * 420 - (x - 270) * (x - 270))
        if (missing != "button") {
            Imgproc.circle(mat, point(270.0, 468.0), (31 * scale).roundToInt(), Scalar.all(54.0), -1)
            Imgproc.rectangle(mat, point(260.0, 458.0), point(280.0, 478.0), gold, -1)
        }
        for (x in center - 52..center + 52) {
            val inside = abs(x - center) <= 11
            if (inside && missing == "zone" || !inside && missing == "wings") continue
            Imgproc.rectangle(mat, point(x - .5, arc(x) - 9), point(x + .5, arc(x) + 9),
                if (inside) orange else gold, -1)
        }
        if (missing == "duplicate") Imgproc.rectangle(mat, point(350.0, 390.0), point(362.0, 410.0), orange, -1)
        if (missing != "cursor") {
            fun shaft(y: Int) = point(cursor - (cursor - 270) * y / 420.0, arc(cursor) + y)
            Imgproc.line(mat, shaft(-31), shaft(27), white, (7 * scale).roundToInt())
            if (missing != "head") Imgproc.line(mat, shaft(-36), shaft(-23), white, (16 * scale).roundToInt())
        }
        return mat
    }
}
