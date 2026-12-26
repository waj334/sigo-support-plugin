package dev.sigo.plugin.project

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.Computable
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.project.wizard.SigoProjectCreator
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.settings.ToolchainMode
import dev.sigo.plugin.target.SigoTarget
import dev.sigo.plugin.toolchain.SigoToolchainManager

/**
 * On project open: refreshes a configured SiGo project (restaging a stale
 * SDK, rewriting the tags), and offers to configure a detected one; then
 * [SigoProjectWatcher] watches for the project becoming one later.
 */
class SigoStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        // The New Project wizard configures the projects it creates.
        if (SigoProjectCreator.isNew(project)) {
            SigoProjectCreator.setUpIfNew(project)
            project.service<SigoProjectWatcher>().start(sigo = false)
            return
        }
        val sigo = SigoProjectDetector.isSigoProject(project)
        if (sigo) {
            activate(project)
            project.service<SigoEditorContextManager>().syncCurrentEditor()
        }
        if (sigo || SigoSettings.getInstance().toolchainMode == ToolchainMode.MANAGED) {
            SigoToolchainManager.getInstance().checkForUpdatesInBackground(project)
        }
        project.service<SigoProjectWatcher>().start(sigo)
    }

    internal fun activate(project: Project) {
        val service = SigoProjectService.getInstance(project)
        val initialTarget = if (service.sdkMode == SdkMode.AUTO) {
            focusedTarget(project, service) ?: service.activeTarget ?: service.defaultTarget()
        } else {
            service.activeTarget ?: service.defaultTarget()
        }
        when {
            service.isConfigured -> service.configure(target = initialTarget, quiet = true)
            SigoSettings.getInstance().autoConfigure -> service.configure(target = initialTarget)
            !service.declined -> offerConfiguration(project)
        }
    }

    private fun focusedTarget(project: Project, service: SigoProjectService): SigoTarget? =
        ApplicationManager.getApplication().runReadAction(Computable {
            val file = FileEditorManager.getInstance(project).selectedFiles.firstOrNull() ?: return@Computable null
            val ctx = SigoFileClassifier.classifyWithTarget(file, service.state.sdkRoot, service.resolveHostGoRoot())
            ctx?.targetFile?.let { SigoTarget(configFile = it.toString()) }
        })

    private fun offerConfiguration(project: Project) {
        SigoNotifications.create(SigoBundle.message("detect.message"), NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimpleExpiring(SigoBundle.message("detect.configure")) {
                SigoProjectService.getInstance(project).configure()
            })
            .addAction(NotificationAction.createSimpleExpiring(SigoBundle.message("detect.dismiss")) {
                SigoProjectService.getInstance(project).declined = true
            })
            .notify(project)
    }
}
