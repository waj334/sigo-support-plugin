package dev.sigo.plugin.debug

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import java.awt.datatransfer.StringSelection

/** The SiGo debug session of an action's context (see [SigoResetAction]). */
internal fun sigoSession(e: AnActionEvent): XDebugSession? =
    (e.getData(XDebugSession.DATA_KEY)
        ?: e.project?.takeUnless { it.isDisposed }?.let { XDebuggerManager.getInstance(it).currentSession })
        ?.takeIf { it.debugProcess is SigoDebugProcess }

/**
 * Hands run control to the AI agent in a session shared through the sigoc
 * daemon, without resuming the target: the user's pause or step holds
 * control until they continue or use this. Shown only in shared sessions.
 */
class SigoHandControlAction : DumbAwareAction(AllIcons.Actions.Forward) {
    override fun update(e: AnActionEvent) {
        val process = sigoSession(e)?.takeIf { !it.isStopped }?.debugProcess as? SigoDebugProcess
        e.presentation.isVisible = process?.shared == true
        e.presentation.isEnabled = process?.controller == "ide"
    }

    override fun actionPerformed(e: AnActionEvent) {
        (sigoSession(e)?.debugProcess as? SigoDebugProcess)?.handControlToAgent()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

/**
 * Copies the current stop (its reason, the decoded panic or fault, the
 * stopped goroutine's stack) to give an AI agent, which can then inspect it
 * itself in a shared session.
 */
class SigoAskAgentAction : DumbAwareAction(AllIcons.Actions.Copy) {
    override fun update(e: AnActionEvent) {
        val session = sigoSession(e)
        e.presentation.isVisible = session != null
        e.presentation.isEnabled = session != null && !session.isStopped && session.isSuspended
    }

    override fun actionPerformed(e: AnActionEvent) {
        val session = sigoSession(e) ?: return
        val process = session.debugProcess as? SigoDebugProcess ?: return
        process.stopSummary().thenAccept { text ->
            ApplicationManager.getApplication().invokeLater {
                CopyPasteManager.getInstance().setContents(StringSelection(text))
                SigoNotifications.info(session.project, SigoBundle.message("debug.ask.copied"))
            }
        }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
