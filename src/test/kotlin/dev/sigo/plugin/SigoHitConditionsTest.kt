package dev.sigo.plugin

import com.intellij.openapi.application.runWriteAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import dev.sigo.plugin.debug.GoBreakpoints
import dev.sigo.plugin.debug.SigoHitConditions
import dev.sigo.plugin.run.SigoRunState

class SigoHitConditionsTest : BasePlatformTestCase() {
    fun testSyntax() {
        for (ok in listOf("", "3", "== 3", "=3", "!= 1", "> 4", ">=4", "< 2", "<= 2", "% 10", " 5 ")) {
            assertNull(ok, SigoHitConditions.problem(ok))
        }
        for (bad in listOf("often", "% 0", "-1", "3 4", "== x")) {
            assertNotNull(bad, SigoHitConditions.problem(bad))
        }
    }

    fun testKeptByBreakpointAndSaved() {
        val file = myFixture.addFileToProject("main.go", "package main\n\nfunc main() {\n\tprintln(1)\n}\n").virtualFile
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        val type = GoBreakpoints.lineType() ?: return // no Go plugin
        lateinit var bp: XLineBreakpoint<*>
        runWriteAction { bp = manager.addLineBreakpoint(type, file.url, 3, type.createBreakpointProperties(file, 3)) }
        val conditions = SigoHitConditions.getInstance(project)
        val changed = mutableListOf<XBreakpoint<*>>()
        project.messageBus.connect(testRootDisposable).subscribe(SigoHitConditions.TOPIC, SigoHitConditions.Listener { changed += it })
        try {
            conditions.set(bp, " == 3 ")
            assertEquals("== 3", conditions.get(bp))
            assertEquals(listOf<XBreakpoint<*>>(bp), changed)
            conditions.set(bp, "== 3")
            assertEquals("setting the same condition again changes nothing", 1, changed.size)

            // Saved by file and line, and matched to the breakpoint again.
            val saved = conditions.state
            assertEquals(1, saved.entries.size)
            assertEquals(3, saved.entries[0].line)
            conditions.loadState(saved)
            assertEquals("== 3", conditions.get(bp))

            conditions.set(bp, "")
            assertNull(conditions.get(bp))
        } finally {
            runWriteAction { manager.removeBreakpoint(bp) }
        }
        assertNull("a removed breakpoint's condition goes", conditions.state.entries.firstOrNull())
    }

    fun testConsolesPauseUnlessAProbeDebugs() {
        assertFalse(SigoRunState.usesBoardPort(project, "jlink"))
        assertFalse(SigoRunState.usesBoardPort(project, "qemu"))
        assertFalse(SigoRunState.usesBoardPort(project, "cmsis-dap"))
        assertTrue(SigoRunState.usesBoardPort(project, "usb-stub"))
        assertTrue(SigoRunState.usesBoardPort(project, "esp-usb-jtag"))
        assertTrue(SigoRunState.usesBoardPort(project, "teensy"))
    }
}
