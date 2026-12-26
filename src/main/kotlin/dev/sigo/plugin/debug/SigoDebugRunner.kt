package dev.sigo.plugin.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.GenericProgramRunner
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import dev.sigo.plugin.run.SigoRunConfiguration
import dev.sigo.plugin.console.SigoSerialConsoleService
import dev.sigo.plugin.run.SigoRunKind
import dev.sigo.plugin.run.SigoRunState
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import dev.sigo.plugin.settings.SigoSettings
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean

/** A SiGo configuration under the Debug executor; [SigoDebugRunner] starts the session. */
class SigoDebugState(val configuration: SigoRunConfiguration) : RunProfileState {
    override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult? = null
}

/**
 * Debugs a SiGo Debug configuration, or a Flash one, through `sigoc dap`: a
 * Flash configuration, and a Debug one unless it attaches, programs the
 * target first.
 */
class SigoDebugRunner : GenericProgramRunner<RunnerSettings>() {
    override fun getRunnerId(): String = "SigoDebugRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is SigoRunConfiguration &&
            (profile.kind == SigoRunKind.DEBUG || profile.kind == SigoRunKind.FLASH)

    override fun doExecute(state: RunProfileState, environment: ExecutionEnvironment): RunContentDescriptor? {
        val configuration = (state as SigoDebugState).configuration
        val options = configuration.options
        FileDocumentManager.getInstance().saveAllDocuments()

        val workDir = Paths.get(options.workDir.orEmpty())
        // The toolbar's Attach: debug the image sigoc last programmed, without
        // building or programming.
        val attachLast = environment.getUserData(ATTACH_LAST) == true
        val args = if (attachLast) listOf("--last-image") + configuration.debugArgs() else configuration.debugArgs()
        val attach = attachLast || (configuration.kind == SigoRunKind.DEBUG && options.attach)
        val launch = mapOf(
            "args" to args,
            "cwd" to workDir.toString(),
            "stopOnEntry" to (!attachLast && configuration.kind == SigoRunKind.DEBUG && options.stopOnEntry),
        )
        // Shared with AI agents: the project's sigoc daemon holds the session.
        val settings = SigoSettings.getInstance()
        val dap = if (settings.shareWithAgents) {
            arrayOf("dap", "--connect", "--project", environment.project.basePath ?: workDir.toString(),
                "--allow-flash=${settings.agentsMayFlash}", "--allow-writes=${settings.agentsMayWrite}",
                "--keep-servers=${settings.keepProbeConnected}")
        } else {
            arrayOf("dap")
        }
        val cmd = try {
            Sigoc.commandLine(workDir, *dap)
        } catch (e: SigocException) {
            throw ExecutionException(e.message, e)
        }
        val handler = SigoDapProcessHandler(cmd)

        // Serial consoles on the board's port pause while it's programmed and
        // GDB connects (the board may reset or re-enumerate), and come back
        // once GDB is attached.
        val project = environment.project
        val consoles = SigoSerialConsoleService.getInstance(project)
        val pause = !attach && SigoRunState.usesBoardPort(project, options.programmer)
        val suspended = if (pause) consoles.suspend() else emptyList()
        val resumed = AtomicBoolean(!pause)
        val resume = {
            if (resumed.compareAndSet(false, true)) {
                ApplicationManager.getApplication().invokeLater({ consoles.resume(suspended) }, project.disposed)
            }
        }
        handler.addProcessListener(object : ProcessListener {
            override fun processTerminated(event: ProcessEvent) = resume()
        })

        val starter = object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess =
                SigoDebugProcess(session, handler, if (attach) "attach" else "launch", launch).also {
                    it.onAttached = resume
                    it.environment = environment
                    it.workDir = workDir.toString()
                }
        }
        return try {
            startSession(XDebuggerManager.getInstance(project), environment, starter)
        } catch (e: Throwable) {
            resume()
            throw e
        }
    }

    companion object {
        /** Set on an environment by [SigoAttachAction]. */
        val ATTACH_LAST = com.intellij.openapi.util.Key.create<Boolean>("sigo.attach.last")

        /**
         * Starts a debug session and returns its tab. From 2025.3 the session
         * builder returns the tab; `XDebugSession.getRunContentDescriptor` is
         * deprecated there and reported as an error in split debugger mode.
         * 2025.1 has only `startSession`, so the builder is found reflectively.
         */
        fun startSession(manager: XDebuggerManager, environment: ExecutionEnvironment, starter: XDebugProcessStarter): RunContentDescriptor {
            val newBuilder = manager.javaClass.methods.firstOrNull {
                it.name == "newSessionBuilder" && it.parameterCount == 1 && it.parameterTypes[0] == XDebugProcessStarter::class.java
            }
            if (newBuilder != null) {
                // Call through the interfaces: the implementations needn't be public.
                val builderType = newBuilder.returnType
                val environmentMethod = builderType.getMethod("environment", ExecutionEnvironment::class.java)
                val startMethod = builderType.getMethod("startSession")
                val descriptorMethod = startMethod.returnType.getMethod("getRunContentDescriptor")
                val builder = unwrap { newBuilder.invoke(manager, starter) }
                unwrap { environmentMethod.invoke(builder, environment) }
                val result = unwrap { startMethod.invoke(builder) }
                return unwrap { descriptorMethod.invoke(result) } as RunContentDescriptor
            }
            val startLegacy = XDebuggerManager::class.java.getMethod(
                "startSession",
                ExecutionEnvironment::class.java,
                XDebugProcessStarter::class.java,
            )
            val session = unwrap { startLegacy.invoke(manager, environment, starter) }
            val getDescriptor = XDebugSession::class.java.getMethod("getRunContentDescriptor")
            return unwrap { getDescriptor.invoke(session) } as RunContentDescriptor
        }

        private fun unwrap(call: () -> Any?): Any = try {
            call()!!
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    }
}
