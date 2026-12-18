package dev.sigo.plugin.debug.memory

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.ui.DebuggerColors
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.debug.SigoDebugProcess
import dev.sigo.plugin.sigoc.int
import dev.sigo.plugin.sigoc.str
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.Icon
import javax.swing.JPanel

/**
 * The debugger's Disassembly tab: the function at the execution point (or
 * at an address the user goes to), with its source lines interleaved,
 * instruction breakpoints in the gutter, and stepping by instruction.
 */
class SigoDisassemblyPanel(private val context: SigoDebugContext, parent: Disposable) : JPanel(BorderLayout()) {
    private val document = EditorFactory.getInstance().createDocument("")
    private val editor: Editor = EditorFactory.getInstance().createViewer(document, context.session.project)
    private val addressField = JBTextField(24).apply {
        emptyText.text = SigoBundle.message("debug.memory.address.hint")
        addActionListener { goTo(text) }
    }
    private val status = JBLabel()

    /** The function shown: its range, and each line's instruction address (null for source lines). */
    private var start = 0L
    private var end = 0L
    private var lineAddresses: List<Long?> = emptyList()
    private var follow = true

    private var pcHighlighter: RangeHighlighter? = null
    private val breakpointHighlighters = mutableListOf<RangeHighlighter>()
    /** Instruction breakpoints, and whether the adapter could set each. */
    private val breakpoints = linkedMapOf<Long, Boolean>()

    init {
        // The session's resources are disposed on whichever thread sees the
        // adapter exit; an editor is released on the EDT.
        Disposer.register(parent) {
            ApplicationManager.getApplication().invokeLater {
                if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
            }
        }
        editor.settings.apply {
            isLineNumbersShown = false
            isFoldingOutlineShown = false
            isLineMarkerAreaShown = true
            additionalLinesCount = 0
            isCaretRowShown = true
            isUseSoftWraps = false
        }
        editor.addEditorMouseListener(object : EditorMouseListener {
            override fun mouseClicked(event: EditorMouseEvent) {
                if (event.area != EditorMouseEventArea.LINE_MARKERS_AREA && event.area != EditorMouseEventArea.ANNOTATIONS_AREA &&
                    event.area != EditorMouseEventArea.LINE_NUMBERS_AREA
                ) return
                val address = lineAddresses.getOrNull(event.logicalPosition.line) ?: return
                toggleBreakpoint(address)
                event.consume()
            }
        }, parent)

        val actions = DefaultActionGroup(
            object : DumbAwareToggleAction(SigoBundle.message("debug.disassembly.follow"), null, AllIcons.Debugger.Frame) {
                override fun isSelected(e: AnActionEvent) = follow
                override fun setSelected(e: AnActionEvent, state: Boolean) {
                    follow = state
                    if (state) showExecutionPoint()
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            },
            stepAction(SigoBundle.message("debug.disassembly.step.over"), AllIcons.Actions.TraceOver, into = false),
            stepAction(SigoBundle.message("debug.disassembly.step.into"), AllIcons.Actions.TraceInto, into = true),
        )
        val toolbar = ActionManager.getInstance().createActionToolbar("SigoDisassembly", actions, true)
        toolbar.targetComponent = this
        val top = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0))
        top.add(toolbar.component)
        top.add(JBLabel(SigoBundle.message("debug.disassembly.goto")))
        top.add(addressField)
        top.add(status)
        add(top, BorderLayout.NORTH)
        add(editor.component, BorderLayout.CENTER)

