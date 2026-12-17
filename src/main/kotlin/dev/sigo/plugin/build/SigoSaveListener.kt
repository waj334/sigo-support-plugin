package dev.sigo.plugin.build

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.settings.SigoSettings

/** With diagnostics on save enabled, rebuilds the active target when project .go files change on disk. */
class SigoSaveListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        if (!SigoSettings.getInstance().diagnosticsOnSave || project.isDisposed) return
        if (!SigoProjectService.getInstance(project).isConfigured) return
        val index = ProjectFileIndex.getInstance(project)
        val changed = events.any { e ->
            e is VFileContentChangeEvent && e.file.extension == "go" && index.isInContent(e.file)
        }
        if (changed) SigoBuildService.getInstance(project).scheduleBuild()
    }
}
