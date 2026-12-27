package com.bettergi.pocket.feature.fishing

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.pathing.TaskGate
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.recognition.ocr.IOcrService
import com.bettergi.pocket.recognition.ocr.OcrResult
import com.bettergi.pocket.recognition.ocr.OcrResultRegion
import nu.pattern.OpenCV
import org.junit.Assert.*
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import org.opencv.core.Point as Pixel

class FishingTest {
    private val button = Point(1110, 600)
    private val anchor = Point(120, 70)
    private val profile = FishingProfile(1280 to 720)
    private val calls = mutableListOf<Action>()
    private var clears = 0
    private var elapsed = 0L
    private var text = "鱼儿上钩啦！"
    private var readDelay = 0L
    private var tapOk = true
    private val white = Scalar.all(255.0)

    private fun image(name: String): Mat {
        val mat = Mat.zeros(720, 1280, CvType.CV_8UC3)
        if (name != "other") Imgproc.circle(mat, Pixel(120.0, 70.0), 12, white, 3)
        if (name == "ready") Imgproc.circle(mat, Pixel(960.0, 600.0), 10, white, 4)
        when (name) {
            "menu", "unknownMenu" -> {
                if (name == "menu") Imgproc.circle(mat, Pixel(600.0, 120.0), 9, white, -1)
                Imgproc.circle(mat, Pixel(300.0, 300.0), 10, white, 4)
                Imgproc.circle(mat, Pixel(780.0, 525.0), 6, white, -1)
            }
            "ready" -> Imgproc.line(mat, Pixel(1100.0, 590.0), Pixel(1120.0, 610.0), white, 6)
            "wait", "other" -> Imgproc.circle(mat, Pixel(1110.0, 600.0), 8, white, -1)
            "lift" -> Imgproc.line(mat, Pixel(1100.0, 610.0), Pixel(1120.0, 590.0), white, 6)
            "bite" -> Imgproc.rectangle(mat, Pixel(560.0, 180.0), Pixel(720.0, 202.0), white, -1)
            "pull", "relax" -> {
                val yellow = Scalar(192.0, 255.0, 255.0)
                val x = if (name == "pull") 500.0 else 800.0
                Imgproc.rectangle(mat, Pixel(560.0, 100.0), Pixel(700.0, 110.0), yellow, -1)
                Imgproc.rectangle(mat, Pixel(x, 100.0), Pixel(x + 5, 110.0), yellow, -1)
            }
        }
        return mat
    }

    init {
        OpenCV.loadLocally()
        val ready = image("ready")
        val wait = image("wait")
        try {
            profile.learn(Mark.Anchor, anchor, ready)
            profile.learn(Mark.Cast, button, ready)
            profile.learn(Mark.Rod, button, wait)
        } finally {
            ready.release()
            wait.release()
        }
    }

    private val ocr = object : IOcrService {
        override fun recognize(mat: Mat): OcrResult {
            elapsed += readDelay
            return OcrResult(listOf(OcrResultRegion(IntRect(120, 160, 190, 60), text, 1f)))
        }
    }

    private fun replay(vararg scenes: String, cancelWhileHeld: Boolean = false, loop: Boolean = false): String {
        var index = 0
        return FishingRunner(
            profile, ocr,
            frame = {
                scenes.getOrNull(index++)?.let {
                    CapturedBgrFrame(1280, 720, image(it), if (it == "duplicate") 1 else index.toLong())
                }
            },
            now = { elapsed },
            checkReady = { if (cancelWhileHeld && calls.lastOrNull() is Action.Hold) throw InterruptedException() },
            send = { action, _ -> calls.add(action) && tapOk },
            clear = { clears++; true },
            status = {},
            pause = { elapsed += it },
        ).run(loop)
    }

    private fun markBaits() {
        val menu = image("menu")
        val ready = image("ready")
        try {
            profile.learn(Mark.Menu, Point(960, 600), ready)
            profile.learn(Mark.Dialog, Point(600, 120), menu)
            profile.learn(Mark.Primary, Point(300, 300), menu)
            profile.learn(Mark.Confirm, Point(780, 525), menu)
        } finally {
            menu.release()
            ready.release()
        }
    }

    @Test fun loopChecksMenuChoosesBaitThenRecasts() {
        markBaits()
        val frames = listOf("ready", "ready") + List(18) { "menu" } + List(9) { "ready" } +
            listOf("wait", "wait", "bite", "pull", "relax") + List(20) { "ready" }
        replay(*frames.toTypedArray(), loop = true)
        assertEquals(listOf(Action.Tap(Point(960, 600)), Action.Tap(Point(300, 300)), Action.Tap(Point(780, 525)),
            Action.Tap(button), Action.Tap(button), Action.Hold(button), Action.Release, Action.Tap(button)), calls)
        assertEquals(2, clears)
    }

