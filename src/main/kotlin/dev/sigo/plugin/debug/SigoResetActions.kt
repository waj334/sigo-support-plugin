package dev.sigo.plugin.debug

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.xdebugger.XDebugSession

/**
 * Resets the target of a SiGo debug session through its GDB server, without
 * building or programming it. Shown only for SiGo sessions.
 */
abstract class SigoResetAction(private val halt: Boolean) : DumbAwareAction() {
    private fun process(e: AnActionEvent): SigoDebugProcess? =
        e.getData(XDebugSession.DATA_KEY)?.takeIf { !it.isStopped }?.debugProcess as? SigoDebugProcess

    override fun update(e: AnActionEvent) {
        val sigo = e.getData(XDebugSession.DATA_KEY)?.debugProcess is SigoDebugProcess
        e.presentation.isVisible = sigo
        e.presentation.isEnabled = sigo && process(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        process(e)?.resetTarget(halt)
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

class SigoResetTargetAction : SigoResetAction(halt = false)

class SigoResetAndHaltAction : SigoResetAction(halt = true)
