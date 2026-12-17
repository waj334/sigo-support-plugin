package dev.sigo.plugin.device

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.Topic
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.sigoc.ConnectedDevice
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The attached devices (`sigoc devices`) and the one flashing goes to. The
 * list is polled while the IDE has focus, so plugging in a board shows up
 * within a few seconds. The selection is saved in the workspace file; empty
 * lets sigoc choose.
 */
@Service(Service.Level.PROJECT)
@State(name = "SigoDevice", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class SigoDeviceService(private val project: Project) :
    SimplePersistentStateComponent<SigoDeviceService.State>(State()), Disposable {

    class State : BaseState() {
        /** The selected device's id, as --device-id takes it. */
        var selectedId by string(null)
        /** Shown while the device is unplugged. */
        var selectedLabel by string(null)
    }

    fun interface Listener {
        /** The device list or the selection changed. */
        fun changed()
    }

    @Volatile
    var devices: List<ConnectedDevice> = emptyList()
        private set

    @Volatile
    var lastError: String? = null
        private set

    private val refreshing = AtomicBoolean(false)
    private var poll: ScheduledFuture<*>? = null

    /** The selected device's id, or null to let sigoc choose. */
    val selectedId: String? get() = state.selectedId?.takeIf { it.isNotEmpty() }

    val selectedLabel: String? get() = state.selectedLabel

    /** The selected device, when it's attached. */
    val selected: ConnectedDevice? get() = selectedId?.let { id -> devices.firstOrNull { it.id == id } }

    fun select(device: ConnectedDevice?) {
        state.selectedId = device?.id
        state.selectedLabel = device?.label
        publish()
    }

    /** Starts polling every [periodSeconds] while the IDE is the active application. */
    fun startPolling(periodSeconds: Long = 3) {
        if (poll != null) return
        poll = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
            if (ApplicationManager.getApplication().isActive && SigoProjectService.getInstance(project).isConfigured) {
                refreshNow()
            }
        }, 0, periodSeconds, TimeUnit.SECONDS)
    }

    /** Refreshes in the background. */
    fun refresh() {
        ApplicationManager.getApplication().executeOnPooledThread { refreshNow() }
    }

    /** Refreshes on this thread; skipped while another refresh runs. */
    fun refreshNow() {
        if (project.isDisposed || !refreshing.compareAndSet(false, true)) return
        try {
            val found = try {
                Sigoc.devices().also { lastError = null }
            } catch (e: SigocException) {
                LOG.debug("sigoc devices failed", e)
                lastError = e.message
                emptyList()
            }
            if (found != devices) {
                devices = found
                publish()
            }
        } finally {
            refreshing.set(false)
        }
    }

    private fun publish() {
        if (!project.isDisposed) project.messageBus.syncPublisher(TOPIC).changed()
    }

    override fun dispose() {
        poll?.cancel(false)
    }

    companion object {
        private val LOG = logger<SigoDeviceService>()

        @Topic.ProjectLevel
        val TOPIC = Topic.create("SiGo devices", Listener::class.java)

        fun getInstance(project: Project): SigoDeviceService = project.service()
    }
}
