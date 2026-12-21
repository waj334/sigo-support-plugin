package dev.sigo.plugin.debug

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.ui.XBreakpointCustomPropertiesPanel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.COLUMNS_SHORT
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoIcons
import dev.sigo.plugin.project.SigoProjectService
import javax.swing.Icon
import javax.swing.JComponent

/**
 * Line breakpoints in .go files are the Go plugin's own (its gutter sets
 * them, Delve or not), so a SiGo session takes those: this finds their type.
 */
object GoBreakpoints {
    const val GO_LINE_BREAKPOINT_ID = "DlvLineBreakpoint"

    @Suppress("UNCHECKED_CAST")
    fun lineType(): XLineBreakpointType<XBreakpointProperties<*>>? =
        XBreakpointType.EXTENSION_POINT_NAME.extensionList.firstOrNull { it.id == GO_LINE_BREAKPOINT_ID }
            as? XLineBreakpointType<XBreakpointProperties<*>>
}

/** Line breakpoints in assembly sources (.s and .S) of SiGo projects. */
class SigoAsmLineBreakpointType : XLineBreakpointType<XBreakpointProperties<*>>("SigoAsmLineBreakpoint", SigoBundle.message("debug.breakpoint.asm")) {
    override fun createBreakpointProperties(file: VirtualFile, line: Int): XBreakpointProperties<*>? = null

    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean =
        file.extension in ASM_EXTENSIONS && SigoProjectService.getInstance(project).isConfigured

    companion object {
        val ASM_EXTENSIONS = setOf("s", "S")
    }
}

/**
 * A source line breakpoint an AI agent set in a debug session it shares
 * with the IDE (`sigoc daemon`). The session adds and removes these as the
 * agent does; the user may change its condition or remove it, which the
 * agent is told. They last as long as the session.
 */
class SigoAgentLineBreakpointType :
    XLineBreakpointType<XBreakpointProperties<*>>("SigoAgentLineBreakpoint", SigoBundle.message("debug.breakpoint.agent")) {
    override fun createBreakpointProperties(file: VirtualFile, line: Int): XBreakpointProperties<*>? = null

    // The gutter sets the user's own breakpoints, never these.
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean = false

    override fun getEnabledIcon(): Icon = SigoIcons.AGENT_BREAKPOINT

    override fun getDisabledIcon(): Icon = SigoIcons.AGENT_BREAKPOINT_DISABLED

    override fun getDisplayText(breakpoint: XLineBreakpoint<XBreakpointProperties<*>>): String =
        SigoBundle.message("debug.breakpoint.agent.description", super.getDisplayText(breakpoint))
}

class SigoFunctionBreakpointProperties : XBreakpointProperties<SigoFunctionBreakpointProperties>() {
    @Attribute("function")
    var function: String = ""

    /** A hit condition, as [SigoHitConditions] describes; empty for none. */
    @Attribute("hitCondition")
    var hitCondition: String = ""

    override fun getState(): SigoFunctionBreakpointProperties = this

    override fun loadState(state: SigoFunctionBreakpointProperties) {
        function = state.function
        hitCondition = state.hitCondition
    }
}

/** The function breakpoint's hit condition, in the breakpoint's properties. */
class SigoFunctionBreakpointPanel(private val project: Project) : XBreakpointCustomPropertiesPanel<XBreakpoint<SigoFunctionBreakpointProperties>>() {
    private val field = JBTextField().apply {
        emptyText.text = SigoBundle.message("debug.hit.condition.empty")
    }
    private val panel = panel {
        row(SigoBundle.message("debug.hit.condition.label")) {
            cell(field).columns(COLUMNS_SHORT)
                .comment(SigoBundle.message("debug.hit.condition.comment"))
        }
    }

    override fun getComponent(): JComponent = panel

    override fun loadFrom(breakpoint: XBreakpoint<SigoFunctionBreakpointProperties>) {
        field.text = breakpoint.properties.hitCondition
    }

    override fun saveTo(breakpoint: XBreakpoint<SigoFunctionBreakpointProperties>) {
        val text = field.text.trim()
        if (SigoHitConditions.problem(text) != null || text == breakpoint.properties.hitCondition) return
        breakpoint.properties.hitCondition = text
        // The platform doesn't see properties change: tell running sessions.
        project.messageBus.syncPublisher(SigoHitConditions.TOPIC).hitConditionChanged(breakpoint)
    }
}

/** A breakpoint on a function by name; main.<name> names the main package's. */
class SigoFunctionBreakpointType :
    XBreakpointType<XBreakpoint<SigoFunctionBreakpointProperties>, SigoFunctionBreakpointProperties>(
        "SigoFunctionBreakpoint", SigoBundle.message("debug.breakpoint.function"),
    ) {
    override fun getDisplayText(breakpoint: XBreakpoint<SigoFunctionBreakpointProperties>): String =
        breakpoint.properties.function

    override fun isAddBreakpointButtonVisible(): Boolean = true

    override fun addBreakpoint(project: Project, parentComponent: JComponent?): XBreakpoint<SigoFunctionBreakpointProperties>? {
        val name = Messages.showInputDialog(
            project, SigoBundle.message("debug.breakpoint.function.prompt"),
            SigoBundle.message("debug.breakpoint.function"), null,
        )?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val properties = SigoFunctionBreakpointProperties().also { it.function = name }
        return XDebuggerManager.getInstance(project).breakpointManager.addBreakpoint(this, properties)
    }

    override fun createProperties(): SigoFunctionBreakpointProperties = SigoFunctionBreakpointProperties()

    override fun createCustomPropertiesPanel(project: Project): XBreakpointCustomPropertiesPanel<XBreakpoint<SigoFunctionBreakpointProperties>> =
        SigoFunctionBreakpointPanel(project)
}

/** Stops on what `sigoc dap` offers as an exception filter: [filter]. */
abstract class SigoExceptionBreakpointType(id: String, title: String, val filter: String) :
    XBreakpointType<XBreakpoint<XBreakpointProperties<*>>, XBreakpointProperties<*>>(id, title) {
    override fun getDisplayText(breakpoint: XBreakpoint<XBreakpointProperties<*>>): String = title

    override fun createDefaultBreakpoint(creator: XBreakpointCreator<XBreakpointProperties<*>>): XBreakpoint<XBreakpointProperties<*>> =
        creator.createBreakpoint(null).also { it.isEnabled = true }
}

class SigoPanicBreakpointType :
    SigoExceptionBreakpointType("SigoPanicBreakpoint", SigoBundle.message("debug.breakpoint.panic"), "panic")

class SigoHardFaultBreakpointType :
    SigoExceptionBreakpointType("SigoHardFaultBreakpoint", SigoBundle.message("debug.breakpoint.hardfault"), "hardfault")

/** The source line breakpoint types a SiGo session handles. */
fun isSigoLineBreakpoint(breakpoint: XBreakpoint<*>): Boolean =
    breakpoint is XLineBreakpoint<*> && (breakpoint.type.id == GoBreakpoints.GO_LINE_BREAKPOINT_ID ||
        breakpoint.type is SigoAsmLineBreakpointType || breakpoint.type is SigoAgentLineBreakpointType)
