package dev.sigo.plugin

import com.goide.project.GoModuleSettings
import com.goide.util.GoBuildMatcher
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.project.GoIntegration

class GoIntegrationTest : BasePlatformTestCase() {
    fun testWritesCustomTagsAndKeepsTheRest() {
        val settings = GoModuleSettings.getInstance(module)
        val before = settings.buildTargetSettings
        var notified = 0
        project.messageBus.connect(testRootDisposable)
            .subscribe(GoModuleSettings.BUILD_TARGET_TOPIC, GoModuleSettings.BuildTargetListener { _, _ -> notified++ })

        val tags = listOf("baremetal", "fpu", "rp2350", "hardfp", "thumb2", "arm")
        GoIntegration.setBuildTarget(project, tags)

        assertEquals(tags, GoIntegration.customTags(module))
        val after = settings.buildTargetSettings
        assertEquals(before.os, after.os)
        assertEquals(before.arch, after.arch)
        assertEquals(before.cgo, after.cgo)
        assertEquals(1, notified)

        // Writing the same tags again changes nothing.
        GoIntegration.setBuildTarget(project, tags)
        assertEquals(1, notified)
    }

    /**
     * The Go plugin matches GOARCH file name suffixes against Arch only, so
     * SiGo sets Arch to sigoc's GOARCH: with linux/arm, arch_arm.go is in and
     * x_amd64.go is out, as in a sigoc build.
     */
    fun testArchSelectsSuffixedFiles() {
        val tags = listOf("baremetal", "arm", "rp2350")
        GoIntegration.setBuildTarget(project, tags)
        var matcher = GoBuildMatcher(GoModuleSettings.getInstance(module).targetSystem)
        assertFalse("tags alone don't select _arm.go", matcher.inferMatchingResultForFileName("arch_arm.go").matches)

        GoIntegration.setBuildTarget(project, tags, "linux", "arm")
        assertEquals("linux" to "arm", GoIntegration.osArch(module))
        matcher = GoBuildMatcher(GoModuleSettings.getInstance(module).targetSystem)
        assertTrue(matcher.inferMatchingResultForFileName("arch_arm.go").matches)
        assertFalse(matcher.inferMatchingResultForFileName("x_amd64.go").matches)
        assertTrue(matcher.inferMatchingResultForBuildFlagsLine("//go:build arm && rp2350").matches)

        // RISC-V targets: sigoc uses GOARCH riscv, which Go knows as a file suffix.
        GoIntegration.setBuildTarget(project, tags, "linux", "riscv")
        matcher = GoBuildMatcher(GoModuleSettings.getInstance(module).targetSystem)
        assertTrue(matcher.inferMatchingResultForFileName("init_riscv.go").matches)
        assertFalse(matcher.inferMatchingResultForFileName("init_arm.go").matches)
    }
}
