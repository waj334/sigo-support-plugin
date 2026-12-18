package dev.sigo.plugin

import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerManagerListener
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import com.intellij.xdebugger.impl.ui.tree.nodes.XValuePresentationUtil
import dev.sigo.plugin.debug.GoBreakpoints
import dev.sigo.plugin.debug.SigoFunctionBreakpointProperties
import dev.sigo.plugin.debug.SigoFunctionBreakpointType
import dev.sigo.plugin.debug.SigoDebugProcess
import dev.sigo.plugin.debug.SigoHitConditions
import dev.sigo.plugin.debug.memory.SigoMemoryPanel
import dev.sigo.plugin.debug.runtime.GoroutineReport
import dev.sigo.plugin.debug.runtime.HeapStats
import dev.sigo.plugin.debug.sizes.SizesReport
import dev.sigo.plugin.debug.memory.hexAddress
import dev.sigo.plugin.debug.memory.parseAddress
import java.util.concurrent.TimeUnit
import dev.sigo.plugin.debug.SigoPanicBreakpointType
import dev.sigo.plugin.run.SigoRunConfiguration
import dev.sigo.plugin.run.SigoRunConfigurationType
import dev.sigo.plugin.settings.SigoSettings
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.Icon

/**
 * Debugs a QEMU firmware the way the IDE does: a SiGo Debug configuration
 * under the Debug executor, the Go plugin's line breakpoints, a hit
 * condition, a function breakpoint and the panic breakpoint, read through
 * the debugger's frames, variables and evaluator. Runs when SIGOC names
 * sigoc and the chip repository is next to its SiGo checkout (or at
 * SIGO_CHIP_DIR), and qemu-system-arm is installed.
 */
class SigoDebugSessionTest : BasePlatformTestCase() {
    private val sigoc = System.getenv("SIGOC")?.let { Paths.get(it) }?.takeIf { Files.isRegularFile(it) }
    private val chip: Path? = (System.getenv("SIGO_CHIP_DIR")?.let { Paths.get(it) }
        ?: sigoc?.toAbsolutePath()?.parent?.parent?.parent?.resolve("chip"))
        ?.takeIf { Files.isDirectory(it.resolve("arm/cortexm/platform/qemu/mps2an500")) }
    private val added = mutableListOf<XBreakpoint<*>>()

    override fun tearDown() {
        try {
            for (session in XDebuggerManager.getInstance(project).debugSessions) {
                session.stop()
                Disposer.dispose(session.runContentDescriptor)
            }
            val manager = XDebuggerManager.getInstance(project).breakpointManager
            runWriteAction { added.forEach(manager::removeBreakpoint) }
            SigoSettings.getInstance().sigocPath = ""
        } finally {
            super.tearDown()
        }
    }

    fun testDebugSession() {
        val sigoc = sigoc ?: return
        val chip = chip ?: return
        if (System.getenv("PATH").orEmpty().split(':').none { Files.isExecutable(Paths.get(it, "qemu-system-arm")) }) return
        SigoSettings.getInstance().sigocPath = sigoc.toString()

        val dir = Files.createTempDirectory("sigo-debug-session")
        Files.writeString(dir.resolve("go.mod"), "module example.com/sessiontest\n\ngo 1.27\n\nrequire pkg.si-go.dev/chip v0.0.0\n\nreplace pkg.si-go.dev/chip => $chip\n")
        Files.writeString(dir.resolve("main.go"), FIRMWARE)
        Files.writeString(dir.resolve("target.yaml"), "cpu: mps2an500\nfloat: hardfp\nopt: \"0\"\noutput: firmware.elf\nflash:\n  programmer: qemu\n")
        val main = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir.resolve("main.go"))!!

        // Breakpoints, as the gutter and the Breakpoints dialog make them.
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        val lineType = GoBreakpoints.lineType()!!
        lateinit var worker: XLineBreakpoint<*>
        lateinit var tally: XLineBreakpoint<*>
        runWriteAction {
            worker = manager.addLineBreakpoint(lineType, main.url, 13, lineType.createBreakpointProperties(main, 13))
            worker.setCondition("id == 2")
            tally = manager.addLineBreakpoint(lineType, main.url, 20, lineType.createBreakpointProperties(main, 20))
            val properties = SigoFunctionBreakpointProperties().also { it.function = "main.workersDone" }
            added += listOf(worker, tally, manager.addBreakpoint(SigoFunctionBreakpointType::class.java.let { type ->
                com.intellij.xdebugger.breakpoints.XBreakpointType.EXTENSION_POINT_NAME.findExtension(type)!!
            }, properties))
            val panicType = com.intellij.xdebugger.breakpoints.XBreakpointType.EXTENSION_POINT_NAME.findExtension(SigoPanicBreakpointType::class.java)!!
            if (manager.getBreakpoints(panicType).isEmpty()) added += manager.addBreakpoint(panicType, null)
            manager.getBreakpoints(panicType).forEach { it.isEnabled = true }
        }
        SigoHitConditions.getInstance(project).set(tally, "== 3")