    @Test fun unrelatedMenuDoesNotTriggerSelection() {
        markBaits()
        replay("ready", "ready", *Array(18) { "unknownMenu" }, loop = true)
        assertEquals(listOf(Action.Tap(Point(960, 600))), calls)
    }

    @Test fun castBiteFightAndRelease() {
        assertEquals("本轮结束", replay("ready", "ready", "wait", "wait", "bite",
            "pull", "pull", "relax", "ready", "ready"))
        assertEquals(listOf(Action.Tap(button), Action.Tap(button), Action.Hold(button), Action.Release), calls)
        assertEquals(2, clears)
    }

    @Test fun manualCastAndLostBar() {
        assertEquals("截屏中断", replay("wait", "wait", "bite", "pull", "other"))
        assertEquals(listOf(Action.Tap(button), Action.Hold(button), Action.Release), calls)
        assertEquals(2, clears)
    }

    @Test fun optionalLiftIconOnlyAfterWaiting() {
        val lift = image("lift")
        val wait = image("wait")
        try {
            assertThrows(IllegalArgumentException::class.java) { profile.learn(Mark.Lift, button, wait) }
            profile.learn(Mark.Lift, button, lift)
            replay("lift", "wait", "wait", "lift", "lift")
            assertEquals(listOf(Action.Tap(button)), calls)
            profile.forget(Mark.Lift)
            assertFalse(profile.matches(Mark.Lift, lift))
        } finally {
            lift.release()
            wait.release()
        }
    }

    @Test fun cancelWhileHeldClears() {
        assertThrows(InterruptedException::class.java) { replay("wait", "wait", "bite", "pull", cancelWhileHeld = true) }
        assertEquals(Action.Hold(button), calls.last())
        assertEquals(2, clears)
    }

    @Test fun dimmedButtonsBehindPopupAreRejected() {
        val covered = image("ready")
        try {
            covered.convertTo(covered, -1, 0.5)
            assertFalse(profile.matches(Mark.Cast, covered))
            assertEquals(ViewState.Unknown, FishingVision(profile, ocr).read(covered, FishingSession.Phase.Search, 0))
        } finally {
            covered.release()
        }
    }

    @Test fun traditionalBiteNeedsActiveWait() {
        text = "魚兒 上鉤 了！"
        replay("bite", "bite", "wait", "wait", "bite", "bite")
        assertEquals(listOf(Action.Tap(button)), calls)
    }

    @Test fun lostForegroundAfterOcrPreventsDispatchAndReleases() {
        var index = 0
        val frames = listOf("wait", "wait", "bite")
        val runner = FishingRunner(
            profile, ocr, frame = { CapturedBgrFrame(1280, 720, image(frames[index++]), index.toLong()) },
            now = { elapsed }, checkReady = { check(index != 3) { "lost" } },
            send = { action, _ -> calls.add(action) }, clear = { clears++; true },
            status = {}, pause = { elapsed += it },
        )
        assertEquals("lost", assertThrows(IllegalStateException::class.java) { runner.run() }.message)
        assertTrue(calls.isEmpty())
        assertEquals(2, clears)
    }

    @Test fun failedCleanupIsVisibleEvenOnInterruption() {
        val runner = FishingRunner(
            profile, ocr, frame = { throw InterruptedException() }, now = { elapsed }, checkReady = {},
            send = { _, _ -> error("unexpected") }, clear = { ++clears == 1 }, status = {},
        )
        assertTrue(assertThrows(IllegalStateException::class.java) { runner.run() }.message!!.contains("触点释放未确认"))
        assertEquals(2, clears)
    }

    @Test fun staleOcrCannotTap() {
        readDelay = 650
        assertThrows(IllegalStateException::class.java) { replay("wait", "wait", "bite") }
        assertTrue(calls.isEmpty())
        assertEquals(2, clears)
    }

    @Test fun missingAnchorAndUnrelatedText() {
        text = "没有鱼上钩"
        replay("other", "other", "bite", "wait", "wait", "bite")
        assertTrue(calls.isEmpty())
    }

    @Test fun rejectedTouchAborts() {
        tapOk = false
        assertThrows(IllegalStateException::class.java) { replay("ready", "ready", "ready") }
        assertEquals(listOf(Action.Tap(button)), calls)
        assertEquals(2, clears)
    }

