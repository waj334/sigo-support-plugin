package dev.sigo.plugin.debug

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.impl.ui.tree.actions.XDebuggerTreeActionBase
import dev.sigo.plugin.SigoBundle

/**
 * Show in Memory View, in the debugger's variables menu: a memory view
 * shows the selected variable's bytes. With one memory view it acts at
 * once; with more, a submenu picks the view.
 */
class SigoShowInMemoryAction : ActionGroup(), DumbAware {
    private class Target(val process: SigoDebugProcess, val value: SigoDebugProcess.Value)

    private fun target(e: AnActionEvent): Target? {
        val value = XDebuggerTreeActionBase.getSelectedNode(e.dataContext)?.valueContainer as? SigoDebugProcess.Value ?: return null
        if (value.path == null) return null
        val session = e.getData(XDebugSession.DATA_KEY)
            ?: e.project?.takeUnless { it.isDisposed }?.let { XDebuggerManager.getInstance(it).currentSession }
        val process = session?.takeIf { !it.isStopped }?.debugProcess as? SigoDebugProcess ?: return null
        return Target(process, value)
    }

    override fun update(e: AnActionEvent) {
        val target = target(e)
        e.presentation.isVisible = target != null && target.process.memoryViews.isNotEmpty()
    }

    // The group itself is never drawn: its one child is the action, or the
    // submenu of views when there is more than one.
    override fun getChildren(e: AnActionEvent?): Array<AnAction> {
        val target = e?.let { target(it) } ?: return AnAction.EMPTY_ARRAY
        val views = target.process.memoryViews
        val text = SigoBundle.message("action.Sigo.ShowInMemory.text")
        fun show(text: String, view: Int) = object : DumbAwareAction(text) {
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = target.process.session.isSuspended
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) = target.process.showInMemory(target.value, view)
        }
        return when (views.size) {
            0 -> AnAction.EMPTY_ARRAY
            1 -> arrayOf(show(text, views.single()))
            else -> arrayOf(DefaultActionGroup(text, views.map { show(SigoBundle.message("debug.memory.view", it), it) }).apply { isPopup = true })
        }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
}
