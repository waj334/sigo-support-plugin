package dev.sigo.plugin.project

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import dev.sigo.plugin.lsp.SigoLspServerSupportProvider

/**
 * Has [SigoProjectWatcher] check at once when a target.yaml or go.mod
 * comes, goes or changes, rather than at its next periodic check, and
 * restarts the SiGo LSP server so it picks up updated target/cModules config.
 */
class SigoWidgetsListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        if (project.isDisposed) return
        val relevant = events.any { e ->
            val name = e.path.substringAfterLast('/')
            name == "go.mod" || name == "go.work" || name in SigoProjectDetector.TARGET_FILE_NAMES
        }
        if (relevant) {
            project.service<SigoProjectWatcher>().checkSoon()
            SigoLspServerSupportProvider.restartForProject(project)
        }
    }
}
