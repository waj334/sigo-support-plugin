package dev.sigo.plugin.debug

import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.util.Alarm
import com.intellij.util.messages.Topic
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc

/** A debug session of the daemon, as `sigoc daemon watch` reports it. */
data class DaemonSession(
    val id: Int = 0,
    /** launching, stopped, running or ended. */
    val state: String = "",
    val target: String = "",
    val probe: String = "",
    val reason: String = "",
    val description: String = "",
    val controller: String = "",
    val lastActor: String = "",
    val location: DaemonLocation? = null,
) {
    /** Stopped on a panic or fault. */
    val faulted: Boolean get() = state == "stopped" && reason == "exception"

    /** The board, as the daemon labels it: its directory and target, or its probe. */
    val board: String get() = target.ifEmpty { probe.ifEmpty { "#$id" } }
}

data class DaemonLocation(val file: String = "", val line: Int = 0, val function: String = "")

/** A board's GDB server the daemon keeps between sessions. */
data class DaemonKept(val board: String = "", val backend: String = "", val inUse: Boolean = false)

data class DaemonSerial(val running: Boolean = false, val port: String = "", val baud: Int = 0, val status: String = "")

/** `sigoc daemon watch`: the project's daemon's state; [running] false while none runs. */
data class DaemonStatus(
    val running: Boolean = false,
    val pid: Int = 0,
    val project: String = "",
    val version: String = "",
    val log: String = "",
    val allowFlash: Boolean = false,
    val allowWrites: Boolean = false,
    val keepServers: Boolean = false,
    val agents: Int = 0,
    val ides: Int = 0,
    val sessions: List<DaemonSession> = emptyList(),
    val kept: List<DaemonKept> = emptyList(),
    val serial: DaemonSerial? = null,
)

/**
 * Follows the project's sigoc daemon while debugging is shared with AI
 * agents: a `sigoc daemon watch` process, which reports a status line at
 * each change and waits for a daemon when none runs (it never starts one).
 * Listeners on [TOPIC] hear every status.
 */
@Service(Service.Level.PROJECT)
class SigoDaemonWatcher(private val project: Project) : Disposable {
    @Volatile
    var status: DaemonStatus? = null
        private set

    private var handler: KillableProcessHandler? = null
    private val restart = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    init {
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(SigoSettings.SHARING_TOPIC, SigoSettings.SharingListener { update() })
    }

    /** Starts or stops following the daemon, as the sharing setting says. */
    @Synchronized
    fun update() {
        val shared = SigoSettings.getInstance().shareWithAgents
        if (shared && handler == null) start()
        if (!shared && handler != null) {
            handler?.destroyProcess()
            handler = null
            publish(null)
        }
    }

    @Synchronized
    private fun start() {
        val base = project.basePath ?: return
        val h = try {
            KillableProcessHandler(Sigoc.commandLine(null, "daemon", "watch", "--project", base))
        } catch (e: Exception) {
            LOG.info("not following the sigoc daemon: ${e.message}")
            return
        }
        val line = StringBuilder()
        h.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                if (outputType != ProcessOutputTypes.STDOUT) return
                line.append(event.text)
                while (true) {
                    val end = line.indexOf("\n")
                    if (end < 0) break
                    val text = line.substring(0, end).trim()
                    line.delete(0, end + 1)
                    if (text.isEmpty()) continue
                    val st = runCatching { Sigoc.gson.fromJson(text, DaemonStatus::class.java) }.getOrNull() ?: continue
                    publish(st)
                }
            }

            override fun processTerminated(event: ProcessEvent) {
                synchronized(this@SigoDaemonWatcher) {
                    if (handler !== h) return
                    handler = null
                }
                publish(null)
                // sigoc was replaced or crashed: follow again in a while.
                if (!project.isDisposed) restart.addRequest({ update() }, 5_000)
            }
        })
        handler = h
        h.startNotify()
    }

    private fun publish(st: DaemonStatus?) {
        status = st
        if (!project.isDisposed) project.messageBus.syncPublisher(TOPIC).changed(st)
    }

    override fun dispose() {
        synchronized(this) {
            handler?.destroyProcess()
            handler = null
        }
    }

    fun interface Listener {
        /** [status] is null when nothing is followed (sharing is off). */
        fun changed(status: DaemonStatus?)
    }

    companion object {
        private val LOG = logger<SigoDaemonWatcher>()

        @JvmField
        val TOPIC: Topic<Listener> = Topic.create("SiGo daemon", Listener::class.java)

        fun getInstance(project: Project): SigoDaemonWatcher = project.service()
    }
}
