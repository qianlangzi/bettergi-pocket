package com.bettergi.pocket.input

import com.bettergi.pocket.pathing.TaskGate

sealed interface AutomationAction

data class ClickAction(
    val x: Int,
    val y: Int,
    val durationMs: Long = 50L,
) : AutomationAction

interface AutomationController {
    fun execute(action: AutomationAction, window: TaskGate.Realtime)
}

object NoOpAutomationController : AutomationController {
    override fun execute(action: AutomationAction, window: TaskGate.Realtime) = Unit
}

interface ActionEmitter {
    fun emit(action: AutomationAction)
}
