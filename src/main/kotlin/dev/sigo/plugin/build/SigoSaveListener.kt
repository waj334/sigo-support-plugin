package dev.sigo.plugin.build

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import dev.sigo.plugin.lang.SigoOwnershipService
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoFileClassifier
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.settings.SigoSettings

/** Rebuilds the active target (when diagnostics on save is enabled) and refreshes ownership metadata when project .go files change on disk. */
class SigoSaveListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        if (project.isDisposed) return
        val svc = SigoProjectService.getInstance(project)
        if (!svc.isConfigured) return
        val index = ProjectFileIndex.getInstance(project)
        val sdkRoot = svc.state.sdkRoot
        val hostGoRoot = svc.resolveHostGoRoot()
        val changedDirs = mutableSetOf<String>()
        for (e in events) {
            if (
                e is VFileContentChangeEvent &&
                e.file.extension == "go" &&
                index.isInContent(e.file) &&
                SigoFileClassifier.classify(e.file, sdkRoot, hostGoRoot) != SdkContext.HOST
            ) {
                e.file.parent?.path?.let { changedDirs += it }
            }
        }
        if (changedDirs.isEmpty()) return
        SigoOwnershipService.getInstance(project).scheduleRefresh(changedDirs)
        if (SigoSettings.getInstance().diagnosticsOnSave) {
            SigoBuildService.getInstance(project).scheduleBuild()
        }
    }
}
