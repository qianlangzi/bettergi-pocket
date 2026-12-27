package com.bettergi.pocket.feature.fishing

internal data class Point(val x: Int, val y: Int)

internal data class Gauge(val cursor: Int, val left: Int, val right: Int) {
    // 中线附近维持原状态，避免小幅识别抖动触发频繁续接。
    fun shouldHold(held: Boolean): Boolean {
        val margin = (right - left) / 14
        return cursor < (left + right) / 2 + if (held) margin else -margin
    }
}

internal sealed interface ViewState {
    data object Unknown : ViewState
    data class Ready(val cast: Point, val menu: Point? = null) : ViewState
    data class Baits(val primary: Point?, val backup: Point?, val confirm: Point?) : ViewState
    data class Waiting(val rod: Point) : ViewState
    data class Bite(val lift: Point) : ViewState
    data class Fight(val gauge: Gauge) : ViewState
}

internal sealed interface Action {
    data class Tap(val point: Point) : Action
    data class Hold(val point: Point) : Action
    data object Release : Action
    data class Finish(val reason: String) : Action
}

/** 所有动作由当前识别结果驱动，超时不盲点。执行器在结束、取消或异常时统一抬手。 */
internal class FishingSession(
    start: Long,
    private val loop: Boolean = false,
    private val hasBackup: Boolean = false,
) {
    enum class Phase(val title: String, val limit: Long) {
        Search("识别钓鱼界面", 8_000), Cast("确认抛竿", 5_000),
        Choose("检查鱼饵列表", 5_000), Confirm("核对换饵面板", 5_000),
        Return("等待换饵面板关闭", 6_000), Recover("等待抛竿界面", 10_000),
        Wait("等待咬钩", 35_000), Hook("已提竿，等待拉条", 5_000),
        Fight("拉条中", 90_000), Reel("确认收竿", 6_000), Done("已停止", 0)
    }

    var phase = Phase.Search
        private set
    private var since = start
    private var lastSeen = start
    private var lastReading = -1L
    private var previous: ViewState = ViewState.Unknown
    private var held = false
    private var button: Point? = null
    private var lastGauge = start
    private var casts = 0
    private var dryRounds = 0
    private var usingBackup = false
    private var chosen: Point? = null

    val title get() = if (loop) "定点 $casts/$MAX_CASTS · ${phase.title}" else phase.title

    private fun cast(state: ViewState.Ready, time: Long): Action {
        casts++
        enter(Phase.Cast, time)
        return Action.Tap(state.cast)
    }

    private fun openMenu(state: ViewState.Ready, time: Long): Action {
        val menu = state.menu ?: return finish("未识别到换饵键")
        enter(Phase.Choose, time)
        return Action.Tap(menu)
    }

    private fun recover(time: Long, reason: String): Action? {
        if (!loop) return finish(reason)
        dryRounds = if (phase == Phase.Fight) 0 else dryRounds + 1
        enter(Phase.Recover, time)
        return null
    }

    private companion object { const val MAX_CASTS = 10 }

    private fun enter(next: Phase, time: Long) {
        phase = next
        since = time
        previous = ViewState.Unknown
    }

    private fun finish(reason: String): Action.Finish {
        phase = Phase.Done
        return Action.Finish(reason)
    }

    fun advance(time: Long, state: ViewState): Action? {
        if (phase == Phase.Done || time <= lastReading) return null
        val stable = state == previous && time - lastReading <= 700
        previous = state
        lastReading = time
        if (state != ViewState.Unknown) lastSeen = time
        if (time - since >= phase.limit) {
            if (phase == Phase.Wait && state is ViewState.Waiting && stable) {
                enter(Phase.Reel, time)
                return Action.Tap(state.rod)
            }
            return finish("${phase.title}超时")
        }
        if (phase != Phase.Search && phase != Phase.Recover && time - lastSeen >= 3_000) return finish("钓鱼界面消失")
        when (phase) {
            Phase.Search, Phase.Cast -> if (stable) {
                if (phase == Phase.Search && state is ViewState.Ready) {
                    return if (loop) openMenu(state, time) else cast(state, time)
                }
                if (state is ViewState.Waiting && (!loop || phase == Phase.Cast)) enter(Phase.Wait, time)
            }
            Phase.Choose -> if (stable && state is ViewState.Baits && time - since >= 500) {
                val target = if (usingBackup) state.backup else state.primary
                if (target != null) {
                    chosen = target
                    enter(Phase.Confirm, time)
                    return Action.Tap(target)
                }
            }
            Phase.Confirm -> if (stable && state is ViewState.Baits && time - since >= 700) {
                val target = if (usingBackup) state.backup else state.primary
                if (target == chosen && target != null && state.confirm != null) {
                    enter(Phase.Return, time)
                    return Action.Tap(state.confirm)
                }
            }
            Phase.Return -> if (stable && state is ViewState.Ready && time - since >= 600) return cast(state, time)
            Phase.Recover -> if (stable && state is ViewState.Ready && time - since >= 1200) {
                if (casts >= MAX_CASTS) return finish("达到 $MAX_CASTS 竿上限")
                if (dryRounds >= 2) return finish("连续两轮未进入拉条，已停止")
                if (dryRounds > 0 && hasBackup) {
                    usingBackup = !usingBackup
                    return openMenu(state, time)
                }
                return cast(state, time)
            }
            Phase.Wait -> {
                if (state is ViewState.Bite) {
                    button = state.lift
                    enter(Phase.Hook, time)
                    return Action.Tap(state.lift)
                }
                if (stable && state is ViewState.Ready) return recover(time, "已返回待抛竿界面")
            }
            Phase.Hook, Phase.Fight -> {
                if (state is ViewState.Fight) {
                    if (phase == Phase.Hook) enter(Phase.Fight, time)
                    lastGauge = time
                    val next = state.gauge.shouldHold(held)
                    if (next != held) {
                        held = next
                        return if (held) Action.Hold(checkNotNull(button)) else Action.Release
                    }
                } else {
                    if (held) {
                        held = false
                        return Action.Release
                    }
                    if (stable && state is ViewState.Ready) return recover(time, "本轮结束")
                    if (phase == Phase.Fight && time - lastGauge > 2000) return recover(time, "拉条消失")
                }
            }
            Phase.Reel -> if (stable && state is ViewState.Ready) return recover(time, "超时已收竿")
            Phase.Done -> Unit
        }
        return null
    }
}
