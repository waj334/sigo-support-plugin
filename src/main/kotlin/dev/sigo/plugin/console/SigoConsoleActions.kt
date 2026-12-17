package dev.sigo.plugin.console

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.project.SigoProjectDetector

/** The SiGo Console tool window's "+" action: open a serial port. */
class SigoOpenPortAction : DumbAwareAction(SigoBundle.message("console.open"), null, AllIcons.General.Add) {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        SigoConsoleDialogs.chooseAndOpen(project, e.inputEvent?.component as? javax.swing.JComponent)
    }
}

/** Tools | Open SiGo Serial Console. */
class SigoOpenConsoleAction : DumbAwareAction() {
    override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null && SigoProjectDetector.isSigoProject(project)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        SigoConsoleDialogs.chooseAndOpen(project)
    }
}
