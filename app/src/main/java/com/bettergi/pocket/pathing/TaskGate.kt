package com.bettergi.pocket.pathing

/** 地图定位、路线、烹饪和钓鱼竞争同一个取帧与触控权限。只允许持有者释放。 */
object TaskGate {
    private var owner: Any? = null

    // 即使短任务在一帧识别或主线程排队期间已结束，旧画面上的点击也不能补发。
    class Realtime internal constructor() {
        fun isCurrent() = realtime === this
    }

    @Volatile var realtime: Realtime? = Realtime()
        private set
    val exclusiveRunning get() = realtime == null

    @Synchronized fun tryAcquire(token: Any): Boolean {
        if (owner != null) return false
        realtime = null
        owner = token
        return true
    }

    @Synchronized fun release(token: Any): Boolean {
        if (owner !== token) return false
        owner = null
        realtime = Realtime()
        return true
    }
}