        // The session, as the Debug button starts it.
        val pauses = AtomicInteger()
        val sessionRef = AtomicReference<XDebugSession>()
        project.messageBus.connect(testRootDisposable).subscribe(XDebuggerManager.TOPIC, object : XDebuggerManagerListener {
            override fun processStarted(debugProcess: XDebugProcess) {
                sessionRef.set(debugProcess.session)
                debugProcess.session.addSessionListener(object : XDebugSessionListener {
                    override fun sessionPaused() {
                        pauses.incrementAndGet()
                    }
                })
            }
        })
        val config = SigoRunConfigurationType.getInstance().debug.createTemplateConfiguration(project) as SigoRunConfiguration
        config.options.workDir = dir.toString()
        config.options.useActiveTarget = false
        config.options.configFile = dir.resolve("target.yaml").toString()
        val executor = DefaultDebugExecutor.getDebugExecutorInstance()
        val env = ExecutionEnvironmentBuilder.create(project, executor, config).build()
        env.runner.execute(env)

        var seen = 0
        fun awaitPause(what: String): XDebugSession {
            waitFor(what, 240) { pauses.get() > seen }
            seen = pauses.get()
            return sessionRef.get()
        }

        // The conditional breakpoint: worker 2, on its goroutine.
        var session = awaitPause("worker's breakpoint")
        // The toolbar's Pause button is enabled.
        assertTrue((session as com.intellij.xdebugger.impl.XDebugSessionImpl).isPauseActionSupported)
        // The debug console shows sigoc's build output (DAP output events).
        val console = session.consoleView as com.intellij.execution.impl.ConsoleViewImpl
        waitFor("build output in the console", 10) {
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
            console.flushDeferredText()
            "Build duration" in console.text
        }
        var frame = session.currentStackFrame!!
        assertEquals(13, frame.sourcePosition!!.line)
        assertEquals("2", evaluate(frame, "id"))
        val stacks = executionStacks(session.suspendContext!!)
        assertTrue(stacks.map { it.displayName }.toString(), stacks.size >= 4)
        val workerStack = session.suspendContext!!.activeExecutionStack!!.displayName
        assertTrue(variables(frame).toString(), "id" in variables(frame))

        // Step over: the next line, on the same goroutine.
        session.stepOver(false)
        session = awaitPause("step")
        assertEquals(14, session.currentStackFrame!!.sourcePosition!!.line)
        assertEquals(workerStack.substringBefore(" ["), session.suspendContext!!.activeExecutionStack!!.displayName.substringBefore(" ["))

        // tally's third call only.
        session.resume()
        session = awaitPause("tally's breakpoint")
        frame = session.currentStackFrame!!
        assertEquals(20, frame.sourcePosition!!.line)
        assertEquals("3", evaluate(frame, "n"))

        // The disassembly and memory views' requests: the function at the
        // pc, addresses from numbers, symbols and expressions.
        val process = session.debugProcess as SigoDebugProcess
        val context = process.debugContext
        val pc = context.currentFrame!!.pc!!
        val listing = context.request("sigo/disassemble", mapOf("address" to hexAddress(pc))).get(30, TimeUnit.SECONDS)
        val start = listing.get("start").asLong
        assertTrue(listing.toString(), pc >= start && pc < listing.get("end").asLong)
        val instructions = listing.getAsJsonArray("instructions").map { it.asJsonObject }
        assertTrue(instructions.any { parseAddress(it.get("address").asString) == pc })
        assertTrue(instructions.any { it.get("path")?.asString?.endsWith("main.go") == true && it.get("line")?.asInt == 20 })
        val name = listing.get("name").asString
        assertEquals(pc, context.resolve(hexAddress(pc)).get(30, TimeUnit.SECONDS))
        assertEquals(start, context.resolve(name).get(30, TimeUnit.SECONDS))
        assertEquals(name + "+0x" + java.lang.Long.toHexString(pc - start), context.symbols().get(30, TimeUnit.SECONDS).describe(pc))
        val nAddress = context.resolve("&n").get(30, TimeUnit.SECONDS)
        // n is 3: its memory holds 3, as a 32-bit little-endian int.
        val read = context.request("readMemory", mapOf("memoryReference" to hexAddress(nAddress), "count" to 4)).get(30, TimeUnit.SECONDS)
        val bytes = java.util.Base64.getDecoder().decode(read.get("data").asString)
        assertEquals("n at ${hexAddress(nAddress)}", 3L, SigoMemoryPanel.word(bytes, 0, 4))

