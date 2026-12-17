package dev.sigo.plugin

import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.run.SigoRunConfiguration
import dev.sigo.plugin.run.SigoRunConfigurationType
import dev.sigo.plugin.settings.SigoSettings
import java.io.File

/**
 * Flashes a board through a SiGo Flash configuration. Runs only with
 * SIGOC, SIGO_FLASH_DIR (a directory with a target.yaml) and
 * SIGO_FLASH_DEVICE (a `sigoc devices` id) set, since it needs hardware.
 */
class SigoFlashHardwareTest : BasePlatformTestCase() {
    private val sigoc = System.getenv("SIGOC")
    private val dir = System.getenv("SIGO_FLASH_DIR")
    private val device = System.getenv("SIGO_FLASH_DEVICE")

    fun testFlashesTheBoard() {
        if (sigoc.isNullOrEmpty() || dir.isNullOrEmpty() || device.isNullOrEmpty()) return
        SigoSettings.getInstance().sigocPath = sigoc
        val config = SigoRunConfigurationType.getInstance().flash.createTemplateConfiguration(project) as SigoRunConfiguration
        config.options.workDir = dir
        config.options.useActiveTarget = false
        config.options.configFile = File(dir, "target.yaml").path
        config.options.deviceId = device
        config.checkConfiguration()

        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val env = ExecutionEnvironmentBuilder.create(project, executor, config).build()
        val state = config.getState(executor, env)!!
        val result = state.execute(executor, ProgramRunner.getRunner(executor.id, config) ?: env.runner)!!
        val console = result.executionConsole as ConsoleViewImpl
        Disposer.register(testRootDisposable, console)
        console.component // create the editor
        val handler = result.processHandler!!
        handler.startNotify()
        val deadline = System.currentTimeMillis() + 15 * 60_000
        while (!handler.isProcessTerminated && System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
        console.flushDeferredText()
        val text = console.text
        println(text.lines().filter { it.isNotBlank() }.takeLast(15).joinToString("\n"))
        assertEquals(text, 0, handler.exitCode)
        assertTrue(text, "Flash finished." in text)
        assertTrue(text, "Programming device… done" in text)
        assertFalse("control characters reach the console", text.any { it == '\b' })
    }
}
