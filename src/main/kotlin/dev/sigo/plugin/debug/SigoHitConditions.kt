package dev.sigo.plugin.debug

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.ex.EditorGutterComponentEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.InputValidatorEx
import com.intellij.openapi.ui.Messages
import com.intellij.util.messages.Topic
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointListener
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.project.SigoProjectService
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Hit conditions of the line breakpoints a SiGo session handles. The Go
 * plugin owns the type of .go line breakpoints, so their properties can't
 * hold one: this keeps them, by breakpoint, in the workspace file.
 *
 * A hit condition is what `sigoc dap` takes: N (stop from the Nth hit on),
 * or ==, !=, >, >=, <, <= or % and N.
 */
@Service(Service.Level.PROJECT)
@State(name = "SigoHitConditions", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class SigoHitConditions(private val project: Project) : PersistentStateComponent<SigoHitConditions.Saved> {
    @Tag("entry")
    class Entry {
        @Attribute("url") var url: String = ""
        @Attribute("line") var line: Int = 0
        @Attribute("condition") var condition: String = ""
    }

    class Saved {
        @XCollection(style = XCollection.Style.v2)
        var entries: MutableList<Entry> = mutableListOf()
    }

    /** A breakpoint's hit condition changed: a line breakpoint's here, or a function breakpoint's properties. */
    fun interface Listener {
        fun hitConditionChanged(breakpoint: XBreakpoint<*>)
    }

    private val conditions: MutableMap<XLineBreakpoint<*>, String> = Collections.synchronizedMap(IdentityHashMap())
    /** Saved entries not matched to a breakpoint yet: breakpoints load lazily. */
    private var unmatched: List<Entry> = emptyList()

    init {
        project.messageBus.connect().subscribe(XBreakpointListener.TOPIC, object : XBreakpointListener<XBreakpoint<*>> {
            override fun breakpointRemoved(breakpoint: XBreakpoint<*>) {
                if (breakpoint is XLineBreakpoint<*>) conditions.remove(breakpoint)
            }
        })
    }

    fun get(breakpoint: XLineBreakpoint<*>): String? {
        match()
        return conditions[breakpoint]
    }

    fun set(breakpoint: XLineBreakpoint<*>, condition: String?) {
        match()
        val text = condition?.trim().orEmpty()
        val old = if (text.isEmpty()) conditions.remove(breakpoint) else conditions.put(breakpoint, text)
        if (old != text.ifEmpty { null }) project.messageBus.syncPublisher(TOPIC).hitConditionChanged(breakpoint)
    }

    private fun match() {
        val pending = synchronized(this) { unmatched.also { unmatched = emptyList() } }
        if (pending.isEmpty()) return
        val lines = XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints
            .filterIsInstance<XLineBreakpoint<*>>().filter(::isSigoLineBreakpoint)
        for (entry in pending) {
            lines.firstOrNull { it.fileUrl == entry.url && it.line == entry.line }?.let { conditions[it] = entry.condition }
        }
    }

    override fun getState(): Saved {
        match()
        val entries = synchronized(conditions) {
            conditions.map { (bp, condition) -> Entry().also { it.url = bp.fileUrl; it.line = bp.line; it.condition = condition } }
        }
        return Saved().also { it.entries = entries.toMutableList() }
    }

    override fun loadState(state: Saved) {
        conditions.clear()
        synchronized(this) { unmatched = state.entries.toList() }
    }

    companion object {
        @Topic.ProjectLevel
        val TOPIC: Topic<Listener> = Topic(Listener::class.java, Topic.BroadcastDirection.NONE)

        private val SYNTAX = Regex("""^\s*(==|=|!=|>=|>|<=|<|%)?\s*(\d+)\s*$""")

        fun getInstance(project: Project): SigoHitConditions = project.service()

        /** Why [text] isn't a hit condition, or null if it is one (or is empty). */
        fun problem(text: String): String? {
            if (text.isBlank()) return null
            val match = SYNTAX.matchEntire(text) ?: return SigoBundle.message("debug.hit.condition.invalid")
            if (match.groupValues[1] == "%" && match.groupValues[2].toLongOrNull() == 0L) return SigoBundle.message("debug.hit.condition.invalid")
            return null
        }

        fun validator(): InputValidatorEx = object : InputValidatorEx {
            override fun getErrorText(inputString: String): String? = problem(inputString)
        }
    }
}

/**
 * Edits the hit condition of the SiGo line breakpoint on a line: the line
 * the gutter menu opened on, or the caret's.
 */
class SigoHitConditionAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val breakpoint = breakpointOf(e)
        e.presentation.isEnabledAndVisible = breakpoint != null
        if (breakpoint != null) {
            val condition = e.project?.let { SigoHitConditions.getInstance(it).get(breakpoint) }
            e.presentation.text = if (condition == null) SigoBundle.message("action.Sigo.HitCondition.text")
            else SigoBundle.message("action.Sigo.HitCondition.set", condition)
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val breakpoint = breakpointOf(e) ?: return
        val conditions = SigoHitConditions.getInstance(project)
        val text = Messages.showInputDialog(
            project, SigoBundle.message("debug.hit.condition.prompt"), SigoBundle.message("debug.hit.condition.title"),
            null, conditions.get(breakpoint).orEmpty(), SigoHitConditions.validator(),
        ) ?: return
        conditions.set(breakpoint, text)
    }

    private fun breakpointOf(e: AnActionEvent): XLineBreakpoint<*>? {
        val project = e.project ?: return null
        if (!SigoProjectService.getInstance(project).isConfigured) return null
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return null
        val line = e.getData(EditorGutterComponentEx.LOGICAL_LINE_AT_CURSOR) ?: editor.caretModel.logicalPosition.line
        return XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints
            .filterIsInstance<XLineBreakpoint<*>>()
            .firstOrNull { isSigoLineBreakpoint(it) && it.fileUrl == file.url && it.line == line }
    }
}
