package dev.sigo.plugin

import com.goide.project.GoModuleSettings
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.project.SigoModuleListener
import dev.sigo.plugin.project.SigoProjectService

/** Go support is turned on in modules added to a SiGo project. */
class SigoModuleListenerTest : BasePlatformTestCase() {
    private val goSupport get() = GoModuleSettings.getInstance(module)

    override fun tearDown() {
        try {
            SigoProjectService.getInstance(project).state.configured = false
            goSupport.isGoSupportEnabled = true
        } finally {
            super.tearDown()
        }
    }

    fun testEnablesGoSupportInASigoProject() {
        goSupport.isGoSupportEnabled = false
        SigoProjectService.getInstance(project).state.configured = true
        SigoModuleListener().modulesAdded(project, listOf(module))
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(goSupport.isGoSupportEnabled)
    }

    fun testLeavesOtherProjectsAlone() {
        goSupport.isGoSupportEnabled = false
        SigoModuleListener().modulesAdded(project, listOf(module))
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertFalse(goSupport.isGoSupportEnabled)
    }
}
