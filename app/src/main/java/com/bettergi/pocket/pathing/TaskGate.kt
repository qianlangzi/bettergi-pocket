package com.bettergi.pocket.pathing

import java.util.concurrent.atomic.AtomicReference

/** 地图定位、路线、烹饪和钓鱼竞争同一个取帧与触控权限。只允许持有者释放。 */
object TaskGate {
    private val owner = AtomicReference<Any?>()
    val exclusiveRunning: Boolean get() = owner.get() != null

    fun tryAcquire(token: Any): Boolean = owner.compareAndSet(null, token)
    fun release(token: Any): Boolean = owner.compareAndSet(token, null)
}
