package dev.sigo.plugin.run

import com.google.gson.JsonObject
import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.filters.OpenFileHyperlinkInfo
import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionUtil
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.ConsoleView
import dev.sigo.plugin.console.SigoConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.build.SigoBuildService
import dev.sigo.plugin.build.SigoDiagnostic
import dev.sigo.plugin.console.SigoSerialConsoleService
import dev.sigo.plugin.device.SigoDeviceService
import dev.sigo.plugin.sigoc.LineSplitter
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocEvents
import dev.sigo.plugin.sigoc.SigocException
import dev.sigo.plugin.sigoc.bool
import dev.sigo.plugin.sigoc.int
import dev.sigo.plugin.sigoc.obj
import dev.sigo.plugin.sigoc.str
import java.nio.file.Paths

/**
 * Runs a SiGo Build or Flash configuration: `sigoc build|flash --json`, its
 * events printed to the Run console (diagnostics as links to their source)
 * and its diagnostics shown in the editor. A flash pauses the serial
 * consoles while it programs, and can open one when it's done.
 */
class SigoRunState(
    private val configuration: SigoRunConfiguration,
    private val environment: ExecutionEnvironment,
) : RunProfileState {
    private val project: Project = configuration.project

    override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult {
        val options = configuration.options
        val kind = configuration.kind
        if (kind == SigoRunKind.FLASH) debugSessionFor(options)?.let { return flashThroughDebugger(it) }
        val args = configuration.commandArgs()
        val workDir = Paths.get(options.workDir.orEmpty())
        val cmd = try {
            Sigoc.commandLine(workDir, *args.toTypedArray())
        } catch (e: SigocException) {
            throw ExecutionException(e.message, e)
        }
        val handler = KillableProcessHandler(cmd)
        handler.setShouldKillProcessSoftly(true)
        val console = SigoConsoleView(project)
        console.print(cmd.commandLineString + "\n\n", ConsoleViewContentType.SYSTEM_OUTPUT)

        val printer = EventPrinter(project, console, kind)
        val consoles = SigoSerialConsoleService.getInstance(project)
        val suspended = if (kind == SigoRunKind.FLASH && usesBoardPort(project, options.programmer)) consoles.suspend() else emptyList()

        val stdout = LineSplitter(printer::stdoutLine)
        val stderr = LineSplitter { console.print(it + "\n", ConsoleViewContentType.NORMAL_OUTPUT) }
        handler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                when (outputType) {
                    ProcessOutputTypes.STDOUT -> stdout.append(event.text)
                    ProcessOutputTypes.STDERR -> stderr.append(event.text)
                    else -> console.print(event.text, ConsoleViewContentType.SYSTEM_OUTPUT)
                }
            }

            override fun processTerminated(event: ProcessEvent) {
                stdout.flush()
                stderr.flush()
                SigoBuildService.getInstance(project).publishDiagnostics(printer.diagnostics)
                ApplicationManager.getApplication().invokeLater({
                    consoles.resume(suspended)
                    if (kind == SigoRunKind.FLASH && printer.ok && options.openConsole) openConsole(options)
                    printer.ambiguous?.let { offerDevices(it) }
                }, project.disposed)
            }
        })
        return DefaultExecutionResult(console, handler)
    }

    /** An open SiGo debug session on the board this flash programs: one debugging the same directory. */
    private fun debugSessionFor(options: SigoRunOptions): dev.sigo.plugin.debug.SigoDebugProcess? {
        val dir = Paths.get(options.workDir.orEmpty()).normalize().toString()
        return dev.sigo.plugin.debug.sigoSessions(project).filter { !it.isStopped }
            .mapNotNull { it.debugProcess as? dev.sigo.plugin.debug.SigoDebugProcess }
            .firstOrNull { Paths.get(it.workDir).normalize().toString() == dir }
    }

    /**
     * The board is being debugged, and its probe is the debugger's: a
     * session that programs the board restarts, which builds, programs and
     * attaches again with the breakpoints. One that only attached is offered
     * to be stopped first.
     */
    private fun flashThroughDebugger(debug: dev.sigo.plugin.debug.SigoDebugProcess): ExecutionResult {
        val console = SigoConsoleView(project)
        val handler = com.intellij.execution.process.NopProcessHandler()
        val name = debug.session.sessionName
        val env = debug.environment
        if (debug.programs && env != null) {
            console.print(SigoBundle.message("run.flash.via.debugger", name) + "\n", ConsoleViewContentType.SYSTEM_OUTPUT)
            ApplicationManager.getApplication().invokeLater({ ExecutionUtil.restart(env) }, project.disposed)
        } else {
            console.print(SigoBundle.message("run.flash.debugger.attached", name) + "\n", ConsoleViewContentType.ERROR_OUTPUT)
            SigoNotifications.create(SigoBundle.message("run.flash.debugger.attached", name), NotificationType.WARNING)
                .addAction(NotificationAction.createSimpleExpiring(SigoBundle.message("run.flash.stop.debugger")) {
                    debug.processHandler.addProcessListener(object : ProcessListener {
                        override fun processTerminated(event: ProcessEvent) {
                            ApplicationManager.getApplication().invokeLater({ ExecutionUtil.restart(environment) }, project.disposed)
                        }
                    })
                    debug.session.stop()
                })
                .notify(project)
        }
        // Nothing runs here: the run ends once it has started (a handler
        // ends after its startNotify, which the runner calls).
        handler.destroyProcess()
        return DefaultExecutionResult(console, handler)
    }

    private fun openConsole(options: SigoRunOptions) {
        val consoles = SigoSerialConsoleService.getInstance(project)
        val port = options.consolePort.orEmpty().ifEmpty {
            SigoDeviceService.getInstance(project).selected?.takeIf { it.console }?.port.orEmpty()
        }
        consoles.openDefault(port)
    }

    /** Several devices matched: lets the user pick one, which becomes the toolbar's, and flashes again. */
    private fun offerDevices(candidates: List<String>) {
        val notification = SigoNotifications.create(SigoBundle.message("run.ambiguous.device"), NotificationType.WARNING)
        for (candidate in candidates) {
            notification.addAction(NotificationAction.createSimpleExpiring(candidate) {
                val devices = SigoDeviceService.getInstance(project)
                val device = devices.devices.firstOrNull { it.id == candidate || it.port == candidate }
                if (device != null) devices.select(device)
                else configuration.options.deviceId = candidate
                ExecutionUtil.restart(environment)
            })
        }
        notification.notify(project)
    }

    companion object {
        /**
         * Whether flashing or debugging may need a serial port a console
         * holds: unless it goes through a debug probe, a programmer or debug
         * backend may touch the board's port (1200 baud resets, esptool,
         * bossac, the USB debug stub) or the board re-enumerates.
         */
        fun usesBoardPort(project: Project, programmer: String?): Boolean {
            val name = programmer.orEmpty()
            if (name.isNotEmpty()) return name !in SigoCommand.PROBE_PROGRAMMERS && name != "cmsis-dap"
            val device = SigoDeviceService.getInstance(project).selected
            return device?.kind != "probe"
        }

        /**
         * What a terminal would show for [line]: backspaces erase, and a
         * carriage return starts the line over. Flash tools draw progress
         * bars this way.
         */
        fun terminalText(line: String): String {
            if ('\b' !in line && '\r' !in line) return line
            val out = StringBuilder()
            for (c in line) {
                when (c) {
                    '\b' -> if (out.isNotEmpty()) out.setLength(out.length - 1)
                    '\r' -> out.setLength(0)
                    else -> out.append(c)
                }
            }
            return out.toString()
        }
    }

    /** Prints build and flash events. */
    internal class EventPrinter(private val project: Project, private val console: ConsoleView, private val kind: SigoRunKind) {
        val diagnostics = mutableMapOf<String, MutableList<SigoDiagnostic>>()
        var ok = false
            private set
        var ambiguous: List<String>? = null
            private set

        fun stdoutLine(line: String) {
            val event = SigocEvents.parse(line)
            if (event == null) {
                console.print(line + "\n", ConsoleViewContentType.NORMAL_OUTPUT)
                return
            }
            print(event)
        }

        fun print(event: JsonObject) {
            val core = event.str("core").let { if (it.isEmpty()) "" else "[$it] " }
            when (event.str("event")) {
                "log" -> console.print(core + terminalText(event.str("line")) + "\n", ConsoleViewContentType.NORMAL_OUTPUT)
                "progress" -> when (event.str("status")) {
                    "done" -> console.print(
                        SigoBundle.message("run.phase.done", core + event.str("phase"), formatMs(event.int("durationMs"))) + "\n",
                        ConsoleViewContentType.SYSTEM_OUTPUT,
                    )
                    "failed" -> console.print(
                        SigoBundle.message("run.phase.failed", core + event.str("phase")) + "\n",
                        ConsoleViewContentType.ERROR_OUTPUT,
                    )
                }
                "diagnostic" -> {
                    val d = SigoBuildService.diagnosticOf(event) ?: return
                    diagnostics.getOrPut(d.file) { mutableListOf() } += d
                    printDiagnostic(core, d)
                }
                "size" -> event.obj("report")?.let { r ->
                    console.print(
                        SigoBundle.message("build.size", core, r.int("text"), r.int("data"), r.int("bss")) + "\n",
                        ConsoleViewContentType.SYSTEM_OUTPUT,
                    )
                }
                "artifact" -> console.print(
                    SigoBundle.message("build.artifact", core + event.str("path")) + "\n",
                    ConsoleViewContentType.SYSTEM_OUTPUT,
                )
                "done" -> {
                    ok = event.bool("ok")
                    if (ok) {
                        console.print("\n" + SigoBundle.message("run.done.${kind.id}") + "\n", ConsoleViewContentType.SYSTEM_OUTPUT)
                    } else {
                        console.print("\n" + event.str("error") + "\n", ConsoleViewContentType.ERROR_OUTPUT)
                        event.obj("ambiguousDevice")?.getAsJsonArray("candidates")?.let { list ->
                            ambiguous = list.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString }
                        }
                    }
                }
            }
        }

        private fun printDiagnostic(prefix: String, d: SigoDiagnostic) {
            val type = if (d.severity == "warning") ConsoleViewContentType.LOG_WARNING_OUTPUT else ConsoleViewContentType.ERROR_OUTPUT
            val position = buildString {
                append(d.file).append(':').append(d.line)
                if (d.column > 0) append(':').append(d.column)
            }
            console.print(prefix, type)
            val file = LocalFileSystem.getInstance().findFileByPath(d.file)
            if (file != null) {
                console.printHyperlink(position, OpenFileHyperlinkInfo(project, file, (d.line - 1).coerceAtLeast(0), (d.column - 1).coerceAtLeast(0)))
            } else {
                console.print(position, type)
            }
            console.print(": ${d.severity}: ${d.message}\n", type)
        }

        private fun formatMs(ms: Int): String = String.format("%.2fs", ms / 1000.0)
    }
}
