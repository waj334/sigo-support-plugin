package dev.sigo.plugin.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.run.SigoRunConfiguration
import dev.sigo.plugin.run.SigoRunKind

/**
 * Debugs what the board runs: the selected SiGo Debug or Flash
 * configuration's target, attached with the image sigoc last programmed to
 * it, without building or programming. Shown beside Run and Debug while a
 * SiGo configuration is selected.
 */
class SigoAttachAction : DumbAwareAction() {
    private fun selected(e: AnActionEvent) =
        e.project?.takeUnless { it.isDisposed }?.let { RunManager.getInstance(it).selectedConfiguration }
            ?.takeIf { (it.configuration as? SigoRunConfiguration)?.kind.let { k -> k == SigoRunKind.DEBUG || k == SigoRunKind.FLASH } }

    override fun update(e: AnActionEvent) {
        val sigo = selected(e) != null
        e.presentation.isVisible = sigo
        e.presentation.isEnabled = sigo
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val settings = selected(e) ?: return
        val executor = DefaultDebugExecutor.getDebugExecutorInstance()
        val runner = ProgramRunner.findRunnerById("SigoDebugRunner") ?: return
        try {
            val environment = ExecutionEnvironmentBuilder.create(executor, settings).runner(runner).build()
            environment.putUserData(SigoDebugRunner.ATTACH_LAST, true)
            ProgramRunnerUtil.executeConfiguration(environment, false, true)
        } catch (ex: ExecutionException) {
            SigoNotifications.error(project, ex.message.orEmpty())
        }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
