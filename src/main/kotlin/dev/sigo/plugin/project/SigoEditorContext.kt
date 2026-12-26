package dev.sigo.plugin.project

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * Listens for editor tab / split-pane focus changes and asks
 * [SigoEditorContextManager] to switch GOROOT and build tags between SiGo and
 * host Go based on the focused file.
 */
class SigoEditorContextListener(private val project: Project) : FileEditorManagerListener {
    override fun selectionChanged(event: FileEditorManagerEvent) {
        if (project.isDisposed) return
        project.service<SigoEditorContextManager>().onFileFocused(event.newFile)
    }
}

/**
 * Debounces editor focus changes and applies the matching [SdkContext]
 * (`SIGO` vs `HOST`) so mixed workspaces (containing both SiGo firmware/stdlib
 * packages and normal host Go packages) resolve imports cleanly in whichever
 * editor has focus.
 */
@Service(Service.Level.PROJECT)
class SigoEditorContextManager(
    private val project: Project,
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private var pendingJob: Job? = null

    /** Schedules an SDK/build-target check for the newly focused [file]. */
    fun onFileFocused(file: VirtualFile?) {
        if (file == null || project.isDisposed) return
        val svc = SigoProjectService.getInstance(project)
        if (!svc.isConfigured || svc.sdkMode != SdkMode.AUTO) return

        synchronized(lock) {
            pendingJob?.cancel()
            pendingJob = scope.launch {
                val targetContext = readAction {
                    if (project.isDisposed || !file.isValid) return@readAction null
                    SigoFileClassifier.classify(
                        file = file,
                        sdkRoot = svc.state.sdkRoot,
                        hostGoRoot = svc.resolveHostGoRoot(),
                    )
                } ?: return@launch

                if (targetContext == svc.activeContext) return@launch
                delay(DEBOUNCE)
                if (project.isDisposed) return@launch

                ApplicationManager.getApplication().invokeLater({
                    if (!project.isDisposed && svc.isConfigured && svc.sdkMode == SdkMode.AUTO) {
                        svc.applyContext(targetContext)
                    }
                }, project.disposed)
            }
        }
    }

    /** Synchronizes the SDK context with whichever editor currently has focus. */
    fun syncCurrentEditor() {
        if (project.isDisposed) return
        ApplicationManager.getApplication().invokeLater({
            if (project.isDisposed) return@invokeLater
            val current = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
            onFileFocused(current)
        }, project.disposed)
    }

    companion object {
        private val DEBOUNCE = 150.milliseconds
    }
}
