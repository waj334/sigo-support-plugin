package dev.sigo.plugin.console

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import dev.sigo.plugin.SigoBundle

/** A console tab: the console, with restart, stop, settings and clear on its toolbar. */
class SigoConsolePanel(project: Project, private val session: SigoSerialConsoleService.Session) :
    SimpleToolWindowPanel(false, true) {

    init {
        setContent(session.console.component)
        val group = DefaultActionGroup(
            object : DumbAwareAction(SigoBundle.message("console.restart"), null, AllIcons.Actions.Restart) {
                override fun actionPerformed(e: AnActionEvent) = session.restart()
            },
            object : DumbAwareAction(SigoBundle.message("console.stop"), null, AllIcons.Actions.Suspend) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = session.isRunning
                }
                override fun actionPerformed(e: AnActionEvent) = session.stop(SigoBundle.message("console.stopped"))
            },
            object : DumbAwareAction(SigoBundle.message("console.settings"), null, AllIcons.General.Settings) {
                override fun actionPerformed(e: AnActionEvent) {
                    SigoConsoleDialogs.editSpec(project, session.spec)?.let { session.restart(it) }
                }
            },
            object : DumbAwareAction(SigoBundle.message("console.clear"), null, AllIcons.Actions.GC) {
                override fun actionPerformed(e: AnActionEvent) = session.clear()
            },
            *consoleExportActions(project, session.console),
        )
        val toolbar = ActionManager.getInstance().createActionToolbar("SigoConsole", group, false)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
    }
}
