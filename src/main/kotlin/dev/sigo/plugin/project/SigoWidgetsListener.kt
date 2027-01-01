package dev.sigo.plugin.project

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import dev.sigo.plugin.lang.SigoCStubService
import dev.sigo.plugin.lsp.SigoLspServerSupportProvider

/**
 * Has [SigoProjectWatcher] check at once when a target.yaml or go.mod
 * comes, goes or changes, invalidates C header stubs on `.h` edits, and
 * restarts the SiGo LSP server so it picks up updated target/cModules/header config.
 */
class SigoWidgetsListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        if (project.isDisposed) return
        var configChanged = false
        var headerChanged = false
        for (e in events) {
            val name = e.path.substringAfterLast('/')
            if (name == "go.mod" || name == "go.work" || name in SigoProjectDetector.TARGET_FILE_NAMES) {
                configChanged = true
            } else if (name.endsWith(".h", ignoreCase = true) || name.endsWith(".hpp", ignoreCase = true)) {
                headerChanged = true
            }
        }
        if (configChanged) {
            project.service<SigoProjectWatcher>().checkSoon()
            SigoCStubService.getInstance(project).invalidateHeaders()
            SigoLspServerSupportProvider.restartForProject(project)
        } else if (headerChanged) {
            SigoCStubService.getInstance(project).invalidateHeaders()
            SigoLspServerSupportProvider.restartForProject(project)
        }
    }
}