        // One instruction: the pc moves, in the same function.
        process.stepInstruction(into = false)
        session = awaitPause("an instruction step")
        val stepped = context.currentFrame!!.pc!!
        assertTrue("pc ${hexAddress(pc)} -> ${hexAddress(stepped)}", stepped != pc && stepped - pc <= 4)

        // The function breakpoint.
        session.resume()
        session = awaitPause("workersDone")
        frame = session.currentStackFrame!!
        assertEquals("6", evaluate(frame, "count"))
        println("workersDone(count = 6) at ${frame.sourcePosition}")

        // The Goroutines tab's requests: the stop's goroutines, with the
        // stacks' high-water marks, and the heap.
        val report = GoroutineReport.parse(process.request("sigo/goroutines").get(30, TimeUnit.SECONDS))
        assertTrue(report.toString(), report.peaks && report.goroutines.size >= 2)
        val current = report.goroutines.single { it.current }
        assertTrue(current.toString(), current.core == 0 && current.stackUsed != null && current.stackPeak != null)
        assertTrue(current.toString(), current.stackPeak!! >= current.stackUsed!! && current.stackPeak!! <= current.stackSize)
        val parked = report.goroutines.first { !it.current && it.core == null }
        assertTrue(parked.toString(), parked.location.isNotEmpty() && parked.stackPeak != null)
        val heap = HeapStats.parse(process.request("sigo/heap").get(30, TimeUnit.SECONDS))
        assertTrue(heap.toString(), heap.used > 0 && heap.total >= heap.used)
        process.request("sigo/resetStackPeaks").get(30, TimeUnit.SECONDS)
        // Double-clicking a goroutine selects it in the frames.
        // Its thread is the one GDB names after it.
        val parkedThread = parked.threadId!!
        val parkedStack = executionStacks(session.suspendContext!!).filterIsInstance<SigoDebugProcess.Stack>().single { it.threadId == parkedThread }
        assertTrue(parkedStack.displayName, parkedStack.displayName.startsWith(parked.function))
        process.selectThread(parkedThread)
        waitFor("goroutine ${parked.id} (thread $parkedThread) selected", 30) {
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
            ((session as com.intellij.xdebugger.impl.XDebugSessionImpl).currentExecutionStack as? SigoDebugProcess.Stack)?.threadId == parkedThread
        }

        // The Sizes tab's request: the image's regions, sections and sized
        // symbols, with main.main declared in the example's main.go.
        val sizes = SizesReport.parse(process.request("sigo/sizes").get(60, TimeUnit.SECONDS))
        val image = sizes.images.single()
        assertTrue(image.toString().take(500), image.primary && image.error.isEmpty() && sizes.combinedRegions == null)
        assertTrue(image.regions.toString(), image.regions.any { it.used > 0 && it.size > 0 })
        assertTrue(image.sections.toString(), image.sections.any { it.name == ".text" && it.exec })
        val mainMain = image.symbols.single { it.name == "main.main" }
        assertTrue(mainMain.toString(), mainMain.isFunction && mainMain.section == ".text" && mainMain.path.endsWith("/main.go") && mainMain.line > 0)
        assertEquals(image.symbols.sortedByDescending { it.size }.map { it.size }, image.symbols.map { it.size })

        // The panic.
        session.resume()
        session = awaitPause("the panic")
        assertTrue(session.currentStackFrame.toString(), session.isSuspended)

        println("stopped at the panic in ${session.currentStackFrame}")

