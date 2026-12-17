package dev.sigo.plugin

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import dev.sigo.plugin.build.SigoBuildService
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.settings.SigoConfigurable

/** Tools | Configure SiGo Project: stage the SDK and apply the active target. */
class SigoConfigureAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        SigoProjectService.getInstance(project).configure(quiet = false)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

class SigoOpenSettingsAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        ShowSettingsUtil.getInstance().showSettingsDialog(e.project, SigoConfigurable::class.java)
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

/** Build | Build SiGo Target: `sigoc build --json` for the active target, in the Build tool window. */
class SigoBuildAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        SigoBuildService.getInstance(project).build(showInBuildView = true)
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible = project != null && SigoProjectService.getInstance(project).isConfigured
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
