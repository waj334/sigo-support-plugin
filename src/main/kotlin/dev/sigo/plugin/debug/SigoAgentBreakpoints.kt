package dev.sigo.plugin.debug

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint

/**
 * AI agents' line breakpoints in the IDE, shared by the debug sessions
 * that show them. With several boards debugged at once (one session each),
 * an agent breakpoint for every board appears in each session: it is one
 * breakpoint in the list, owned by each session that showed it, and leaves
 * the list when the last of them lets it go. A session ignores agent
 * breakpoints it doesn't own: they belong to another board.
 */
@Service(Service.Level.PROJECT)
class SigoAgentBreakpoints(private val project: Project) {
    private val owners = HashMap<XLineBreakpoint<*>, MutableSet<Any>>()

    /** The breakpoint [owner] is adding, while the debugger registers it. */
    private var adding: Pair<Any, String>? = null

    /**
     * The agent breakpoint at [url] and [line] (0-based) for [owner]: the one
     * listed already, or a new one. Call on the EDT.
     */
    fun acquire(owner: Any, url: String, line: Int): XLineBreakpoint<*>? {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val type = XBreakpointType.EXTENSION_POINT_NAME.findExtension(SigoAgentLineBreakpointType::class.java) ?: return null
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        val existing = manager.getBreakpoints(SigoAgentLineBreakpointType::class.java)
            .firstOrNull { it.fileUrl == url && it.line == line }
        val bp = existing ?: run {
            synchronized(owners) { adding = owner to "$url:$line" }
            try {
                WriteAction.compute<XLineBreakpoint<*>, RuntimeException> { manager.addLineBreakpoint(type, url, line, null) }
            } finally {
                synchronized(owners) { adding = null }
            }
        }
        synchronized(owners) { owners.getOrPut(bp) { mutableSetOf() } += owner }
        return bp
    }

    /** Whether [owner] shows [bp]: a session sends only agent breakpoints it owns. */
    fun owns(owner: Any, bp: XLineBreakpoint<*>): Boolean = synchronized(owners) {
        owners[bp]?.contains(owner) == true || adding == owner to "${bp.fileUrl}:${bp.line}"
    }

    /** [owner] no longer shows [bp]: it leaves the list when nobody does. */
    fun release(owner: Any, bp: XLineBreakpoint<*>) {
        val last = synchronized(owners) {
            val set = owners[bp] ?: return
            set -= owner
            if (set.isEmpty()) owners.remove(bp)
            set.isEmpty()
        }
        if (last) remove(listOf(bp))
    }

    /** [owner]'s session ended: it lets go of all its agent breakpoints. */
    fun releaseAll(owner: Any) {
        val gone = synchronized(owners) {
            owners.values.forEach { it -= owner }
            owners.filterValues { it.isEmpty() }.keys.toList().onEach { owners.remove(it) }
        }
        remove(gone)
        removeOrphans()
    }

    /** The user removed [bp]: no session shows it any longer. */
    fun forget(bp: XLineBreakpoint<*>) {
        synchronized(owners) { owners.remove(bp) }
    }

    /** Removes agent breakpoints no session owns: left by sessions that ended without cleaning up. */
    fun removeOrphans() {
        ApplicationManager.getApplication().invokeLater({
            val manager = XDebuggerManager.getInstance(project).breakpointManager
            val left = manager.getBreakpoints(SigoAgentLineBreakpointType::class.java).filter { bp ->
                synchronized(owners) { owners[bp].isNullOrEmpty() && adding?.second != "${bp.fileUrl}:${bp.line}" }
            }
            if (left.isNotEmpty()) WriteAction.run<RuntimeException> { left.forEach(manager::removeBreakpoint) }
        }, project.disposed)
    }

    private fun remove(list: List<XLineBreakpoint<*>>) {
        if (list.isEmpty()) return
        ApplicationManager.getApplication().invokeLater({
            val manager = XDebuggerManager.getInstance(project).breakpointManager
            WriteAction.run<RuntimeException> { list.forEach(manager::removeBreakpoint) }
        }, project.disposed)
    }

    companion object {
        fun getInstance(project: Project): SigoAgentBreakpoints = project.service()
    }
}