    @Test fun duplicateFrameAborts() {
        assertThrows(IllegalStateException::class.java) { replay("ready", "duplicate") }
        assertTrue(calls.isEmpty())
        assertEquals(2, clears)
    }

    @Test fun calibrationRejectsLowContrastOverlapAndResize() {
        val mat = image("wait")
        val small = Mat.zeros(540, 960, CvType.CV_8UC3)
        try {
            assertThrows(IllegalArgumentException::class.java) { profile.learn(Mark.Rod, Point(300, 300), mat) }
            assertThrows(IllegalArgumentException::class.java) { profile.learn(Mark.Anchor, button, mat) }
            assertThrows(IllegalArgumentException::class.java) { profile.learn(Mark.Rod, Point(0, 0), mat) }
            assertFalse(profile.matches(Mark.Anchor, small))
        } finally {
            mat.release()
            small.release()
        }
    }

    @Test fun waitTimeoutOnlyReelsOnceOnFreshConfirmation() {
        val session = FishingSession(0)
        val waiting = ViewState.Waiting(button)
        session.advance(100, waiting)
        session.advance(200, waiting)
        assertNull(session.advance(35100, waiting))
        assertEquals(Action.Tap(button), session.advance(35200, waiting))
        assertNull(session.advance(35300, waiting))
        assertTrue(session.advance(42000, waiting) is Action.Finish)
        assertNull(session.advance(43000, waiting))
    }

    @Test fun invalidScenesNeverReel() {
        val session = FishingSession(0)
        session.advance(100, ViewState.Waiting(button))
        session.advance(200, ViewState.Waiting(button))
        assertTrue(session.advance(3300, ViewState.Unknown) is Action.Finish)
        assertNull(session.advance(36000, ViewState.Waiting(button)))
    }

    @Test fun stalePairDoesNotConfirmCast() {
        val session = FishingSession(0)
        val ready = ViewState.Ready(button)
        assertNull(session.advance(100, ready))
        assertNull(session.advance(100, ready))
        assertNull(session.advance(1000, ready))
        assertEquals(Action.Tap(button), session.advance(1100, ready))
        assertTrue(session.advance(6300, ready) is Action.Finish)
    }

    @Test fun noOscillationAtCenter() {
        assertTrue(Gauge(503, 400, 600).shouldHold(true))
        assertFalse(Gauge(497, 400, 600).shouldHold(false))
    }

    @Test fun staleDialogueClickCannotResumeAfterShortCalibration() {
        val pending = checkNotNull(TaskGate.realtime)
        assertTrue(pending.isCurrent())
        val token = Any()
        assertTrue(TaskGate.tryAcquire(token))
        try {
            assertFalse(pending.isCurrent())
            assertNull(TaskGate.realtime)
        } finally {
            assertTrue(TaskGate.release(token))
        }
        assertFalse(pending.isCurrent())
        assertTrue(checkNotNull(TaskGate.realtime).isCurrent())
    }

    @Test fun allTasksUseExclusiveGate() {
        val first = Any()
        val other = Any()
        assertTrue(TaskGate.tryAcquire(first))
        try {
            assertFalse(TaskGate.tryAcquire(other))
            assertFalse(TaskGate.release(other))
            assertTrue(TaskGate.exclusiveRunning)
        } finally {
            TaskGate.release(first)
        }
    }

    @Test fun syntheticGaugeAcrossAspectRatios() {
        for ((w, h) in listOf(1280 to 720, 1920 to 1080, 3200 to 1440, 3040 to 1904)) {
            val image = Mat.zeros(h, w, CvType.CV_8UC3)
            val c = w / 2
            val u = h / 90
            fun bar(from: Int, to: Int) {
                val part = image.submat(h / 8, h / 8 + u, c + from * u, c + to * u)
                part.setTo(Scalar(192.0, 255.0, 255.0))
                part.release()
            }
            try {
                assertNull(GaugeReader.read(image))
                bar(-8, 8)
                assertNull(GaugeReader.read(image))
                bar(-13, -12)
                assertTrue(GaugeReader.read(image)!!.shouldHold(false))
                image.setTo(Scalar.all(0.0))
                bar(-8, 1)
                bar(2, 3)
                bar(4, 8)
                assertFalse(GaugeReader.read(image)!!.shouldHold(true))
                bar(10, 11)
                assertNull(GaugeReader.read(image))
            } finally {
                image.release()
            }
        }
    }
}
