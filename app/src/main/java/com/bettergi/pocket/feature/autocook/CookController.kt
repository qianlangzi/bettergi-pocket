package com.bettergi.pocket.feature.autocook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock.elapsedRealtime
import com.bettergi.pocket.capture.ScreenCaptureController
import com.bettergi.pocket.input.InputAccessibilityService
import com.bettergi.pocket.overlay.OverlayWindowController
import com.bettergi.pocket.pathing.TaskGate
import com.bettergi.pocket.settings.TriggerSettingsRepository
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** 只从悬浮窗显式启动，不随服务重启，不选择食谱、不开始下一锅。 */
internal class CookController(
    private val capture: ScreenCaptureController,
    private val settings: TriggerSettingsRepository,
    private val overlay: OverlayWindowController,
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var worker: Thread? = null
    // InterruptedException 会清除线程标志，已入主线程队列的点击也必须能看到取消。
    @Volatile private var cancelled = false

    fun stop() {
        cancelled = true
        worker?.interrupt()
    }

    fun start(rounds: Int): Boolean {
        if (!settings.get().screenShareEnabled || !capture.isRunning()) {
            overlay.cookMessage("请先共享原神画面")
            return false
        }
        if (!InputAccessibilityService.isConnected()) {
            overlay.cookMessage("请先开启无障碍")
            return false
        }
        val thread = Thread({ runTask(rounds) }, "Cook")
        if (worker != null || !TaskGate.tryAcquire(thread)) {
            overlay.cookMessage("请先停止定位、路线或正在运行的任务")
            return false
        }
        cancelled = false
        worker = thread
        return try {
            thread.start()
            true
        } catch (e: Exception) {
            worker = null
            TaskGate.release(thread)
            overlay.cookMessage("无法启动烹饪")
            false
        }
    }

    private fun runTask(rounds: Int) {
        val thread = Thread.currentThread()
        var result = "已取消烹饪"
        try {
            result = watch(rounds)
        } catch (_: InterruptedException) {
            // 用户点悬浮球、关闭共享或退出服务。
        } catch (e: Exception) {
            result = "烹饪中断（${e.javaClass.simpleName}）"
        } finally {
            Thread.interrupted()
            val released = runCatching { InputAccessibilityService.releaseAllTouchesAndWait(1500) }.getOrDefault(false)
            if (!released) result = "烹饪停止，触点释放未确认"
            main.post {
                TaskGate.release(thread)
                if (worker === thread) {
                    worker = null
                    overlay.finishCooking(result)
                }
            }
        }
    }

    private fun watch(rounds: Int): String {
        val thread = Thread.currentThread()
        val size = capture.capturedSize() ?: return "共享已停止"
        if (size.first <= size.second) return "请横屏全屏运行原神"
        if (!InputAccessibilityService.confirmGameForeground()) return NEED_GAME
        if (!InputAccessibilityService.releaseAllTouchesAndWait(1500)) return "触点释放未确认"
        capture.discardLatestImages()
        val session = CookSession(rounds, elapsedRealtime())
        val vision = CookVision()
        var lastCheck = elapsedRealtime()
        var lastFrame = lastCheck
        var sequence = -1L
        while (!cancelled && !thread.isInterrupted) {
            val now = elapsedRealtime()
            session.checkTime(now)
            session.finished?.let { return it }
            if (!settings.get().screenShareEnabled || capture.capturedSize() != size) return "共享中断或尺寸改变"
            if (now - lastCheck >= 400) {
                if (!InputAccessibilityService.confirmGameForeground()) return NEED_GAME
                lastCheck = now
            }
            val started = elapsedRealtime()
            val frame = capture.acquireLatestBgr(freshOnly = true)
            if (frame == null) {
                if (started - lastFrame > 1800) return "没有新画面，已停止烹饪"
                Thread.sleep(8)
                continue
            }
            val target = try {
                if (frame.sequence <= sequence || frame.width != size.first || frame.height != size.second) {
                    return "共享画面已切换"
                }
                sequence = frame.sequence
                lastFrame = started
                val reading = vision.read(frame.bgr, session.locked)
                session.next(started, reading, vision.buttonVisible)
            } finally {
                frame.bgr.release()
            }
            if (target != null) {
                if (!InputAccessibilityService.confirmGameForeground()) return NEED_GAME
                val deadline = started + session.tapWindowMs
                val (x, y) = target.nativeButton(size.first, size.second)
                // 主线程与面板取消串行。落点被挡时拒绝，不延迟穿透，不补点。
                val send = FutureTask {
                    worker === thread && !cancelled && !thread.isInterrupted && settings.get().screenShareEnabled &&
                        capture.capturedSize() == size && overlay.canTapCookButton(size, x, y) &&
                        elapsedRealtime() < deadline && InputAccessibilityService.click(x, y, 35, deadline)
                }
                if (elapsedRealtime() >= deadline || !main.post(send)) return "画面延迟过高，已跳过"
                if (!send.get(200, TimeUnit.MILLISECONDS)) return "停止键受遮挡或点击未派发"
                overlay.log("烹饪已发送停止点击 ${session.taps}/$rounds")
                if (session.taps < rounds) overlay.showCookRemaining(rounds - session.taps)
            }
            session.finished?.let { return it }
            Thread.sleep(8)
        }
        return "已取消烹饪"
    }

    private companion object {
        const val NEED_GAME = "请确认原神在前台，并在系统设置允许使用情况访问"
    }
}

internal fun CookTarget.nativeButton(width: Int, height: Int): Pair<Int, Int> {
    val scale = height.toDouble() / CookVision.W
    return ((width - height) / 2 + (buttonX * scale).roundToInt()) to
        (height / 2 + (buttonY * scale).roundToInt())
}
