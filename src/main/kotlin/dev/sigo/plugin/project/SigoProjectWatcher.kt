package dev.sigo.plugin.project

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.impl.status.widget.StatusBarWidgetsManager
import dev.sigo.plugin.debug.SigoDaemonWidgetFactory
import dev.sigo.plugin.target.SigoDebuggerWidgetFactory
import dev.sigo.plugin.target.SigoSdkWidgetFactory
import dev.sigo.plugin.target.SigoTargetWidgetFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * While a Go project is open, checks every few seconds whether it has become
 * a SiGo project (a target.yaml added, go.mod requiring the chip module) or
 * stopped being one. Then it shows or hides the status bar widgets, which
 * the platform otherwise decides only when the project opens, and on
 * becoming one configures it as opening it would.
 */
@Service(Service.Level.PROJECT)
class SigoProjectWatcher(private val project: Project, private val scope: CoroutineScope) {
    private val started = AtomicBoolean()
    private val mutex = Mutex()
    @Volatile private var was = false

    fun start(sigo: Boolean) {
        if (!started.compareAndSet(false, true)) return
        was = sigo
        scope.launch {
            while (isActive) {
                delay(CHECK_INTERVAL)
                check()
            }
        }
    }

    /** Checks now: a target.yaml or go.mod changed ([SigoWidgetsListener]). */
    fun checkSoon() {
        if (started.get()) scope.launch { check() }
    }

    private suspend fun check() = mutex.withLock {
        if (project.isDisposed || !readAction { isGoProject() }) return@withLock
        val now = SigoProjectDetector.isSigoProject(project)
        if (now == was) return@withLock
        was = now
        ApplicationManager.getApplication().invokeLater({
            val widgets = project.service<StatusBarWidgetsManager>()
            widgets.updateWidget(SigoTargetWidgetFactory::class.java)
            widgets.updateWidget(SigoSdkWidgetFactory::class.java)
            widgets.updateWidget(SigoDebuggerWidgetFactory::class.java)
            widgets.updateWidget(SigoDaemonWidgetFactory::class.java)
        }, project.disposed)
        if (now) SigoStartupActivity().activate(project)
    }

    /** A Go module or workspace at the top of the project. */
    private fun isGoProject(): Boolean =
        SigoProjectDetector.roots(project).any { it.findChild("go.mod") != null || it.findChild("go.work") != null }

    private companion object {
        val CHECK_INTERVAL = 10.seconds
    }
}