        // Reset and halt: the CPU at its reset handler, with no goroutines.
        process.resetTarget(halt = true)
        session = awaitPause("the reset")
        waitFor("the reset handler's frame", 30) { context.currentFrame?.name?.contains("Reset") == true }
        assertEquals(1, executionStacks(session.suspendContext!!).size)

        // Reset and run: the program starts over, to worker 2's breakpoint.
        process.resetTarget(halt = false)
        session = awaitPause("worker's breakpoint after the reset")
        waitFor("worker's breakpoint after the reset", 60) { session.currentStackFrame?.sourcePosition?.line == 13 }
        assertEquals("2", evaluate(session.currentStackFrame!!, "id"))
        session.stop()
        waitFor("the session to end", 30) { session.isStopped }
        Disposer.dispose(session.runContentDescriptor)
    }

    fun testStartErrorMessage() {
        // An apostrophe in a MessageFormat pattern quotes what follows it.
        assertEquals("Couldn't start debugging: boom", dev.sigo.plugin.SigoBundle.message("debug.error.start", "boom"))
    }

    private fun waitFor(what: String, seconds: Int, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + seconds * 1000L
        while (!done()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what")
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(20)
        }
    }

    private fun executionStacks(context: XSuspendContext): List<XExecutionStack> {
        val result = AtomicReference<List<XExecutionStack>>()
        context.computeExecutionStacks(object : XSuspendContext.XExecutionStackContainer {
            override fun addExecutionStack(stacks: MutableList<out XExecutionStack>, last: Boolean) {
                if (last) result.set(stacks.toList())
            }

            override fun errorOccurred(errorMessage: String) = fail(errorMessage)
        })
        waitFor("threads", 30) { result.get() != null }
        return result.get()
    }

    private fun variables(frame: XStackFrame): Map<String, XValue> {
        val result = AtomicReference<Map<String, XValue>>()
        val collected = mutableMapOf<String, XValue>()
        frame.computeChildren(object : XCompositeNode {
            override fun addChildren(children: XValueChildrenList, last: Boolean) {
                for (i in 0 until children.size()) collected[children.getName(i)] = children.getValue(i)
                if (last) result.set(collected.toMap())
            }

            override fun tooManyChildren(remaining: Int) {}
            override fun setAlreadySorted(alreadySorted: Boolean) {}
            override fun setErrorMessage(errorMessage: String) = fail(errorMessage)
            override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) = fail(errorMessage)
            override fun setMessage(message: String, icon: Icon?, attributes: SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) {}
        })
        waitFor("variables", 30) { result.get() != null }
        return result.get()
    }

    private fun evaluate(frame: XStackFrame, expression: String): String {
        val value = AtomicReference<XValue>()
        frame.evaluator!!.evaluate(expression, object : XDebuggerEvaluator.XEvaluationCallback {
            override fun evaluated(result: XValue) = value.set(result)
            override fun errorOccurred(errorMessage: String) = fail("$expression: $errorMessage")
        }, null)
        waitFor("evaluating $expression", 30) { value.get() != null }
        val text = AtomicReference<String>()
        value.get().computePresentation(object : XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) = text.set(value)
            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) =
                text.set(XValuePresentationUtil.computeValueText(presentation))
            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) {}
        }, XValuePlace.TREE)
        waitFor("$expression's value", 30) { text.get() != null }
        return text.get()
    }

    companion object {
        private val FIRMWARE = """
            package main

            import (
            	_ "pkg.si-go.dev/chip/arm/cortexm/platform/qemu/mps2an500"
            )

            //go:noinline
            func workersDone(count int) {
            	println("workers done:", count)
            }

            //go:noinline
            func worker(ready chan<- int, hold <-chan struct{}, done chan<- bool, id int) {
            	ready <- id
            	<-hold
            	done <- true
            }

            //go:noinline
            func tally(n int) int {
            	return n * 2
            }

            func main() {
            	ready := make(chan int, 3)
            	hold := make(chan struct{})
            	done := make(chan bool, 3)
            	for i := 1; i <= 3; i++ {
            		go worker(ready, hold, done, i)
            	}
            	got := 0
            	for i := 0; i < 3; i++ {
            		got += <-ready
            	}
            	close(hold)
            	for i := 0; i < 3; i++ {
            		<-done
            	}
            	for i := 1; i <= 5; i++ {
            		got += tally(i) - 2*i
            	}
            	workersDone(got)
            	panic("done")
            }
        """.trimIndent() + "\n"
    }
}
