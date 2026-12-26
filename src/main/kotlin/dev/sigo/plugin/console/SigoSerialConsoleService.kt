package dev.sigo.plugin.console

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentFactory
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException

/** A serial port to monitor. [port] is a device path, USB serial number or VID:PID; empty means the only USB serial port. */
data class SerialPortSpec(val port: String, val baud: Int, val eol: String, val title: String = port)

/**
 * The SiGo Console tool window's sessions: one `sigoc monitor` process per
 * tab. sigoc reopens a port that goes away and comes back, so a board that
 * re-enumerates after flashing reconnects by itself. Flashing over a serial
 * port needs the port, so a flash [suspend]s the sessions and [resume]s
 * them when it's done.
 *
 * With debug sessions shared with AI agents, the console is the project's
 * sigoc daemon's (`sigoc monitor --connect`): the daemon monitors the port,
 * keeps its output from boot on (shown again when the tab reconnects), lets
 * agents read the same output, and closes the port itself while a board is
 * programmed, so those tabs aren't suspended. The daemon monitors one port:
 * opening another moves its tab there.
 */
@Service(Service.Level.PROJECT)
class SigoSerialConsoleService(private val project: Project) : Disposable {
    private val sessions = mutableListOf<Session>()

    /** Opens [spec] in a tab, or shows its tab when it's already open. */
    fun open(spec: SerialPortSpec, focus: Boolean = true) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        val shared = SigoSettings.getInstance().shareWithAgents
        val existing = sessions.firstOrNull { it.spec.port == spec.port || (shared && it.shared) }
        if (existing != null) {
            if (existing.spec != spec) existing.restart(spec)
            else if (!existing.isRunning) existing.start()
            existing.content?.let { toolWindow.contentManager.setSelectedContent(it) }
            if (focus) toolWindow.activate(null)
            return
        }
        val session = Session(spec)
        val content = ContentFactory.getInstance().createContent(SigoConsolePanel(project, session), spec.title, false)
        content.isCloseable = true
        content.setDisposer(session)
        session.content = content
        sessions += session
        toolWindow.contentManager.addContent(content)
        toolWindow.contentManager.setSelectedContent(content)
        if (focus) toolWindow.activate(null)
        session.start()
    }

    /** Opens the console for the only USB serial port, or the given one, with the default baud rate and line ending. */
    fun openDefault(port: String = "", title: String = port.ifEmpty { SigoBundle.message("console.tab.auto") }) {
        val settings = SigoSettings.getInstance()
        open(SerialPortSpec(port, settings.consoleBaud, settings.consoleEol, title))
    }

    val hasSessions: Boolean get() = sessions.isNotEmpty()

    /**
     * Stops every running session, to free its port for a flash. Returns the sessions to [resume].
     * The daemon's ([Session.shared]) close the port themselves.
     */
    fun suspend(): List<Any> {
        val stopped = sessions.filter { it.isRunning && !it.shared }
        stopped.forEach { it.stop(SigoBundle.message("console.suspended")) }
        return stopped
    }

    /** Restarts the sessions [suspend] stopped. */
    fun resume(suspended: List<Any>) {
        suspended.filterIsInstance<Session>().filter { it in sessions && !it.isRunning }.forEach { it.start() }
    }

    internal fun closed(session: Session) {
        sessions -= session
    }

    override fun dispose() {
        sessions.toList().forEach { it.stop(null) }
    }

    /** One tab: a console and the `sigoc monitor` behind it. */
    inner class Session(spec: SerialPortSpec) : Disposable {
        var spec: SerialPortSpec = spec
            private set

        val console: ConsoleView = SigoConsoleView(project)
        var content: Content? = null

        @Volatile
        private var handler: KillableProcessHandler? = null

        val isRunning: Boolean get() = handler?.let { !it.isProcessTerminated && !it.isProcessTerminating } == true

        /** The port is the sigoc daemon's, shared with agents (`sigoc monitor --connect`). */
        var shared: Boolean = false
            private set

        fun start() {
            if (isRunning) return
            shared = SigoSettings.getInstance().shareWithAgents
            val args = mutableListOf("monitor", "--wait", "--baud", spec.baud.toString(), "--eol", spec.eol)
            if (spec.port.isNotEmpty()) args += listOf("--port", spec.port)
            if (shared) {
                args += listOf("--connect", "--project", project.basePath ?: ".")
                // The daemon sends what it kept from the start: the tab shows it once.
                console.clear()
            }
            val h = try {
                MonitorProcessHandler(Sigoc.commandLine(null, *args.toTypedArray()))
            } catch (e: Exception) {
                val message = (e as? SigocException)?.message ?: e.message.orEmpty()
                console.print(message + "\n", ConsoleViewContentType.ERROR_OUTPUT)
                SigoNotifications.error(project, SigoBundle.message("console.failed", message))
                return
            }
            // A soft kill (SIGINT) lets sigoc close the port cleanly.
            h.setShouldKillProcessSoftly(true)
            handler = h
            console.attachToProcess(h)
            h.startNotify()
        }

        fun stop(reason: String?) {
            val h = handler ?: return
            handler = null
            if (reason != null) console.print("\n$reason\n", ConsoleViewContentType.SYSTEM_OUTPUT)
            h.destroyProcess()
        }

        fun restart(newSpec: SerialPortSpec = spec) {
            stop(null)
            spec = newSpec
            content?.displayName = newSpec.title
            start()
        }

        fun clear() = console.clear()

        override fun dispose() {
            stop(null)
            closed(this)
            Disposer.dispose(console)
        }
    }

    /** Shows sigoc's status lines (stderr) as system output, apart from what the board prints. */
    private class MonitorProcessHandler(cmd: GeneralCommandLine) : KillableProcessHandler(cmd) {
        override fun notifyTextAvailable(text: String, outputType: Key<*>) {
            super.notifyTextAvailable(text, if (outputType == ProcessOutputTypes.STDERR) ProcessOutputTypes.SYSTEM else outputType)
        }
    }

    companion object {
        const val TOOL_WINDOW_ID = "SiGo Console"

        fun getInstance(project: Project): SigoSerialConsoleService = project.service()
    }
}
