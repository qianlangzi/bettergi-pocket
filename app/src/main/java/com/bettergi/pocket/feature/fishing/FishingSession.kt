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
    data class Ready(val cast: Point) : ViewState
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
internal class FishingSession(start: Long) {
    enum class Phase(val title: String, val limit: Long) {
        Search("识别钓鱼界面", 8_000), Cast("确认抛竿", 5_000),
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
        if (phase != Phase.Search && time - lastSeen >= 3_000) return finish("钓鱼界面消失")
        when (phase) {
            Phase.Search, Phase.Cast -> if (stable) {
                if (phase == Phase.Search && state is ViewState.Ready) {
                    enter(Phase.Cast, time)
                    return Action.Tap(state.cast)
                }
                if (state is ViewState.Waiting) enter(Phase.Wait, time)
            }
            Phase.Wait -> {
                if (state is ViewState.Bite) {
                    button = state.lift
                    enter(Phase.Hook, time)
                    return Action.Tap(state.lift)
                }
                if (stable && state is ViewState.Ready) return finish("已返回待抛竿界面")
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
                    if (stable && state is ViewState.Ready) return finish("本轮结束")
                    if (phase == Phase.Fight && time - lastGauge > 2000) return finish("拉条消失")
                }
            }
            Phase.Reel -> if (stable && state is ViewState.Ready) return finish("超时已收竿")
            Phase.Done -> Unit
        }
        return null
    }
}
