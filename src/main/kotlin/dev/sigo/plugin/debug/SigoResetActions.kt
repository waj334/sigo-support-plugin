package dev.sigo.plugin.debug

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager

/**
 * Resets the target of a SiGo debug session through its GDB server, without
 * building or programming it. Shown only for SiGo sessions.
 */
abstract class SigoResetAction(private val halt: Boolean) : DumbAwareAction() {
    // The debugger's toolbar doesn't always put the session in the data
    // context (2025.3 and later build it from a frontend proxy): then the
    // session is the one selected in the Debug tool window.
    private fun session(e: AnActionEvent): XDebugSession? =
        e.getData(XDebugSession.DATA_KEY)
            ?: e.project?.takeUnless { it.isDisposed }?.let { XDebuggerManager.getInstance(it).currentSession }

    private fun process(e: AnActionEvent): SigoDebugProcess? =
        session(e)?.takeIf { !it.isStopped }?.debugProcess as? SigoDebugProcess

    override fun update(e: AnActionEvent) {
        val sigo = session(e)?.debugProcess is SigoDebugProcess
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
