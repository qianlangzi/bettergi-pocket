package com.bettergi.pocket.feature.fishing

import android.app.KeyguardManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock.elapsedRealtime
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.view.isVisible
import com.bettergi.pocket.R
import com.bettergi.pocket.capture.ScreenCaptureController
import com.bettergi.pocket.input.InputAccessibilityService as Input
import com.bettergi.pocket.overlay.OverlayWindowController
import com.bettergi.pocket.pathing.TaskGate
import com.bettergi.pocket.recognition.ocr.OcrFactory
import com.bettergi.pocket.settings.TriggerSettingsRepository
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** 标记和运行都需要独占取帧。用户点悬浮球、停共享或服务退出时取消。 */
internal class FishingController(
    private val capture: ScreenCaptureController,
    private val settings: TriggerSettingsRepository,
    private val overlay: OverlayWindowController,
) {
    private class Job(val profile: FishingProfile, view: View, val loop: Boolean) {
        val power = view.context.getSystemService(PowerManager::class.java)
        val lock = view.context.getSystemService(KeyguardManager::class.java)
        @Volatile var cancelled = false
        var worker: Thread? = null
        fun interactive() = power.isInteractive && !lock.isKeyguardLocked
    }

    private val main = Handler(Looper.getMainLooper())
    private var panel: View? = null
    private var job: Job? = null
    private var guide: View? = null
    private var profile: FishingProfile? = null
    private var message = "先进入钓鱼界面，再标记按钮"
    private val timeout = Runnable { stop() }
    // 标记时全屏引导层会接收触摸。切走游戏或锁屏后要主动撤掉，不能等用户再触屏。
    private val watchGuide = object : Runnable {
        override fun run() {
            val active = job ?: return
            if (guide == null) return
            val valid = runCatching {
                checkJob(active)
                Input.confirmGameForeground()
            }.getOrDefault(false)
            if (valid) main.postDelayed(this, 750) else {
                removeGuide()
                finish(active, "标记已取消，请保持游戏前台和横屏共享")
            }
        }
    }

    fun bind(view: View) {
        panel = view
        val marks = view.findViewById<LinearLayout>(R.id.fishing_marks)
        view.findViewById<View>(R.id.fishing_setup).setOnClickListener {
            if (job == null) {
                marks.isVisible = !marks.isVisible
                overlay.resizePanel()
            }
        }
        Mark.entries.forEach { mark ->
            marks.addView(TextView(view.context).apply {
                tag = mark
                gravity = Gravity.CENTER
                minHeight = (40 * resources.displayMetrics.density).toInt()
                setTextColor(context.getColor(R.color.pocket_primary))
                setOnClickListener { begin(mark) }
                setOnLongClickListener {
                    if (job == null) {
                        profile?.forget(mark)
                        notifyUser("已清除${mark.label}")
                    }
                    true
                }
            })
        }
        view.findViewById<View>(R.id.fishing_loop).setOnClickListener { begin(null, loop = true) }
        view.findViewById<View>(R.id.fishing_start).setOnClickListener {
            if (job == null) begin(null) else stop()
        }
        render()
    }

    fun unbind() {
        stop()
        panel = null
    }

    fun stop() {
        if (Looper.myLooper() != main.looper) {
            main.post { stop() }
            return
        }
        val active = job ?: return
        active.cancelled = true
        removeGuide()
        if (active.worker == null) finish(active, "已取消标记")
        else {
            active.worker?.interrupt()
            message = "正在停止…"
            render()
        }
    }

    private fun render() {
        val view = panel ?: return
        val running = job != null
        view.findViewById<View>(R.id.fishing_loop).isVisible = !running
        val marks = view.findViewById<LinearLayout>(R.id.fishing_marks)
        if (running) marks.isVisible = false
        view.findViewById<TextView>(R.id.fishing_start).setText(if (running) R.string.fishing_stop else R.string.fishing_single)
        view.findViewById<TextView>(R.id.fishing_status).text = message
        if (!running) for (mark in Mark.entries) {
            marks.findViewWithTag<TextView>(mark).text = view.context.getString(
                if (profile?.has(mark) == true) R.string.fishing_relearn else R.string.fishing_learn, mark.label,
            )
        }
        overlay.showFishing(running, message)
    }

    private fun notifyUser(text: String) {
        message = text
        render()
        panel?.let { Toast.makeText(it.context, text, Toast.LENGTH_SHORT).show() }
    }

    private fun begin(mark: Mark?, loop: Boolean = false) {
        val view = panel ?: return
        if (job != null || !overlay.canStartFishing()) return
        if (Build.VERSION.SDK_INT < 26) return notifyUser("钓鱼需要 Android 8.0 以上")
        val size = capture.capturedSize()
        if (!settings.get().screenShareEnabled || size == null || !capture.isRunning()) return notifyUser("请先共享整个屏幕")
        if (size.first <= size.second || overlay.screenSize() != size) return notifyUser("请横屏并共享整个屏幕")
        if (!Input.isConnected()) return notifyUser("请先开启无障碍")
        val config = profile?.takeIf { it.size == size } ?: FishingProfile(size).also { profile = it }
        if (mark == null) Mark.entries.firstOrNull { it.required(loop) && !config.has(it) }?.let {
            return notifyUser("请先标记${it.label}")
        }
        val active = Job(config, view, loop)
        if (!active.interactive() || !runCatching { Input.confirmGameForeground() }.getOrDefault(false)) {
            return notifyUser("请开启使用情况访问，并回到原神")
        }
        if (!TaskGate.tryAcquire(active)) return notifyUser("请先停止烹饪、定位或路线任务")
        job = active
        try {
            message = if (mark == null) "点悬浮球停止钓鱼" else "请点${mark.label}中心"
            render()
            overlay.collapseForFishing()
            if (mark == null) launch(active, null, null) else showGuide(view, active, mark)
        } catch (_: Exception) {
            removeGuide()
            finish(active, "钓鱼启动失败")
        }
    }

    @RequiresApi(26)
    private fun showGuide(view: View, active: Job, mark: Mark) {
        val context = view.context
        val layer = object : FrameLayout(context) {
            private var single = false
            private var point: Point? = null
            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> single = true
                    MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> single = false
                    MotionEvent.ACTION_UP -> if (single) {
                        single = false
                        point = Point(event.rawX.toInt(), event.rawY.toInt())
                        performClick()
                    }
                }
                return true
            }
            override fun performClick(): Boolean {
                super.performClick()
                val spot = point ?: return false
                point = null
                if (guide !== this) return false
                removeGuide()
                launch(active, mark, spot)
                return true
            }
        }
        val seconds = if (mark == Mark.Lift) 45 else 15
        layer.addView(TextView(context).apply {
            text = context.getString(R.string.fishing_tip, mark.label, seconds)
            setBackgroundColor(0xdf202632.toInt())
            setTextColor(Color.WHITE)
            setPadding(32, 24, 32, 24)
            setOnClickListener { stop() }
        }, FrameLayout.LayoutParams(-2, -2, (if (mark == Mark.Dialog) Gravity.BOTTOM else Gravity.TOP) or Gravity.CENTER_HORIZONTAL))
        context.getSystemService(WindowManager::class.java).addView(layer, WindowManager.LayoutParams(
            -1, -1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ))
        guide = layer
        main.postDelayed(timeout, seconds * 1000L)
        main.postDelayed(watchGuide, 750)
    }

    private fun removeGuide() {
        main.removeCallbacks(timeout)
        main.removeCallbacks(watchGuide)
        val layer = guide ?: return
        guide = null
        if (layer.isAttachedToWindow) layer.context.getSystemService(WindowManager::class.java).removeViewImmediate(layer)
    }

    private fun checkJob(active: Job) {
        if (active.cancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
        check(settings.get().screenShareEnabled && capture.isRunning() && capture.capturedSize() == active.profile.size) {
            "共享中断或尺寸改变"
        }
        check(overlay.screenSize() == active.profile.size) { "屏幕尺寸改变" }
        check(active.interactive()) { "屏幕已锁定" }
    }

    private fun launch(active: Job, mark: Mark?, spot: Point?) {
        val worker = Thread({
            var outcome = "钓鱼中断"
            try {
                Thread.sleep(320)
                checkJob(active)
                check(Input.confirmGameForeground()) { "请保持原神在前台" }
                capture.discardLatestImages()
                outcome = if (mark == null) runSession(active) else {
                    val start = elapsedRealtime()
                    var captured = capture.acquireLatestBgr(freshOnly = true)
                    while (captured == null && elapsedRealtime() - start < 1200) {
                        Thread.sleep(16)
                        captured = capture.acquireLatestBgr(freshOnly = true)
                    }
                    val frame = captured ?: error("未获得新画面")
                    try {
                        checkJob(active)
                        check(Input.confirmGameForeground()) { "无法确认游戏前台" }
                        active.profile.learn(mark, checkNotNull(spot), frame.bgr)
                    } finally {
                        frame.bgr.release()
                    }
                    "已标记${mark.label}"
                }
            } catch (_: InterruptedException) {
                outcome = "已停止钓鱼"
            } catch (e: Exception) {
                outcome = e.message ?: "钓鱼中断"
            } catch (_: LinkageError) {
                outcome = "图像识别组件加载失败"
            } finally {
                main.post { finish(active, outcome) }
            }
        }, "FishingWorker")
        active.worker = worker
        try {
            worker.start()
        } catch (_: Exception) {
            finish(active, "钓鱼线程启动失败")
        }
    }

    private fun runSession(active: Job): String {
        var lastCheck = elapsedRealtime()
        return FishingRunner(
            active.profile, OcrFactory.default, { capture.acquireLatestBgr(freshOnly = true) }, ::elapsedRealtime,
            checkReady = {
                checkJob(active)
                if (elapsedRealtime() - lastCheck >= 250) {
                    check(Input.confirmGameForeground()) { "原神离开前台" }
                    lastCheck = elapsedRealtime()
                }
            },
            send = { action, deadline -> dispatch(active, action, deadline) },
            clear = { Input.releaseAllTouchesAndWait(1500) },
            status = { text -> main.post {
                if (job === active && !active.cancelled) {
                    message = text
                    render()
                }
            } },
        ).run(active.loop)
    }

    private fun dispatch(active: Job, action: Action, deadline: Long): Boolean {
        if (action == Action.Release) return Input.buttonUp("fishing")
        val p = when (action) {
            is Action.Tap -> action.point
            is Action.Hold -> action.point
            else -> return false
        }
        if (!Input.confirmGameForeground()) return false
        val task = FutureTask {
            val size = active.profile.size
            if (job !== active || active.cancelled || !active.interactive() || !settings.get().screenShareEnabled ||
                capture.capturedSize() != size || !overlay.canTapFishing(size, p.x, p.y) || elapsedRealtime() >= deadline
            ) false else if (action is Action.Hold) Input.buttonDown("fishing", p.x, p.y, deadline)
            else Input.click(p.x, p.y, 60, deadline)
        }
        if (!main.post(task)) return false
        return try {
            task.get((deadline - elapsedRealtime()).coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } finally {
            task.cancel(false)
        }
    }

    private fun finish(active: Job, result: String) {
        if (job !== active) return
        job = null
        TaskGate.release(active)
        notifyUser(result)
        overlay.log("钓鱼 · $result")
    }
}
