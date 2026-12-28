package dev.sigo.plugin.debug

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.execution.ui.RunnerLayoutUi
import com.intellij.execution.ui.layout.PlaceInGrid
import com.intellij.icons.AllIcons
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.SuspendPolicy
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProviderBase
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueGroup
import com.intellij.xdebugger.frame.XValueModifier
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XRegularValuePresentation
import com.intellij.xdebugger.ui.XDebugTabLayouter
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.console.SigoConsoleView
import dev.sigo.plugin.debug.memory.SigoDebugContext
import dev.sigo.plugin.debug.memory.SigoDisassemblyPanel
import dev.sigo.plugin.debug.memory.SigoMemoryPanel
import dev.sigo.plugin.debug.memory.hexAddress
import dev.sigo.plugin.debug.memory.parseAddress
import dev.sigo.plugin.debug.peripherals.SigoPeripheralsPanel
import dev.sigo.plugin.debug.runtime.SigoGoroutinesPanel
import dev.sigo.plugin.debug.sizes.SigoSizesPanel
import dev.sigo.plugin.sigoc.bool
import dev.sigo.plugin.sigoc.int
import dev.sigo.plugin.sigoc.str
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * A debug session through `sigoc dap`. The adapter builds, flashes and
 * connects GDB; this maps its threads (goroutines), frames, variables and
 * breakpoints onto the IDE's debugger.
 *
 * [request] is "launch" (program the target first) or "attach"; [arguments]
 * are its DAP arguments ('sigoc gdb' args, cwd, stopOnEntry).
 */
