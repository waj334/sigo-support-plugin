package dev.sigo.plugin

import com.goide.sdk.GoSdkService
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.project.GoIntegration
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.project.SigoTerminalGoRoot
import com.goide.execution.extension.GoExecutorExtension
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Drives a real sigoc. Runs when SIGOC names the executable and SIGO_EXAMPLE
 * a SiGo project directory with a target.yaml; otherwise it passes trivially.
 */
class SigocIntegrationTest : BasePlatformTestCase() {
    private val sigoc = System.getenv("SIGOC")?.takeIf { Files.isRegularFile(Paths.get(it)) }
    private val example = System.getenv("SIGO_EXAMPLE")?.takeIf { Files.isRegularFile(Paths.get(it, "target.yaml")) }

    override fun setUp() {
        super.setUp()
        sigoc?.let { SigoSettings.getInstance().sigocPath = it }
    }

    override fun tearDown() {
        try {
            SigoSettings.getInstance().sigocPath = ""
        } finally {
            super.tearDown()
        }
    }

    fun testIdeInterface() {
        sigoc ?: return
        val version = Sigoc.ideVersion()
        assertTrue(version.toString(), version.ideInterface >= Sigoc.MIN_IDE_INTERFACE)
        assertTrue(version.capabilities.toString(), version.hasLsp && version.hasCStubs)
        assertTrue(Sigoc.directives().directives.any { it.name == "interrupt" })
    }

    fun testStagesAndRegistersTheSdk() {
        sigoc ?: return
        val dir = example ?: return
        val info = Sigoc.ideInfo(Paths.get(dir), "$dir/target.yaml", null, null, null)
        assertEquals(info.targetError, "", info.targetError)
        assertTrue(info.activeTags.toString(), "baremetal" in info.activeTags)

        val sdk = FileUtil.createTempDirectory("sigo-sdk", null).toPath().resolve("root").toString()
        assertEquals("staged", Sigoc.stageRoot(sdk).action)
        assertEquals("unchanged", Sigoc.stageRoot(sdk).action)

        GoIntegration.setSdkHome(project, sdk)
        assertEquals(Paths.get(sdk).toRealPath(), Paths.get(GoIntegration.sdkHome(project)!!).toRealPath())
        val version = GoSdkService.getInstance(project).getSdk(module).version
        assertTrue("SDK version: $version", !version.isNullOrEmpty())

        // Terminals get the user's GOROOT, not SiGo's root; everything else
        // the Go plugin runs keeps the SDK's.
        val userRoot = FileUtil.createTempDirectory("user-goroot", null).path
        val state = project.getService(SigoProjectService::class.java).state
        state.userGoRoot = userRoot
        try {
            val terminal = GoExecutorExtension.getGoSpecificEnvironment(project, module, mutableMapOf("TERMINAL_EMULATOR" to "JetBrains-JediTerm"))
            assertEquals(userRoot, terminal["GOROOT"])
            val other = GoExecutorExtension.getGoSpecificEnvironment(project, module, mutableMapOf())
            assertEquals(Paths.get(sdk).toRealPath(), Paths.get(other["GOROOT"]!!).toRealPath())

            // Without a saved one: the IDE's GOROOT, unless it is a SiGo root, else none.
            state.userGoRoot = null
            assertEquals(userRoot, SigoTerminalGoRoot.userGoRoot(project, mapOf("GOROOT" to userRoot)))
            assertEquals("", SigoTerminalGoRoot.userGoRoot(project, mapOf("GOROOT" to sdk)))
            assertEquals("", SigoTerminalGoRoot.userGoRoot(project, emptyMap()))
        } finally {
            state.userGoRoot = null
        }
    }
}
