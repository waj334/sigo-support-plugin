package dev.sigo.plugin.vcs

import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.checkin.CheckinHandler
import com.intellij.openapi.vcs.checkin.CheckinHandlerFactory
import com.intellij.openapi.vcs.ui.RefreshableOnComponent
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.NonFocusableCheckBox
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoFileClassifier
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Adds a **"Run sigoc fmt"** checkbox to the VCS Commit Checks panel (alongside
 * GoLand's built-in "Go fmt"). When enabled, formats modified SiGo `.go` files
 * in place with `sigoc fmt -w` before the commit proceeds.
 */
class SigoFmtCheckinHandlerFactory : CheckinHandlerFactory() {
    override fun createHandler(panel: CheckinProjectPanel, commitContext: CommitContext): CheckinHandler =
        SigoFmtCheckinHandler(panel)

    companion object {
        private val LOG = logger<SigoFmtCheckinHandlerFactory>()

        internal fun selectSigoGoFiles(project: Project, files: Collection<VirtualFile>): List<VirtualFile> {
            val svc = SigoProjectService.getInstance(project)
            val sdkRoot = svc.state.sdkRoot
            val hostGoRoot = svc.resolveHostGoRoot()
            return files.filter { vf ->
                if (!vf.isValid || vf.isDirectory || !vf.name.endsWith(".go", ignoreCase = true)) {
                    return@filter false
                }
                when (SigoFileClassifier.classify(vf, sdkRoot, hostGoRoot)) {
                    SdkContext.SIGO -> true
                    SdkContext.HOST -> false
                    null -> svc.isConfigured
                }
            }
        }
    }

    private class SigoFmtCheckinHandler(private val panel: CheckinProjectPanel) : CheckinHandler() {
        private var enabled: Boolean = SigoSettings.getInstance().runSigocFmtOnCommit

        override fun getBeforeCheckinConfigurationPanel(): RefreshableOnComponent {
            val checkBox = NonFocusableCheckBox(SigoBundle.message("vcs.commit.check.sigoc.fmt")).apply {
                isSelected = enabled
            }
            return object : RefreshableOnComponent {
                override fun getComponent(): JComponent = JPanel(BorderLayout()).apply {
                    add(checkBox, BorderLayout.WEST)
                }

                override fun saveState() {
                    enabled = checkBox.isSelected
                    SigoSettings.getInstance().runSigocFmtOnCommit = enabled
                }

                override fun restoreState() {
                    enabled = SigoSettings.getInstance().runSigocFmtOnCommit
                    checkBox.isSelected = enabled
                }
            }
        }

        override fun beforeCheckin(): ReturnResult {
            if (!enabled) return ReturnResult.COMMIT
            val project = panel.project
            val goFiles = selectSigoGoFiles(project, panel.virtualFiles)
            if (goFiles.isEmpty()) return ReturnResult.COMMIT
            if (Sigoc.locate() == null) return ReturnResult.COMMIT

            FileDocumentManager.getInstance().saveAllDocuments()
            val paths = goFiles.mapNotNull { runCatching { it.toNioPath().toString() }.getOrNull() }
            if (paths.isEmpty()) return ReturnResult.COMMIT

            val workDir = SigoProjectService.getInstance(project).projectDir
            var failureMessage: String? = null
            val completed = ProgressManager.getInstance().runProcessWithProgressSynchronously(
                {
                    try {
                        val cmd = Sigoc.commandLine(workDir, "fmt", "-w", *paths.toTypedArray())
                        val output = CapturingProcessHandler(cmd).runProcess(60_000)
                        if (output.isTimeout) {
                            failureMessage = "timed out"
                        } else if (output.exitCode != 0) {
                            failureMessage = output.stderr.trim()
                                .ifEmpty { output.stdout.trim() }
                                .ifEmpty { "exit status ${output.exitCode}" }
                        }
                    } catch (e: Exception) {
                        LOG.warn("sigoc fmt pre-commit check failed", e)
                        failureMessage = e.message ?: e.toString()
                    }
                },
                SigoBundle.message("vcs.commit.check.sigoc.fmt.progress"),
                true,
                project,
            )

            if (!completed) return ReturnResult.CANCEL
            VfsUtil.markDirtyAndRefresh(false, false, false, *goFiles.toTypedArray())

            val err = failureMessage
            if (err != null) {
                val targetLabel = if (goFiles.size == 1) goFiles.first().name else "${goFiles.size} files"
                SigoNotifications.error(
                    project,
                    SigoBundle.message("vcs.commit.check.sigoc.fmt.failed", targetLabel, err),
                )
                return ReturnResult.CANCEL
            }
            return ReturnResult.COMMIT
        }
    }
}
