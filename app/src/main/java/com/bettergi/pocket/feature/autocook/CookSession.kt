package com.bettergi.pocket.feature.autocook

import kotlin.math.abs

/** 一个实例只对应一次明确启动。仅消费新帧，所有时间均为单调毫秒。 */
internal class CookSession(private val limit: Int, start: Long) {
    init { require(limit == 1 || limit == 3) }

    var locked: CookTarget? = null
        private set
    var tapWindowMs = 0L
        private set
    var taps = 0
        private set
    var finished: String? = null
        private set

    private var deadline = start + WAIT_MS
    private var waitingForExit = false
    private var absentSince: Long? = null
    private var absentFrames = 0
    private var previous: CookReading? = null
    private var lastSeen = start
    private var stable = 0
    private var approach = 0

    fun checkTime(now: Long) {
        if (finished != null) return
        if (now >= deadline) finished = if (waitingForExit) "未确认本轮结束" else "等待烹饪超时"
        else if (locked != null && now - lastSeen > MAX_GAP_MS) finished = "烹饪识别中断"
    }

    /** 返回已识别的停止键。调用者派发失败必须结束整个任务，不重试。 */
    fun next(now: Long, reading: CookReading?, buttonVisible: Boolean): CookTarget? {
        checkTime(now)
        if (finished != null) return null
        if (waitingForExit) {
            if (buttonVisible || reading != null) {
                absentSince = null
                absentFrames = 0
            } else {
                val since = absentSince ?: now
                absentSince = since
                absentFrames++
                if (absentFrames >= 3 && now - since >= 450) {
                    waitingForExit = false
                    deadline = now + WAIT_MS
                }
            }
            return null
        }
        if (reading == null || !buttonVisible) {
            if (locked != null && !buttonVisible) finished = "停止键已消失"
            if (locked == null) resetTracking()
            return null
        }
        val target = reading.target
        val prev = previous
        if (prev == null || !prev.target.sameZone(target) || now - lastSeen > MAX_GAP_MS) {
            if (locked != null) {
                finished = "烹饪区发生变化"
                return null
            }
            resetTracking()
            previous = reading
            lastSeen = now
            stable = 1
            return null
        }
        val dt = now - lastSeen
        if (dt <= 0) return null
        val dx = reading.cursor - prev.cursor
        if (abs(dx) > dt * .85 + 4) {
            finished = "游标跳变"
            return null
        }
        previous = reading
        lastSeen = now
        stable++
        val outside = prev.cursor !in target.left..target.right && reading.cursor !in target.left..target.right
        val toward = (target.center - prev.cursor) * dx > 0
        if (dx != 0) approach = if (toward) approach + 1 else 0
        if (locked == null && stable >= 3 && outside && !reading.covered && approach >= 1) {
            locked = target
        }
        val zone = locked ?: return null
        // 同时要求稳定区间、连续接近、当前帧实际覆盖和仍有停下的时间。
        if (!reading.covered || approach < 2 || !toward || reading.cursor !in zone.left..zone.right) return null
        val remaining = if (dx > 0) zone.right - reading.cursor else reading.cursor - zone.left
        if (remaining * dt < abs(dx) * 20) {
            finished = "剩余时机不足，已跳过"
            return null
        }
        tapWindowMs = (remaining * dt / abs(dx)).coerceAtMost(70L)
        taps++
        resetTracking()
        if (taps >= limit) finished = "已发送停止点击（$taps 次），请检查结果"
        else {
            waitingForExit = true
            absentSince = null
            absentFrames = 0
            deadline = now + 4_000
        }
        return zone
    }

    private fun resetTracking() {
        locked = null
        previous = null
        stable = 0
        approach = 0
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val MAX_GAP_MS = 150L
    }
}
