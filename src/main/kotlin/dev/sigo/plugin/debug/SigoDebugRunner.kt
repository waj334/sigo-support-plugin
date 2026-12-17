package dev.sigo.plugin.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.GenericProgramRunner
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import dev.sigo.plugin.run.SigoRunConfiguration
import dev.sigo.plugin.run.SigoRunKind
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import java.nio.file.Paths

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
        val args = configuration.debugArgs()
        val attach = configuration.kind == SigoRunKind.DEBUG && options.attach
        val launch = mapOf(
            "args" to args,
            "cwd" to workDir.toString(),
            "stopOnEntry" to (configuration.kind == SigoRunKind.DEBUG && options.stopOnEntry),
        )
        val cmd = try {
            Sigoc.commandLine(workDir, "dap")
        } catch (e: SigocException) {
            throw ExecutionException(e.message, e)
        }
        val handler = SigoDapProcessHandler(cmd)
        val session = XDebuggerManager.getInstance(environment.project).startSession(environment, object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess =
                SigoDebugProcess(session, handler, if (attach) "attach" else "launch", launch)
        })
        return session.runContentDescriptor
    }
}
