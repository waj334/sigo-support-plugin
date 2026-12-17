package dev.sigo.plugin.run

import com.intellij.execution.DefaultExecutionResult
import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.testframework.TestConsoleProperties
import com.intellij.execution.testframework.sm.SMCustomMessagesParsing
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.testframework.sm.runner.OutputToGeneralTestEventsConverter
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.testframework.sm.runner.SMTestLocator
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocEvents
import dev.sigo.plugin.sigoc.SigocException
import jetbrains.buildServer.messages.serviceMessages.ServiceMessage
import jetbrains.buildServer.messages.serviceMessages.ServiceMessageVisitor
import java.nio.file.Paths

/** Runs a SiGo Test configuration (`sigoc test --json`) in the IDE's test runner. */
class SigoTestState(
    private val configuration: SigoRunConfiguration,
    private val environment: ExecutionEnvironment,
) : RunProfileState {
    override fun execute(executor: Executor, runner: ProgramRunner<*>): ExecutionResult {
        val args = configuration.commandArgs()
        val cmd = try {
            Sigoc.commandLine(Paths.get(configuration.options.workDir.orEmpty()), *args.toTypedArray())
        } catch (e: SigocException) {
            throw ExecutionException(e.message, e)
        }
        val handler = KillableProcessHandler(cmd)
        handler.setShouldKillProcessSoftly(true)
        val properties = SigoTestConsoleProperties(configuration, executor)
        val console = SMTestRunnerConnectionUtil.createAndAttachConsole(FRAMEWORK, handler, properties)
        return DefaultExecutionResult(console, handler)
    }

    companion object {
        const val FRAMEWORK = "SiGo"
    }
}

class SigoTestConsoleProperties(configuration: SigoRunConfiguration, executor: Executor) :
    SMTRunnerConsoleProperties(configuration, SigoTestState.FRAMEWORK, executor), SMCustomMessagesParsing {

    init {
        isIdBasedTestTree = true
    }

    override fun getTestLocator(): SMTestLocator = SigoTestLocator

    override fun createTestEventsConverter(testFrameworkName: String, consoleProperties: TestConsoleProperties): OutputToGeneralTestEventsConverter =
        SigoTestEventsConverter(testFrameworkName, consoleProperties)
}

/** Turns the JSON lines on sigoc's stdout into test runner messages; other output passes through. */
class SigoTestEventsConverter(testFrameworkName: String, consoleProperties: TestConsoleProperties) :
    OutputToGeneralTestEventsConverter(testFrameworkName, consoleProperties) {

    private val translator = SigoTestEvents()

    override fun processServiceMessages(text: String, outputType: Key<*>, visitor: ServiceMessageVisitor): Boolean {
        if (outputType != ProcessOutputTypes.STDOUT) return super.processServiceMessages(text, outputType, visitor)
        val event = SigocEvents.parse(text) ?: return super.processServiceMessages(text, outputType, visitor)
        for (message in translator.translate(event)) {
            processServiceMessage(ServiceMessage.parse(message) ?: continue, visitor)
        }
        return true
    }
}