        context.session.addSessionListener(object : XDebugSessionListener {
            override fun sessionPaused() = onEdt { if (follow) showExecutionPoint() else highlightPc() }
            override fun stackFrameChanged() = onEdt { if (follow) showExecutionPoint() else highlightPc() }
            override fun sessionResumed() = onEdt { clearPc() }
            override fun sessionStopped() = onEdt { clearPc() }
        }, parent)
    }

    private fun stepAction(text: String, icon: Icon, into: Boolean) = object : DumbAwareAction(text, null, icon) {
        override fun actionPerformed(e: AnActionEvent) {
            (context.session.debugProcess as? SigoDebugProcess)?.stepInstruction(into)
        }
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = context.session.isSuspended
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private fun showExecutionPoint() {
        val pc = context.currentFrame?.pc ?: return
        if (pc in start until end) highlightPc() else load(pc)
    }

    private fun goTo(text: String) {
        if (text.isBlank()) return
        follow = false
        context.resolve(text).whenComplete { address, error ->
            onEdt {
                if (error != null) showError(messageOf(error)) else load(address, scrollTo = address)
            }
        }
    }

    /** Disassembles the function holding [address]. */
    private fun load(address: Long, scrollTo: Long? = null) {
        context.request("sigo/disassemble", mapOf("address" to hexAddress(address))).whenComplete { body, error ->
            onEdt {
                if (error != null) {
                    showError(messageOf(error))
                    return@onEdt
                }
                show(body)
                if (scrollTo != null) scrollToAddress(scrollTo, center = false)
                highlightPc()
            }
        }
    }

    private fun show(body: JsonObject) {
        status.text = ""
        start = body.get("start")?.asLong ?: 0
        end = body.get("end")?.asLong ?: 0
        val name = body.str("name")
        val text = StringBuilder()
        val addresses = mutableListOf<Long?>()
        val sourceLines = mutableListOf<Int>()
        fun line(s: String, address: Long?) {
            if (addresses.isNotEmpty()) text.append('\n')
            text.append(s)
            addresses += address
        }
        line(if (name.isEmpty()) "${hexAddress(start)}:" else "$name:", null)
        sourceLines += 0
        var lastSource: Pair<String, Int>? = null
        val instructions = body.getAsJsonArray("instructions")?.map { it.asJsonObject }.orEmpty()
        ApplicationManager.getApplication().runReadAction {
            for (instruction in instructions) {
                val path = instruction.str("path")
                val number = instruction.int("line")
                if (path.isNotEmpty() && number > 0 && lastSource != path to number) {
                    lastSource = path to number
                    sourceLines += addresses.size
                    line("${path.substringAfterLast('/')}:$number    ${sourceText(path, number)}", null)
                }
                val address = parseAddress(instruction.str("address")) ?: continue
                line(formatInstruction(address, instruction), address)
            }
        }
        lineAddresses = addresses
        editor.markupModel.removeAllHighlighters()
        breakpointHighlighters.clear()
        ApplicationManager.getApplication().runWriteAction { document.setText(text) }
        val sourceAttributes = TextAttributes().apply { foregroundColor = UIUtil.getContextHelpForeground() }
        for (l in sourceLines) {
            editor.markupModel.addLineHighlighter(l, HighlighterLayer.SYNTAX, sourceAttributes)
        }
        pcHighlighter = null
        showBreakpoints()
    }

    /** "  0x00007ff4  dff8d0a0  ldr.w   r10, [pc, #208]" */
    private fun formatInstruction(address: Long, instruction: JsonObject): String {
        val asm = instruction.str("instruction")
        val mnemonic = asm.substringBefore('\t')
        val operands = asm.substringAfter('\t', "").replace('\t', ' ')
        return "  ${hexAddress(address)}  ${instruction.str("bytes").padEnd(9)} ${mnemonic.padEnd(8)}$operands"
    }

    private fun sourceText(path: String, line: Int): String {
        val file = LocalFileSystem.getInstance().findFileByPath(path) ?: return ""
        val doc = FileDocumentManager.getInstance().getDocument(file) ?: return ""
        if (line < 1 || line > doc.lineCount) return ""
        return doc.getText(com.intellij.openapi.util.TextRange(doc.getLineStartOffset(line - 1), doc.getLineEndOffset(line - 1))).trim()
    }

    private fun highlightPc() {
        clearPc()
        val pc = context.currentFrame?.pc ?: return
        val line = lineAddresses.indexOf(pc).takeIf { it >= 0 } ?: return
        val attributes = EditorColorsManager.getInstance().globalScheme.getAttributes(DebuggerColors.EXECUTIONPOINT_ATTRIBUTES)
        pcHighlighter = editor.markupModel.addLineHighlighter(line, DebuggerColors.EXECUTION_LINE_HIGHLIGHTERLAYER, attributes)
        if (follow) scrollToAddress(pc, center = true)
    }

    private fun clearPc() {
        pcHighlighter?.let { editor.markupModel.removeHighlighter(it) }
        pcHighlighter = null
    }

    private fun scrollToAddress(address: Long, center: Boolean) {
        val line = lineAddresses.indexOfFirst { it != null && it >= address }.takeIf { it >= 0 } ?: return
        editor.caretModel.moveToLogicalPosition(LogicalPosition(line, 0))
        editor.scrollingModel.scrollTo(LogicalPosition(line, 0), if (center) ScrollType.CENTER else ScrollType.MAKE_VISIBLE)
    }

    private fun showError(message: String) {
        status.foreground = JBColor.RED
        status.text = message
    }

    // --- instruction breakpoints ---

    private fun toggleBreakpoint(address: Long) {
        if (breakpoints.remove(address) == null) breakpoints[address] = true
        sendBreakpoints()
        showBreakpoints()
    }

    private fun sendBreakpoints() {
        val sent = breakpoints.keys.toList()
        val args = mapOf("breakpoints" to sent.map { mapOf("instructionReference" to hexAddress(it)) })
        context.request("setInstructionBreakpoints", args).whenComplete { body, error ->
            onEdt {
                val results = body?.getAsJsonArray("breakpoints")
                sent.forEachIndexed { i, address ->
                    if (address in breakpoints) {
                        breakpoints[address] = error == null &&
                            (results?.takeIf { i < it.size() }?.get(i)?.asJsonObject?.get("verified")?.asBoolean ?: true)
                    }
                }
                if (error != null) showError(messageOf(error))
                showBreakpoints()
            }
        }
    }

    private fun showBreakpoints() {
        breakpointHighlighters.forEach { if (it.isValid) editor.markupModel.removeHighlighter(it) }
        breakpointHighlighters.clear()
        for ((address, verified) in breakpoints) {
            val line = lineAddresses.indexOf(address).takeIf { it >= 0 } ?: continue
            val h = editor.markupModel.addLineHighlighter(line, HighlighterLayer.ADDITIONAL_SYNTAX, null)
            h.gutterIconRenderer = BreakpointIcon(address, verified)
            breakpointHighlighters += h
        }
    }

    private class BreakpointIcon(private val address: Long, private val verified: Boolean) : GutterIconRenderer() {
        override fun getIcon(): Icon = if (verified) AllIcons.Debugger.Db_set_breakpoint else AllIcons.Debugger.Db_invalid_breakpoint
        override fun getTooltipText(): String = SigoBundle.message("debug.disassembly.breakpoint", hexAddress(address))
        override fun equals(other: Any?) = other is BreakpointIcon && other.address == address && other.verified == verified
        override fun hashCode() = address.hashCode() * 31 + verified.hashCode()
    }

    companion object {
        private fun onEdt(block: () -> Unit) = ApplicationManager.getApplication().invokeLater(block)
    }
}
