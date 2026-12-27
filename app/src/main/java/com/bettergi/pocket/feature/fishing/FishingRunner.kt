package com.bettergi.pocket.feature.fishing

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.recognition.ocr.IOcrService

/** 生产和回放共用入口。只处理新帧。任何退出路径都等待抬手后才返回。 */
internal class FishingRunner(
    private val profile: FishingProfile,
    ocr: IOcrService,
    private val frame: () -> CapturedBgrFrame?,
    private val now: () -> Long,
    private val checkReady: () -> Unit,
    private val send: (Action, Long) -> Boolean,
    private val clear: () -> Boolean,
    private val status: (String) -> Unit,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val vision = FishingVision(profile, ocr)

    fun run(loop: Boolean = false): String {
        try {
            checkReady()
            check(clear()) { "初始触点释放未确认" }
            val session = FishingSession(now(), loop, profile.has(Mark.Backup))
            var sequence = -1L
            var last = now()
            status(session.title)
            while (true) {
                checkReady()
                val start = now()
                val captured = frame()
                if (captured == null) {
                    if (start - last > 450) return "截屏中断"
                    pause(10)
                    continue
                }
                val before = session.phase
                val action = try {
                    check(captured.sequence > sequence && profile.fits(captured.bgr)) { "画面已切换或尺寸改变" }
                    sequence = captured.sequence
                    last = start
                    session.advance(start, vision.read(captured.bgr, before, start))
                } finally {
                    captured.bgr.release()
                }
                checkReady()
                if (action is Action.Finish) return action.reason
                if (action != null) {
                    val deadline = start + if (action is Action.Hold) 200 else 500
                    check(now() < deadline && send(action, deadline)) { "动作超时、落点被遮挡或触控未成功" }
                }
                if (session.phase != before) status(session.title)
                pause(if (session.phase == FishingSession.Phase.Fight) 32 else 80)
            }
        } finally {
            Thread.interrupted()
            check(clear()) { "触点释放未确认，请检查无障碍" }
        }
    }
}