class SigoDebugProcess(
    session: XDebugSession,
    private val handler: SigoDapProcessHandler,
    private val request: String,
    private val arguments: Map<String, Any>,
) : XDebugProcess(session) {
    private val project: Project = session.project
    private val client = DapClient(handler.process.inputStream, handler.process.outputStream, ::onEvent, ::onAdapterClosed)

    /**
     * How the session was started: its run environment, to restart it (a
     * Flash configuration programs the board through it), and its working
     * directory.
     */
    @Volatile var environment: com.intellij.execution.runners.ExecutionEnvironment? = null
    @Volatile var workDir: String = ""

    /** Whether the session programs the board when it starts (launch), as opposed to attaching. */
    val programs: Boolean get() = request == "launch"

    /** Called once GDB is attached (the "initialized" event): programming is done. */
    @Volatile var onAttached: (() -> Unit)? = null

    /** Whether the adapter has asked for breakpoints (the "initialized" event). */
    @Volatile private var configured = false
    private val lineBreakpoints = ConcurrentHashMap<String, MutableList<XLineBreakpoint<*>>>()
    private val functionBreakpoints = mutableListOf<XBreakpoint<SigoFunctionBreakpointProperties>>()
    private val exceptionBreakpoints = mutableListOf<XBreakpoint<*>>()
    /** Breakpoints by the adapter's id, to report which one stopped the target. */
    private val byId = ConcurrentHashMap<Int, XBreakpoint<*>>()
    /** An AI agent's breakpoints in a shared session (sigoc daemon), by the adapter's id. */
    private val agentBreakpoints = ConcurrentHashMap<Int, XLineBreakpoint<*>>()

    private val agentRegistry = SigoAgentBreakpoints.getInstance(project)

    /** Disposed when the session stops: listeners that resend breakpoints. */
    private val disposable = Disposer.newDisposable("SiGo debug session")

    init {
        // The debugger enables its Pause button only when the session says
        // it can pause (the adapter's "pause" request); the default is off.
        session.setPauseActionSupported(true)
        project.messageBus.connect(disposable).subscribe(SigoHitConditions.TOPIC, SigoHitConditions.Listener { bp ->
            when {
                bp is XLineBreakpoint<*> -> pathOf(bp)?.let { path ->
                    if (lineBreakpoints[path]?.let { list -> synchronized(list) { list.any { it === bp } } } == true) sendLineBreakpoints(path)
                }
                bp.type is SigoFunctionBreakpointType -> sendFunctionBreakpoints()
            }
        })
        handler.addProcessListener(object : ProcessListener {
            override fun processTerminated(event: ProcessEvent) {
                Disposer.dispose(disposable)
                removeAgentBreakpoints()
            }
        })
        // Left by a session that ended without cleaning up.
        agentRegistry.removeOrphans()
        handler.beforeStop = {
            runCatching { client.request("disconnect", mapOf("terminateDebuggee" to false)).get(5, TimeUnit.SECONDS) }
        }
    }

    /**
     * The debug console, attached to the adapter's process: build and flash
     * output, the adapter's stderr, and the program's output. The debugger
     * doesn't attach the console it asks for to the process itself.
     */
    override fun createConsole(): ExecutionConsole =
        SigoConsoleView(session.project).also { it.attachToProcess(handler) }

    override fun getEditorsProvider() = EditorsProvider

    /** Adds the Peripherals, Memory, Disassembly, Goroutines and Sizes tabs to the session's debugger UI. */
    override fun createTabLayouter(): XDebugTabLayouter = object : XDebugTabLayouter() {
        override fun registerAdditionalContent(ui: RunnerLayoutUi) {
            fun add(id: String, panel: javax.swing.JComponent, title: String, icon: javax.swing.Icon) {
                val content = ui.createContent(id, panel, title, icon, null)
                content.isCloseable = false
                ui.addContent(content, 0, PlaceInGrid.center, false)
            }
            add("SigoPeripherals", SigoPeripheralsPanel(session, client::request, disposable, { memoryViews }, ::showAddressInMemory),
                SigoBundle.message("debug.peripherals.title"), AllIcons.Nodes.DataTables)
            val memory = SigoMemoryPanel(debugContext, disposable)
            add("SigoMemory", memory, SigoBundle.message("debug.memory.title"), AllIcons.Debugger.Db_array)
            memoryPanel = memory
            memoryContent = ui.findContent("SigoMemory")
            layoutUi = ui
            add("SigoDisassembly", SigoDisassemblyPanel(debugContext, disposable),
                SigoBundle.message("debug.disassembly.title"), AllIcons.Debugger.Frame)
            add("SigoGoroutines", SigoGoroutinesPanel(this@SigoDebugProcess, disposable),
                SigoBundle.message("debug.goroutines.title"), AllIcons.Debugger.Threads)
            add("SigoSizes", SigoSizesPanel(this@SigoDebugProcess), SigoBundle.message("debug.sizes.title"), AllIcons.Actions.ListFiles)
        }
    }

    private var memoryPanel: SigoMemoryPanel? = null
    private var memoryContent: com.intellij.ui.content.Content? = null
    private var layoutUi: RunnerLayoutUi? = null

    /** The memory views' numbers, in tab order. */
    val memoryViews: List<Int> get() = memoryPanel?.viewNumbers.orEmpty()

    /**
     * Shows [value] in memory view [view]: the Memory tab comes forward with
     * the view showing the variable's address. A global's address comes from
     * the image's symbols; anything else's from GDB.
     */
    fun showInMemory(value: Value, view: Int) {
        val path = value.path ?: return
        debugContext.symbols().handle { table, _ -> table?.find(path.removeSurrounding("'"))?.address }.thenCompose { address ->
            if (address != null) return@thenCompose CompletableFuture.completedFuture(address)
            val args = buildMap<String, Any> {
                put("expression", "(unsigned long long)&($path)")
                put("context", "watch")
                val frame = value.pathFrameId.takeIf { it != 0 } ?: debugContext.currentFrame?.id
                frame?.let { put("frameId", it) }
            }
            client.request("evaluate", args).thenApply { body ->
                val result = body.str("result").trim()
                dev.sigo.plugin.debug.memory.parseAddress(result.substringBefore(' ')) ?: throw IllegalArgumentException(result)
            }
        }.whenComplete { address, error ->
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                if (error != null || address == null) {
                    session.reportMessage(SigoBundle.message("debug.memory.show.failed", value.name, messageOf(error ?: IllegalStateException())),
                        com.intellij.openapi.ui.MessageType.ERROR)
                    return@invokeLater
                }
                showAddressInMemory(address, view)
            }
        }
    }

    /** Brings the Memory tab forward with memory view [view] showing [address]. Call on the EDT. */
    fun showAddressInMemory(address: Long, view: Int) {
        memoryContent?.let { layoutUi?.selectAndFocus(it, true, false) }
        memoryPanel?.show(view, address)
    }

    /** What the session's views use to talk to the adapter. */
    val debugContext: SigoDebugContext by lazy { SigoDebugContext(this) }

    /** Selects a thread (goroutine) of the stop in the debugger's frames, at its top frame. */
    fun selectThread(threadId: Int) {
        val stack = (session.suspendContext as? SuspendContext)?.executionStacks
            ?.filterIsInstance<Stack>()?.firstOrNull { it.threadId == threadId } ?: return
        stackTrace(threadId, 0, 1).thenAccept { frames ->
            val top = frames.firstOrNull() ?: return@thenAccept
            ApplicationManager.getApplication().invokeLater {
                if (session.isSuspended) session.setCurrentStackFrame(stack, StackFrame(top), true)
            }
        }
    }

    /** Sends a request to the adapter. */
    fun request(command: String, arguments: Any? = null): CompletableFuture<JsonObject> = client.request(command, arguments)

    override fun doGetProcessHandler(): ProcessHandler = handler

    override fun sessionInitialized() {
        client.start()
        val init = mapOf(
            "clientID" to "jetbrains", "clientName" to "SiGo", "adapterID" to "sigo",
            "linesStartAt1" to true, "columnsStartAt1" to true, "pathFormat" to "path",
            "supportsVariableType" to true,
        )
        client.request("initialize", init).thenAccept {
            client.request(request, arguments).whenComplete { _, error ->
                if (error != null) {
                    session.reportError(SigoBundle.message("debug.error.start", messageOf(error)))
                    handler.destroyProcess()
                }
            }
        }.exceptionally { error ->
            session.reportError(SigoBundle.message("debug.error.start", messageOf(error)))
            handler.destroyProcess()
            null
        }
    }

    private fun onAdapterClosed() {
        if (!session.isStopped) handler.destroyProcess()
    }

    private fun onEvent(event: String, body: JsonObject) {
        when (event) {
            "initialized" -> {
                onAttached?.invoke()
                configure()
            }
            "output" -> output(body)
            "stopped" -> stopped(body)
            // Another client (an AI agent) resumed the shared session's
            // target: the stop the IDE shows is over.
            "continued" -> if (session.isSuspended) session.sessionResumed()
            "breakpoint" -> body.getAsJsonObject("breakpoint")?.let { bp ->
                when (body.str("reason")) {
                    "new" -> addAgentBreakpoint(bp)
                    "removed" -> removeAgentBreakpoint(bp.int("id"))
                    else -> byId[bp.int("id")]?.let { verify(it, bp) }
                }
            }
            "terminated", "exited" -> if (!session.isStopped) handler.destroyProcess()
            "sigo/control" -> control(body)
        }
    }

    /**
     * Who drives the target in a session shared with AI agents (sigoc
     * daemon): "ide" (the user, from a pause, step or reset until they
     * continue or hand control over), "agent", or "" (nobody). Null in a
     * session that isn't shared.
     */
    @Volatile var controller: String? = null
        private set

    /** The AI agents connected to the shared session. */
    @Volatile var agents: Int = 0
        private set

    /** Whether the session is shared with AI agents through the sigoc daemon. */
    val shared: Boolean get() = controller != null

    /** The last stop, for [stopSummary]. */
    @Volatile private var lastStop: JsonObject? = null
    @Volatile private var lastFault: SigoFault? = null

    private fun control(body: JsonObject) {
        val now = body.str("controller")
        val before = controller
        controller = now
        agents = body.int("agents")
        if (before == null || before == now) return
        val text = when (now) {
            "agent" -> SigoBundle.message("debug.control.agent")
            "ide" -> SigoBundle.message("debug.control.ide")
            else -> if (before == "ide") SigoBundle.message("debug.control.released") else null
        }
        text?.let { handler.print(it + "\n", ProcessOutputTypes.SYSTEM) }
    }

    /** Hands run control to the agent without resuming the target. */
    fun handControlToAgent() {
        client.request("sigo/handControl").exceptionally { error ->
            session.reportError(messageOf(error))
            null
        }
    }

    /**
     * The current stop, as text to give an AI agent: why the target stopped,
     * the decoded fault at an exception, and the stopped goroutine's stack.
     */
    fun stopSummary(): CompletableFuture<String> {
        val stop = lastStop ?: return CompletableFuture.completedFuture(SigoBundle.message("debug.ask.running"))
        val thread = threadOf(null)
        return stackTrace(thread, 0, 20).handle { frames, _ ->
            buildString {
                append("The SiGo firmware stopped")
                stop.str("reason").takeIf { it.isNotEmpty() }?.let { append(" (").append(it).append(")") }
                stop.str("description").takeIf { it.isNotEmpty() }?.let { append(": ").append(it) }
                appendLine(".")
                lastFault?.let { appendLine().append(it.report()) }
                if (!frames.isNullOrEmpty()) {
                    appendLine().appendLine("Stack of the stopped goroutine (thread $thread):")
                    frames.forEach { f ->
                        append("  ").append(f.name)
                        if (f.path.isNotEmpty()) append("  ").append(f.path).append(':').append(f.line)
                        appendLine()
                    }
                }
                session.currentStackFrame?.sourcePosition?.let {
                    appendLine().appendLine("Selected in the IDE: ${it.file.path}:${it.line + 1}")
                }
            }
        }
    }

    private fun output(body: JsonObject) {
        val text = body.str("output")
        if (text.isEmpty()) return
        val type = when (body.str("category")) {
            "stderr" -> ProcessOutputTypes.STDERR
            "stdout" -> ProcessOutputTypes.STDOUT
            "telemetry" -> return
            else -> ProcessOutputTypes.SYSTEM
        }
        handler.print(text, type)
    }

    // --- breakpoints ---

    override fun getBreakpointHandlers(): Array<XBreakpointHandler<*>> = buildList {
        GoBreakpoints.lineType()?.let { add(LineHandler(it.javaClass)) }
        add(LineHandler(SigoAsmLineBreakpointType::class.java))
        add(LineHandler(SigoAgentLineBreakpointType::class.java))
        add(FunctionHandler())
        add(ExceptionHandler(SigoPanicBreakpointType::class.java))
        add(ExceptionHandler(SigoHardFaultBreakpointType::class.java))
    }.toTypedArray()

    @Suppress("UNCHECKED_CAST")
    private inner class LineHandler(type: Class<out XBreakpointType<*, *>>) :
        XBreakpointHandler<XLineBreakpoint<XBreakpointProperties<*>>>(type as Class<out XBreakpointType<XLineBreakpoint<XBreakpointProperties<*>>, *>>) {
        override fun registerBreakpoint(breakpoint: XLineBreakpoint<XBreakpointProperties<*>>) {
            // Another board's agent breakpoint (another session's) isn't ours to send.
            if (breakpoint.type is SigoAgentLineBreakpointType && !agentRegistry.owns(this@SigoDebugProcess, breakpoint)) return
            val path = pathOf(breakpoint) ?: return
            lineBreakpoints.getOrPut(path) { mutableListOf() }.let { list ->
                synchronized(list) { list.removeIf { it === breakpoint }; list += breakpoint }
            }
            sendLineBreakpoints(path)
        }

        override fun unregisterBreakpoint(breakpoint: XLineBreakpoint<XBreakpointProperties<*>>, temporary: Boolean) {
            val path = pathOf(breakpoint) ?: return
            lineBreakpoints[path]?.let { list -> synchronized(list) { list.removeIf { it === breakpoint } } }
            // An agent's breakpoint the user removed: sending the file without
            // it tells the agent.
            if (agentBreakpoints.values.removeIf { it === breakpoint }) agentRegistry.forget(breakpoint)
            sendLineBreakpoints(path)
        }
    }

    private inner class FunctionHandler :
        XBreakpointHandler<XBreakpoint<SigoFunctionBreakpointProperties>>(SigoFunctionBreakpointType::class.java) {
        override fun registerBreakpoint(breakpoint: XBreakpoint<SigoFunctionBreakpointProperties>) {
            synchronized(functionBreakpoints) { functionBreakpoints.removeIf { it === breakpoint }; functionBreakpoints += breakpoint }
            sendFunctionBreakpoints()
        }

        override fun unregisterBreakpoint(breakpoint: XBreakpoint<SigoFunctionBreakpointProperties>, temporary: Boolean) {
            synchronized(functionBreakpoints) { functionBreakpoints.removeIf { it === breakpoint } }
            sendFunctionBreakpoints()
        }
    }

    private inner class ExceptionHandler(type: Class<out SigoExceptionBreakpointType>) :
        XBreakpointHandler<XBreakpoint<XBreakpointProperties<*>>>(type) {
        override fun registerBreakpoint(breakpoint: XBreakpoint<XBreakpointProperties<*>>) {
            synchronized(exceptionBreakpoints) { exceptionBreakpoints.removeIf { it === breakpoint }; exceptionBreakpoints += breakpoint }
            sendExceptionBreakpoints()
        }

        override fun unregisterBreakpoint(breakpoint: XBreakpoint<XBreakpointProperties<*>>, temporary: Boolean) {
            synchronized(exceptionBreakpoints) { exceptionBreakpoints.removeIf { it === breakpoint } }
            sendExceptionBreakpoints()
        }
    }

    /**
     * An AI agent set a source breakpoint in the shared session: list it as
     * an agent breakpoint. Registering it sends its file's breakpoints back,
     * with it, which keeps it the agent's.
     */
    private fun addAgentBreakpoint(bp: JsonObject) {
        val id = bp.int("id")
        val path = bp.getAsJsonObject("source")?.str("path").orEmpty()
        val line = bp.int("line")
        if (id == 0 || path.isEmpty() || line <= 0 || agentBreakpoints.containsKey(id)) return
        ApplicationManager.getApplication().invokeLater({
            if (session.isStopped) return@invokeLater
            @Suppress("UNCHECKED_CAST")
            val added = agentRegistry.acquire(this, VfsUtilCore.pathToUrl(path), line - 1) as? XLineBreakpoint<XBreakpointProperties<*>>
                ?: return@invokeLater
            agentBreakpoints[id] = added
            byId[id] = added
            // Listed already by another board's session: the debugger
            // registered it here before this session owned it.
            val list = lineBreakpoints.getOrPut(path) { mutableListOf() }
            val known = synchronized(list) { list.any { it === added } }
            if (!known && added.isEnabled) {
                synchronized(list) { list += added }
                sendLineBreakpoints(path)
            }
        }, project.disposed)
    }

    /** The agent removed its breakpoint [id]. */
    private fun removeAgentBreakpoint(id: Int) {
        val bp = agentBreakpoints.remove(id) ?: return
        byId.remove(id)
        pathOf(bp)?.let { path -> lineBreakpoints[path]?.let { list -> synchronized(list) { list.removeIf { it === bp } } } }
        agentRegistry.release(this, bp)
    }

    /** Agent breakpoints last as long as the sessions that show them. */
    private fun removeAgentBreakpoints() {
        agentBreakpoints.clear()
        agentRegistry.releaseAll(this)
    }

    /** The local path of a line breakpoint's file. */
    private fun pathOf(breakpoint: XLineBreakpoint<*>): String? =
        breakpoint.fileUrl.takeIf { it.startsWith("file://") }?.removePrefix("file://")

    /** Sends every breakpoint, then lets the adapter start the target. */
    private fun configure() {
        configured = true
        val sent = lineBreakpoints.keys.map(::sendLineBreakpoints) + sendFunctionBreakpoints() + sendExceptionBreakpoints()
        CompletableFuture.allOf(*sent.toTypedArray()).handle { _, _ -> client.request("configurationDone") }
    }

    private fun sendLineBreakpoints(path: String): CompletableFuture<*> {
        if (!configured) return CompletableFuture.completedFuture(null)
        val list = lineBreakpoints[path]?.let { synchronized(it) { it.toList() } }.orEmpty()
        // A breakpoint that doesn't suspend only logs (a DAP logpoint), if it logs at all.
        val sent = list.filter { it.suspendPolicy != SuspendPolicy.NONE || it.logExpressionObject != null }
        val hitConditions = SigoHitConditions.getInstance(project)
        val args = mapOf(
            "source" to mapOf("path" to path),
            "breakpoints" to sent.map { bp ->
                buildMap {
                    put("line", bp.line + 1)
                    bp.conditionExpression?.expression?.takeIf { it.isNotBlank() }?.let { put("condition", it) }
                    hitConditions.get(bp)?.let { put("hitCondition", it) }
                    if (bp.suspendPolicy == SuspendPolicy.NONE) {
                        bp.logExpressionObject?.expression?.let { put("logMessage", "{$it}") }
                    }
                }
            },
        )
        return client.request("setBreakpoints", args).thenAccept { body -> verifyAll(sent, body) }
            .exceptionally { error -> sent.forEach { markInvalid(it, messageOf(error)) }; null }
    }

    private fun sendFunctionBreakpoints(): CompletableFuture<*> {
        if (!configured) return CompletableFuture.completedFuture(null)
        val list = synchronized(functionBreakpoints) { functionBreakpoints.toList() }
        val args = mapOf("breakpoints" to list.map { bp ->
            buildMap {
                put("name", bp.properties.function)
                bp.conditionExpression?.expression?.takeIf { it.isNotBlank() }?.let { put("condition", it) }
                bp.properties.hitCondition.takeIf { it.isNotBlank() }?.let { put("hitCondition", it) }
            }
        })
        return client.request("setFunctionBreakpoints", args).thenAccept { body -> verifyAll(list, body) }
            .exceptionally { error -> list.forEach { markInvalid(it, messageOf(error)) }; null }
    }

    private fun sendExceptionBreakpoints(): CompletableFuture<*> {
        if (!configured) return CompletableFuture.completedFuture(null)
        val list = synchronized(exceptionBreakpoints) { exceptionBreakpoints.toList() }
        val filters = list.mapNotNull { (it.type as? SigoExceptionBreakpointType)?.filter }
        return client.request("setExceptionBreakpoints", mapOf("filters" to filters)).thenAccept { body ->
            val results = body.getAsJsonArray("breakpoints")
            list.forEachIndexed { i, bp ->
                val ok = results?.takeIf { i < it.size() }?.get(i)?.asJsonObject?.bool("verified") ?: true
                if (ok) markVerified(bp)
                else markInvalid(bp, SigoBundle.message("debug.breakpoint.exception.missing"))
            }
        }
    }

    /** Records the adapter's answer for each of [sent], in order. */
    private fun verifyAll(sent: List<XBreakpoint<*>>, body: JsonObject) {
        val results = body.getAsJsonArray("breakpoints") ?: JsonArray()
        sent.forEachIndexed { i, bp ->
            val result = if (i < results.size()) results[i].asJsonObject else null
            if (result == null) {
                markInvalid(bp, null)
                return@forEachIndexed
            }
            result.int("id").takeIf { it != 0 }?.let { byId[it] = bp }
            verify(bp, result)
        }
    }

    private fun verify(bp: XBreakpoint<*>, result: JsonObject) {
        if (result.bool("verified")) markVerified(bp)
        else markInvalid(bp, result.str("message").ifEmpty { SigoBundle.message("debug.breakpoint.unverified") })
    }

    private fun markVerified(bp: XBreakpoint<*>) {
        when {
            // The platform's verified icon would hide that it's an agent's.
            bp is XLineBreakpoint<*> && bp.type is SigoAgentLineBreakpointType ->
                session.updateBreakpointPresentation(bp, dev.sigo.plugin.SigoIcons.AGENT_BREAKPOINT, null)
            bp is XLineBreakpoint<*> -> session.setBreakpointVerified(bp)
        }
    }

    /** A line breakpoint shows why it's invalid; others say it in the console. */
    @Suppress("UNCHECKED_CAST")
    private fun markInvalid(bp: XBreakpoint<*>, message: String?) {
        if (bp is XLineBreakpoint<*>) {
            session.setBreakpointInvalid(bp, message)
        } else {
            val name = (bp.type as XBreakpointType<XBreakpoint<*>, *>).getDisplayText(bp)
            handler.print(SigoBundle.message("debug.breakpoint.invalid", name, message.orEmpty()) + "\n", ProcessOutputTypes.STDERR)
        }
    }

    // --- stops ---

    private fun stopped(body: JsonObject) {
        val threadId = body.int("threadId")
        client.request("threads").thenCompose { threads ->
            val list = threads.getAsJsonArray("threads")?.map { it.asJsonObject }.orEmpty()
            val active = list.firstOrNull { it.int("id") == threadId } ?: list.firstOrNull()
            val activeId = active?.int("id") ?: threadId
            stackTrace(activeId, 0, FRAMES).thenApply { frames ->
                SuspendContext(list.map { t ->
                    Stack(t.int("id"), t.str("name"), if (t.int("id") == activeId) frames else null)
                }, activeId)
            }
        }.thenAccept { context ->
            if (!session.isStopped) report(context, body)
        }.exceptionally { error ->
            if (!session.isStopped) {
                LOG.warn("building the stop", error)
                session.positionReached(SuspendContext(emptyList(), threadId))
            }
            null
        }
    }

    private fun report(context: SuspendContext, body: JsonObject) {
        lastStop = body
        lastFault = null
        val reason = body.str("reason")
        val hit = body.getAsJsonArray("hitBreakpointIds")?.mapNotNull { byId[it.asInt] }.orEmpty()
        val breakpoint: XBreakpoint<*>? = when {
            hit.isNotEmpty() -> hit.first()
            reason == "exception" -> synchronized(exceptionBreakpoints) {
                exceptionBreakpoints.firstOrNull { (it.type as? SigoExceptionBreakpointType)?.title == body.str("description") }
                    ?: exceptionBreakpoints.firstOrNull()
            }
            else -> null
        }
        if (breakpoint != null) {
            if (!session.breakpointReached(breakpoint, null, context)) resume(context)
        } else {
            session.positionReached(context)
        }
        if (reason == "exception") explainFault()
    }

    /**
     * At a panic or hard fault stop: prints what it was (the decoded fault
     * registers, the faulting line and its caller) to the debug console and
     * says it in a balloon that links to the faulting line.
     */
    private fun explainFault() {
        client.request("sigo/fault").thenAccept { body ->
            val fault = SigoFault.parse(body)
            lastFault = fault
            handler.print("\n" + fault.report(), ProcessOutputTypes.STDERR)
            val location = fault.location?.takeIf { it.file.isNotEmpty() && it.line > 0 }
            val text = if (location != null) {
                SigoBundle.message("debug.fault.balloon.at", escape(fault.title), escape(location.toString()))
            } else {
                SigoBundle.message("debug.fault.balloon", escape(fault.title))
            }
            ApplicationManager.getApplication().invokeLater({
                if (session.isStopped) return@invokeLater
                session.reportMessage(text, com.intellij.openapi.ui.MessageType.ERROR) { event ->
                    if (event.eventType != javax.swing.event.HyperlinkEvent.EventType.ACTIVATED || location == null) return@reportMessage
                    LocalFileSystem.getInstance().findFileByPath(location.file)?.let { file ->
                        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, file, location.line - 1, 0).navigate(true)
                    }
                }
            }, project.disposed)
        }.exceptionally { error ->
            // An adapter without sigo/fault, or nothing to decode: the stop
            // itself still shows.
            LOG.info("decoding the exception stop: ${messageOf(error)}")
            null
        }
    }

    private fun escape(text: String): String = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(text)

    fun stackTrace(threadId: Int, start: Int, levels: Int): CompletableFuture<List<Frame>> =
        client.request("stackTrace", mapOf("threadId" to threadId, "startFrame" to start, "levels" to levels))
            .thenApply { body -> body.getAsJsonArray("stackFrames")?.map { Frame(it.asJsonObject) }.orEmpty() }

    // --- execution control ---

    private fun threadOf(context: XSuspendContext?): Int =
        ((context ?: session.suspendContext)?.activeExecutionStack as? Stack)?.threadId ?: 1

    private fun command(command: String, context: XSuspendContext?, instruction: Boolean = false) {
        val args = buildMap {
            put("threadId", threadOf(context))
            if (instruction) put("granularity", "instruction")
        }
        client.request(command, args).exceptionally { error ->
            if (session.isStopped) return@exceptionally null
            val message = messageOf(error)
            if (message.contains("hardware breakpoint", ignoreCase = true)) {
                session.reportError(SigoBundle.message("debug.error.hw.breakpoints", message))
            } else {
                session.reportError(message)
            }
            null
        }
    }

    override fun resume(context: XSuspendContext?) {
        lastStop = null
        if (resetOnResume) {
            resetOnResume = false
            reset(false)
            return
        }
        command("continue", context)
    }

    /** Set while the session resumes for a reset: the adapter resets and runs the target. */
    @Volatile private var resetOnResume = false

    /**
     * Resets the target without building or programming it. With [halt] it
     * stops at its reset vector; otherwise it runs from reset, and a
     * suspended session resumes.
     */
    fun resetTarget(halt: Boolean) {
        if (!halt && session.isSuspended) {
            // Resuming through the session keeps the debugger's state right;
            // resume() then asks for the reset instead of a continue.
            resetOnResume = true
            session.resume()
            return
        }
        reset(halt)
    }

    private fun reset(halt: Boolean) {
        client.request("sigo/reset", mapOf("halt" to halt)).exceptionally { error ->
            if (!session.isStopped) session.reportError(SigoBundle.message("debug.reset.failed", messageOf(error)))
            null
        }
    }

    override fun startStepOver(context: XSuspendContext?) = command("next", context, instructionStep.getAndSet(false))

    override fun startStepInto(context: XSuspendContext?) = command("stepIn", context, instructionStep.getAndSet(false))

    /** Set while the session steps one instruction (see [stepInstruction]). */
    private val instructionStep = java.util.concurrent.atomic.AtomicBoolean()

    /**
     * Steps one machine instruction, over calls or [into] them. The step
     * goes through the session, so the debugger's state follows it.
     */
    fun stepInstruction(into: Boolean) {
        if (!session.isSuspended) return
        instructionStep.set(true)
        if (into) session.stepInto() else session.stepOver(false)
    }

    override fun startStepOut(context: XSuspendContext?) = command("stepOut", context)

    override fun startPausing() {
        client.request("pause", mapOf("threadId" to 1)).exceptionally { error ->
            if (!session.isStopped) session.reportError(messageOf(error))
            null
        }
    }

    override fun runToPosition(position: XSourcePosition, context: XSuspendContext?) {
        val location = "${position.file.path}:${position.line + 1}"
        client.request("evaluate", mapOf("expression" to "tbreak $location", "context" to "repl"))
            .thenAccept { resume(context) }
            .exceptionally { error -> session.reportError(messageOf(error)); null }
    }

    /** Resumes until the instruction at [address] is reached (Run to Cursor in the Disassembly tab). */
    fun runToAddress(address: Long) {
        val context = session.suspendContext ?: return
        client.request("evaluate", mapOf("expression" to "tbreak *${hexAddress(address)}", "context" to "repl"))
            .thenAccept { resume(context) }
            .exceptionally { error -> session.reportError(messageOf(error)); null }
    }

    override fun stop() {
        // The process handler disconnects (see init) when it stops.
    }

    override fun getEvaluator(): XDebuggerEvaluator? =
        ((session.currentStackFrame as? StackFrame)?.evaluator)

    // --- the debugger's model ---

    class Frame(val json: JsonObject) {
        val id: Int get() = json.int("id")
        val name: String get() = json.str("name")
        val line: Int get() = json.int("line")
        val path: String get() = json.getAsJsonObject("source")?.str("path").orEmpty()
        /** The frame's program counter, if the adapter reported it. */
        val pc: Long? get() = json.str("instructionPointerReference").takeIf { it.isNotEmpty() }?.let(::parseAddress)
    }

    inner class SuspendContext(private val stacks: List<Stack>, private val activeId: Int) : XSuspendContext() {
        override fun getActiveExecutionStack(): XExecutionStack? = stacks.firstOrNull { it.threadId == activeId } ?: stacks.firstOrNull()

        override fun getExecutionStacks(): Array<XExecutionStack> = stacks.toTypedArray()

        override fun computeExecutionStacks(container: XExecutionStackContainer) {
            container.addExecutionStack(stacks, true)
        }
    }

    inner class Stack(val threadId: Int, name: String, initialFrames: List<Frame>? = null) :
        XExecutionStack(name.ifEmpty { "Thread $threadId" }, AllIcons.Debugger.ThreadSuspended) {
        private val topFrame = initialFrames?.firstOrNull()?.let { StackFrame(it) }
        private val cachedFrames = java.util.concurrent.atomic.AtomicReference(initialFrames)

        override fun getTopFrame(): XStackFrame? = topFrame

        override fun computeStackFrames(firstFrameIndex: Int, container: XStackFrameContainer) {
            if (firstFrameIndex == 0) {
                val initial = cachedFrames.getAndSet(null)
                if (initial != null) {
                    val list = initial.mapIndexed { i, f -> if (i == 0 && topFrame != null) topFrame else StackFrame(f) }
                    container.addStackFrames(list, initial.size < FRAMES)
                    return
                }
            }
            stackTrace(threadId, firstFrameIndex, FRAMES).thenAccept { frames ->
                val list = frames.mapIndexed { i, f -> if (i == 0 && firstFrameIndex == 0 && topFrame != null) topFrame else StackFrame(f) }
                container.addStackFrames(list, frames.size < FRAMES)
            }.exceptionally { error ->
                container.errorOccurred(messageOf(error))
                null
            }
        }
    }

    inner class StackFrame(val frame: Frame) : XStackFrame() {
        val evaluator = Evaluator(frame.id)
        private val position: XSourcePosition? by lazy {
            val file = frame.path.takeIf { it.isNotEmpty() }?.let { LocalFileSystem.getInstance().findFileByPath(it) }
            if (file != null && frame.line > 0) XDebuggerUtil.getInstance().createPosition(file, frame.line - 1) else null
        }

        override fun getSourcePosition(): XSourcePosition? = position

        override fun getEvaluator(): XDebuggerEvaluator = evaluator

        override fun getEqualityObject(): Any = frame.name

        override fun customizePresentation(component: ColoredTextContainer) {
            component.append(frame.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
            if (frame.path.isNotEmpty()) {
                component.append("  ${frame.path.substringAfterLast('/')}:${frame.line}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
            component.setIcon(AllIcons.Debugger.Frame)
        }

        override fun computeChildren(node: XCompositeNode) {
            client.request("scopes", mapOf("frameId" to frame.id)).thenAccept { body ->
                val scopes = body.getAsJsonArray("scopes")?.map { it.asJsonObject }.orEmpty()
                // Locals come first and open; other scopes (registers) are groups.
                val (locals, others) = scopes.partition { it.str("presentationHint") == "locals" || it.str("name") == "Locals" }
                val groups = XValueChildrenList()
                others.forEach { groups.addTopGroup(Scope(it.str("name"), it.int("variablesReference"))) }
                val first = locals.firstOrNull()
                if (first == null) {
                    node.addChildren(groups, true)
                    return@thenAccept
                }
                variables(first.int("variablesReference")).thenAccept { list ->
                    val children = XValueChildrenList()
                    list.forEach { children.add(Value(it, first.int("variablesReference"))) }
                    node.addChildren(children, false)
                    node.addChildren(groups, true)
                }.exceptionally { error -> node.setErrorMessage(messageOf(error)); null }
            }.exceptionally { error -> node.setErrorMessage(messageOf(error)); null }
        }
    }

    fun variables(reference: Int): CompletableFuture<List<JsonObject>> =
        client.request("variables", mapOf("variablesReference" to reference))
            .thenApply { body -> body.getAsJsonArray("variables")?.map { it.asJsonObject }.orEmpty() }

    inner class Scope(name: String, private val reference: Int) : XValueGroup(name) {
        override fun computeChildren(node: XCompositeNode) {
            variables(reference).thenAccept { list ->
                val children = XValueChildrenList()
                list.forEach { children.add(Value(it, reference)) }
                node.addChildren(children, true)
            }.exceptionally { error -> node.setErrorMessage(messageOf(error)); null }
        }
    }

    /**
     * A variable or an evaluation's result. [parent] is the variables
     * reference it was listed under (to set it), or 0 for an expression
     * evaluated in [frameId].
     */
    inner class Value(
        private val json: JsonObject,
        private val parent: Int,
        private val frameId: Int = 0,
        private val expression: String? = null,
    ) : XNamedValue(json.str("name").ifEmpty { expression.orEmpty() }) {
        private val reference: Int get() = json.int("variablesReference")

        /**
         * An expression for the variable itself (the adapter's evaluateName),
         * when there is one: its address is where a memory view shows it.
         */
        val path: String? get() = json.str("evaluateName").ifEmpty { expression.orEmpty() }.ifEmpty { null }

        /** The frame [path] is evaluated in; 0 for the selected frame. */
        val pathFrameId: Int get() = frameId

        override fun computePresentation(node: XValueNode, place: XValuePlace) {
            val value = json.str("value").ifEmpty { json.str("result") }
            node.setPresentation(null, XRegularValuePresentation(value, json.str("type").ifEmpty { null }), reference > 0)
        }

        override fun computeChildren(node: XCompositeNode) {
            if (reference <= 0) {
                node.addChildren(XValueChildrenList.EMPTY, true)
                return
            }
            variables(reference).thenAccept { list ->
                val children = XValueChildrenList()
                list.forEach { children.add(Value(it, reference, frameId)) }
                node.addChildren(children, true)
            }.exceptionally { error -> node.setErrorMessage(messageOf(error)); null }
        }

        override fun getModifier(): XValueModifier = object : XValueModifier() {
            override fun setValue(expression: com.intellij.xdebugger.XExpression, callback: XModificationCallback) {
                val future = if (parent > 0) {
                    client.request("setVariable", mapOf("variablesReference" to parent, "name" to name, "value" to expression.expression))
                } else {
                    client.request("setExpression", mapOf("expression" to (this@Value.expression ?: name), "value" to expression.expression, "frameId" to frameId))
                }
                future.thenAccept { body ->
                    json.addProperty("value", body.str("value"))
                    callback.valueModified()
                }.exceptionally { error -> callback.errorOccurred(messageOf(error)); null }
            }
        }
    }

    inner class Evaluator(private val frameId: Int) : XDebuggerEvaluator() {
        override fun evaluate(expression: String, callback: XEvaluationCallback, expressionPosition: XSourcePosition?) {
            client.request("evaluate", mapOf("expression" to expression, "frameId" to frameId, "context" to "watch"))
                .thenAccept { body ->
                    body.addProperty("name", expression)
                    callback.evaluated(Value(body, 0, frameId, expression))
                }
                .exceptionally { error -> callback.errorOccurred(messageOf(error)); null }
        }

        override fun getExpressionRangeAtOffset(project: Project, document: Document, offset: Int, sideEffectsAllowed: Boolean): TextRange? {
            val text = document.charsSequence
            if (offset !in text.indices || !isIdentifier(text[offset])) return null
            var start = offset
            while (start > 0 && (isIdentifier(text[start - 1]) || text[start - 1] == '.')) start--
            var end = offset
            while (end < text.length && isIdentifier(text[end])) end++
            return TextRange(start, end)
        }

        private fun isIdentifier(c: Char) = c.isLetterOrDigit() || c == '_'
    }

    object EditorsProvider : XDebuggerEditorsProviderBase() {
        override fun getFileType(): FileType = PlainTextFileType.INSTANCE

        override fun createExpressionCodeFragment(
            project: Project, text: String, context: com.intellij.psi.PsiElement?, isPhysical: Boolean,
        ): com.intellij.psi.PsiFile =
            com.intellij.psi.PsiFileFactory.getInstance(project).createFileFromText("sigo-expression.txt", PlainTextFileType.INSTANCE, text)
    }

    companion object {
        private val LOG = logger<SigoDebugProcess>()
        private const val FRAMES = 64

        fun messageOf(error: Throwable): String {
            var e: Throwable = error
            while ((e is java.util.concurrent.CompletionException || e is java.util.concurrent.ExecutionException) && e.cause != null) e = e.cause!!
            return e.message ?: e.toString()
        }
    }
}

/** Every session of [project] that runs through `sigoc dap`. */
fun sigoSessions(project: Project): List<XDebugSession> =
    XDebuggerManager.getInstance(project).debugSessions.filter { it.debugProcess is SigoDebugProcess }
