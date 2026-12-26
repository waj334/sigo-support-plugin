package dev.sigo.plugin.project

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/**
 * Listens for editor tab / split-pane focus changes and asks
 * [SigoEditorContextManager] to switch GOROOT and build tags between SiGo and
 * host Go (and the focused file's nearest `target.yaml`) based on the focused file.
 */
class SigoEditorContextListener(private val project: Project) : FileEditorManagerListener {
    override fun selectionChanged(event: FileEditorManagerEvent) {
        if (project.isDisposed) return
        project.service<SigoEditorContextManager>().onFileFocused(event.newFile)
    }
}

/**
 * Debounces editor focus changes and applies the matching [SdkContext]
 * (`SIGO` vs `HOST`) and nearest `target.yaml` so mixed workspaces (containing
 * host Go packages, SiGo libraries, and multiple SiGo target examples) resolve
 * imports cleanly in whichever editor has focus.
 */
@Service(Service.Level.PROJECT)
class SigoEditorContextManager(
    private val project: Project,
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private var pendingJob: Job? = null
    private var postSwitchRefreshJob: Job? = null
    private val pendingSdkRefresh = AtomicBoolean(false)

    init {
        val conn = project.messageBus.connect(scope)
        conn.subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) {
                if (pendingSdkRefresh.get() && !project.isDisposed) {
                    scheduleSmartCacheClean()
                }
            }
        })
        conn.subscribe(DumbService.DUMB_MODE, object : DumbService.DumbModeListener {
            override fun exitDumbMode() {
                if (pendingSdkRefresh.compareAndSet(true, false) && !project.isDisposed) {
                    ApplicationManager.getApplication().invokeLater({
                        if (!project.isDisposed) GoIntegration.cleanResolveCache(project)
                    }, project.disposed)
                }
            }
        })
    }

    /**
     * Called when [GoIntegration.setSdkHome] switched GOROOT. Ensures stale
     * unresolved-type highlights created while the new SDK roots are being
     * attached or scanned (including in smart-mode scanning) are cleared once
     * indexing settles.
     */
    internal fun onSdkSwitched() {
        pendingSdkRefresh.set(true)
        synchronized(lock) {
            postSwitchRefreshJob?.cancel()
            postSwitchRefreshJob = scope.launch {
                // Covers smart-mode background scanning where DumbModeListener.exitDumbMode
                // does not fire.
                delay(SMART_SCAN_SETTLE_DELAY)
                if (!project.isDisposed && pendingSdkRefresh.compareAndSet(true, false)) {
                    DumbService.getInstance(project).smartInvokeLater {
                        if (!project.isDisposed) GoIntegration.cleanResolveCache(project)
                    }
                }
            }
        }
    }

    private fun scheduleSmartCacheClean() {
        DumbService.getInstance(project).smartInvokeLater {
            if (!project.isDisposed) {
                GoIntegration.cleanResolveCache(project)
            }
        }
    }

    /** Schedules an SDK/target check for the newly focused [file]. */
    fun onFileFocused(file: VirtualFile?) {
        if (file == null || project.isDisposed) return
        val svc = SigoProjectService.getInstance(project)
        if (!svc.isConfigured || svc.sdkMode != SdkMode.AUTO) return

        synchronized(lock) {
            pendingJob?.cancel()
            pendingJob = scope.launch {
                val (fileContext, focusedPath, fileName) = readAction {
                    if (project.isDisposed || !file.isValid) return@readAction Triple(null, null, null)
                    val ctx = SigoFileClassifier.classifyWithTarget(
                        file = file,
                        sdkRoot = svc.state.sdkRoot,
                        hostGoRoot = svc.resolveHostGoRoot(),
                    )
                    val path = runCatching { file.toNioPath().toAbsolutePath().normalize() }.getOrNull()
                    Triple(ctx, path, file.name)
                }
                if (fileContext == null) return@launch

                val needsSwitch = when (fileContext.context) {
                    SdkContext.HOST -> svc.activeContext != SdkContext.HOST
                    SdkContext.SIGO -> {
                        val tf = fileContext.targetFile
                        if (tf != null) {
                            svc.activeContext != SdkContext.SIGO || !svc.isSameActiveTarget(tf, focusedPath)
                        } else {
                            svc.needsInferredTargetSwitch(fileContext.packagePath, fileName)
                        }
                    }
                }
                if (!needsSwitch) return@launch

                delay(DEBOUNCE)
                if (project.isDisposed) return@launch

                ApplicationManager.getApplication().invokeLater({
                    if (project.isDisposed || !svc.isConfigured || svc.sdkMode != SdkMode.AUTO) return@invokeLater
                    when (fileContext.context) {
                        SdkContext.HOST -> svc.applyContext(SdkContext.HOST)
                        SdkContext.SIGO -> {
                            val tf = fileContext.targetFile
                            if (tf != null) {
                                svc.activateTargetForFile(tf, focusedPath)
                            } else {
                                svc.activateInferredTargetForFile(fileContext.packagePath, fileName)
                            }
                        }
                    }
                }, project.disposed)
            }
        }
    }

    /** Synchronizes the SDK context and target with whichever editor currently has focus. */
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
        private val SMART_SCAN_SETTLE_DELAY = 1500.milliseconds
    }
}
