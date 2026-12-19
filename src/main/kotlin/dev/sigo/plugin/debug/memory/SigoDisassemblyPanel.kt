package dev.sigo.plugin.debug.memory

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.ApplicationManager

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.ex.EditorGutterComponentEx
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.util.IconLoader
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
 * at an address the user goes to), with instruction breakpoints and
 * stepping by instruction.
 *
 * The gutter works as a source editor's does. It numbers each instruction
 * with its source line; clicking a number sets or removes an instruction
 * breakpoint, drawn over the number; and while the session is suspended, the
 * row under the mouse offers Run to Cursor. Double-clicking a row or Jump to
 * Source opens the source. A row naming the file comes before the
 * instructions of each file, and for sources other than assembly a row with
 * the source text comes before each source line's instructions.
 */
class SigoDisassemblyPanel(private val context: SigoDebugContext, parent: Disposable) : JPanel(BorderLayout()) {
    private val document = EditorFactory.getInstance().createDocument("")
    private val editor: Editor = EditorFactory.getInstance().createViewer(document, context.session.project)
    private val addressField = JBTextField(24).apply {
        emptyText.text = SigoBundle.message("debug.memory.address.hint")
        addActionListener { goTo(text) }
    }
    private val status = JBLabel()

    /** The function shown: its range, and each line's instruction address (null for other rows). */
    /**
     * The listing: blocks of code (a function, or code between functions)
     * in address order. Blocks before and after are read as the view nears
     * either end, so the listing scrolls through the image.
     */
    private val blocks = ArrayDeque<Block>()
    /** The lines each block renders to, in order. */
    private var blockLines: List<Int> = emptyList()
    private var loadingBefore = false
    private var loadingAfter = false
    /** Counts listings, so a block read for an earlier one is dropped. */
    private var generation = 0
    private var lineAddresses: List<Long?> = emptyList()
    /** Each line's source location: an instruction's own, or for another row the one it introduces. */
    private var lineSources: List<SourceLocation?> = emptyList()
    private var follow = true

    private var pcHighlighter: RangeHighlighter? = null
    /** The hovered row's faint breakpoint and Run to Cursor button. */
    private var hoverHighlighter: RangeHighlighter? = null
    private var hoverLine = -1
    private val breakpointHighlighters = mutableListOf<RangeHighlighter>()
    /** Instruction breakpoints, and whether the adapter could set each. */
    private val breakpoints = linkedMapOf<Long, Boolean>()

    init {
        // The session's resources are disposed on whichever thread sees the
        // adapter exit; an editor is released on the EDT. The tab outlives
        // the session, so the released editor leaves it too: a released
        // editor's component paints only a placeholder fill.
        Disposer.register(parent) {
            ApplicationManager.getApplication().invokeLater {
                if (editor.isDisposed) return@invokeLater
                remove(editor.component)
                revalidate()
                repaint()
                EditorFactory.getInstance().releaseEditor(editor)
            }
        }
        editor.settings.apply {
            isLineNumbersShown = true
            isFoldingOutlineShown = true
            isLineMarkerAreaShown = true
            additionalLinesCount = 0
            isCaretRowShown = true
            isUseSoftWraps = false
        }
        editor.addEditorMouseListener(object : EditorMouseListener {
            override fun mouseClicked(event: EditorMouseEvent) {
                val line = event.logicalPosition.line
                when (event.area) {
                    EditorMouseEventArea.LINE_NUMBERS_AREA -> {
                        val address = lineAddresses.getOrNull(line) ?: return
                        toggleBreakpoint(address)
                        event.consume()
                    }
                    EditorMouseEventArea.EDITING_AREA -> if (event.mouseEvent.clickCount == 2 && openSource(line)) event.consume()
                    else -> {}
                }
            }

            override fun mouseExited(event: EditorMouseEvent) = showHover(-1, inLineNumbers = false)
        }, parent)
        editor.addEditorMouseMotionListener(object : EditorMouseMotionListener {
            override fun mouseMoved(event: EditorMouseEvent) {
                showHover(event.logicalPosition.line, inLineNumbers = event.area == EditorMouseEventArea.LINE_NUMBERS_AREA)
            }
        }, parent)
        editor.gutter.setLineNumberConverter(SourceLineNumbers())
        // Lay the gutter out as a source editor's from the start: the icon
        // area holds the Run to Cursor button before it first appears.
        (editor.gutter as? EditorGutterComponentEx)?.setInitialIconAreaWidth(AllIcons.Actions.RunToCursor.iconWidth + JBUI.scale(4))

        // Jump to Source (F4 by default) opens the caret row's source.
        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) {
                openSource(editor.caretModel.logicalPosition.line)
            }
        }.registerCustomShortcutSet(
            ActionManager.getInstance().getAction(IdeActions.ACTION_EDIT_SOURCE).shortcutSet,
            editor.contentComponent,
            parent,
        )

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
        editor.scrollingModel.addVisibleAreaListener({ loadNearEdges() }, parent)

        context.session.addSessionListener(object : XDebugSessionListener {
            override fun sessionPaused() = onEdt { if (follow) showExecutionPoint() else highlightPc() }
            override fun stackFrameChanged() = onEdt { if (follow) showExecutionPoint() else highlightPc() }
            override fun sessionResumed() = onEdt {
                clearPc()
                showHover(-1, inLineNumbers = false)
            }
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
        if (blocks.any { pc >= it.start && pc < it.end }) highlightPc() else load(pc)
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

    /** Lists the function holding [address], and what is around it as the view scrolls. */
    private fun load(address: Long, scrollTo: Long? = null) {
        val gen = ++generation
        loadingBefore = false
        loadingAfter = false
        context.request("sigo/disassemble", mapOf("address" to hexAddress(address))).whenComplete { body, error ->
            onEdt {
                if (gen != generation) return@onEdt
                if (error != null) {
                    showError(messageOf(error))
                    return@onEdt
                }
                status.text = ""
                blocks.clear()
                blocks.add(Block(body))
                render()
                if (scrollTo != null) scrollToAddress(scrollTo, center = false)
                highlightPc()
                loadNearEdges()
            }
        }
    }

    /** Reads the block before or after the listing when the view is within a page of either end. */
    private fun loadNearEdges() {
        if (blocks.isEmpty() || editor.isDisposed) return
        val area = editor.scrollingModel.visibleArea
        val lineHeight = editor.lineHeight
        val firstVisible = area.y / lineHeight
        val lastVisible = (area.y + area.height) / lineHeight
        val page = maxOf(area.height / lineHeight, 1)
        if (firstVisible < page && !loadingBefore && blocks.first().start > 0 && !blocks.first().atStart) loadBefore()
        if (lastVisible > document.lineCount - page && !loadingAfter && !blocks.last().atEnd) loadAfter()
    }

    private fun loadBefore() {
        val gen = generation
        val first = blocks.first()
        loadingBefore = true
        context.request("sigo/disassemble", mapOf("address" to hexAddress(first.start), "before" to true)).whenComplete { body, error ->
            onEdt {
                if (gen != generation) return@onEdt
                loadingBefore = false
                val block = body?.let(::Block)
                if (error != null || block == null || block.start >= first.start) {
                    // Nothing before: the start of memory, or unreadable.
                    blocks.firstOrNull()?.atStart = true
                    return@onEdt
                }
                // Lines added above the view move it down as many lines.
                val before = document.lineCount
                val offset = editor.scrollingModel.verticalScrollOffset
                blocks.addFirst(block)
                if (blocks.size > MAX_BLOCKS) blocks.removeLast()
                render()
                val added = blockLines.first()
                editor.scrollingModel.disableAnimation()
                editor.scrollingModel.scrollVertically(offset + added * editor.lineHeight)
                editor.scrollingModel.enableAnimation()
                highlightPc(scroll = false)
                if (document.lineCount != before) loadNearEdges()
            }
        }
    }

    private fun loadAfter() {
        val gen = generation
        val last = blocks.last()
        loadingAfter = true
        context.request("sigo/disassemble", mapOf("address" to hexAddress(last.end))).whenComplete { body, error ->
            onEdt {
                if (gen != generation) return@onEdt
                loadingAfter = false
                val block = body?.let(::Block)
                if (error != null || block == null || block.end <= last.end) {
                    blocks.lastOrNull()?.atEnd = true
                    return@onEdt
                }
                val offset = editor.scrollingModel.verticalScrollOffset
                blocks.addLast(block)
                // Lines dropped above the view move it up as many lines.
                val dropped = if (blocks.size > MAX_BLOCKS) blockLines.first().also { blocks.removeFirst() } else 0
                render()
                if (dropped > 0) {
                    editor.scrollingModel.disableAnimation()
                    editor.scrollingModel.scrollVertically(maxOf(0, offset - dropped * editor.lineHeight))
                    editor.scrollingModel.enableAnimation()
                }
                highlightPc(scroll = false)
                loadNearEdges()
            }
        }
    }

    /** Renders the blocks into the document. */
    private fun render() {
        val text = StringBuilder()
        val addresses = mutableListOf<Long?>()
        val sources = mutableListOf<SourceLocation?>()
        val dimLines = mutableListOf<Int>()
        val counts = mutableListOf<Int>()
        fun line(s: String, address: Long?, source: SourceLocation?, dim: Boolean) {
            if (addresses.isNotEmpty()) text.append('\n')
            if (dim) dimLines += addresses.size
            text.append(s)
            addresses += address
            sources += source
        }
        ApplicationManager.getApplication().runReadAction {
            for (block in blocks) {
                val linesBefore = addresses.size
                line(if (block.name.isEmpty()) "${hexAddress(block.start)}:" else "${block.name}:", null, null, dim = true)
                var lastSource: SourceLocation? = null
                for (instruction in block.instructions) {
                    val path = instruction.str("path")
                    val number = instruction.int("line")
                    val source = if (path.isNotEmpty() && number > 0) SourceLocation(path, number) else null
                    if (source != null && source != lastSource) {
                        if (source.path != lastSource?.path) {
                            line("${source.path.substringAfterLast('/')}:", null, source, dim = true)
                        }
                        if (!isAssembly(source.path)) {
                            val code = sourceText(source.path, source.line)
                            if (code.isNotEmpty()) line("    $code", null, source, dim = true)
                        }
                        lastSource = source
                    }
                    val address = parseAddress(instruction.str("address")) ?: continue
                    line(formatInstruction(address, instruction), address, source, dim = false)
                }
                counts += addresses.size - linesBefore
            }
        }
        blockLines = counts
        lineAddresses = addresses
        lineSources = sources
        editor.markupModel.removeAllHighlighters()
        hoverHighlighter = null
        hoverLine = -1
        breakpointHighlighters.clear()
        ApplicationManager.getApplication().runWriteAction { document.setText(text) }
        val dimAttributes = TextAttributes().apply { foregroundColor = UIUtil.getContextHelpForeground() }
        for (l in dimLines) {
            editor.markupModel.addLineHighlighter(l, HighlighterLayer.SYNTAX, dimAttributes)
        }
        pcHighlighter = null
        showBreakpoints()
        // The line numbers now go up to this listing's largest source line.
        (editor.gutter as? EditorGutterComponentEx)?.revalidateMarkup()
    }

    /** A block of the listing, as sigo/disassemble returned it. */
    private class Block(body: JsonObject) {
        val name = body.str("name")
        val start = body.get("start")?.asLong ?: 0
        val end = body.get("end")?.asLong ?: 0
        val instructions = body.getAsJsonArray("instructions")?.map { it.asJsonObject }.orEmpty()
        /** Nothing more can be read before or after this block. */
        var atStart = false
        var atEnd = false
    }

    /** Opens the source of [line], if it has one. */
    private fun openSource(line: Int): Boolean {
        val source = lineSources.getOrNull(line) ?: return false
        val file = LocalFileSystem.getInstance().findFileByPath(source.path) ?: return false
        OpenFileDescriptor(context.session.project, file, source.line - 1, 0).navigate(true)
        return true
    }

    /** Numbers each instruction row with its source line, and leaves the other rows blank. */
    private inner class SourceLineNumbers : LineNumberConverter {
        override fun convert(editor: Editor, lineNumber: Int): Int? =
            if (lineAddresses.getOrNull(lineNumber - 1) != null) lineSources.getOrNull(lineNumber - 1)?.line else null

        override fun getMaxLineNumber(editor: Editor): Int? = lineSources.maxOfOrNull { it?.line ?: 0 }
    }

    /**
     * Shows, on instruction row [line], what a source editor shows under the
     * mouse: a faint breakpoint over the line number while the mouse is on
     * it, and while the session is suspended a Run to Cursor button.
     */
    private fun showHover(line: Int, inLineNumbers: Boolean) {
        val address = lineAddresses.getOrNull(line)
        val ghost = address != null && inLineNumbers && address !in breakpoints
        val runTo = address != null && context.session.isSuspended
        val key = if (address == null) -1 else line * 4 + (if (ghost) 1 else 0) + (if (runTo) 2 else 0)
        if (key == hoverLine) return
        hoverLine = key
        hoverHighlighter?.let { if (it.isValid) editor.markupModel.removeHighlighter(it) }
        hoverHighlighter = null
        if (address == null || (!ghost && !runTo)) return
        val h = editor.markupModel.addLineHighlighter(line, HighlighterLayer.LAST, null)
        h.gutterIconRenderer = if (ghost) HoverBreakpointIcon(address) else RunToCursorIcon(address)
        hoverHighlighter = h
    }

    /** The faint breakpoint over a hovered line number. */
    private class HoverBreakpointIcon(private val address: Long) : GutterIconRenderer() {
        override fun getIcon(): Icon = IconLoader.getTransparentIcon(AllIcons.Debugger.Db_set_breakpoint, 0.5f)
        override fun getAlignment() = Alignment.LINE_NUMBERS
        override fun getTooltipText(): String = SigoBundle.message("debug.disassembly.breakpoint.add", hexAddress(address))
        override fun equals(other: Any?) = other is HoverBreakpointIcon && other.address == address
        override fun hashCode() = address.hashCode()
    }

    /** Run to Cursor on a hovered instruction row. */
    private inner class RunToCursorIcon(private val address: Long) : GutterIconRenderer() {
        override fun getIcon(): Icon = AllIcons.Actions.RunToCursor
        override fun getAlignment() = Alignment.RIGHT
        override fun getTooltipText(): String = SigoBundle.message("debug.disassembly.run.to", hexAddress(address))
        override fun isNavigateAction() = true
        override fun getClickAction(): AnAction = object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) {
                (context.session.debugProcess as? SigoDebugProcess)?.runToAddress(address)
            }
        }
        override fun equals(other: Any?) = other is RunToCursorIcon && other.address == address
        override fun hashCode() = address.hashCode()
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

    private fun highlightPc(scroll: Boolean = true) {
        clearPc()
        val pc = context.currentFrame?.pc ?: return
        val line = lineAddresses.indexOf(pc).takeIf { it >= 0 } ?: return
        val attributes = EditorColorsManager.getInstance().globalScheme.getAttributes(DebuggerColors.EXECUTIONPOINT_ATTRIBUTES)
        pcHighlighter = editor.markupModel.addLineHighlighter(line, DebuggerColors.EXECUTION_LINE_HIGHLIGHTERLAYER, attributes)
        if (follow && scroll) scrollToAddress(pc, center = true)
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
        showHover(-1, inLineNumbers = false)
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
        override fun getAlignment() = Alignment.LINE_NUMBERS
        override fun getTooltipText(): String = SigoBundle.message("debug.disassembly.breakpoint", hexAddress(address))
        override fun equals(other: Any?) = other is BreakpointIcon && other.address == address && other.verified == verified
        override fun hashCode() = address.hashCode() * 31 + verified.hashCode()
    }

    private data class SourceLocation(val path: String, val line: Int)

    companion object {
        private fun onEdt(block: () -> Unit) = ApplicationManager.getApplication().invokeLater(block)

        /** The most blocks the listing holds; those farthest from the view go first. */
        private const val MAX_BLOCKS = 12

        /** Whether [path] is assembly, where each instruction is its own source line. */
        private fun isAssembly(path: String): Boolean =
            path.substringAfterLast('.', "").lowercase() in setOf("s", "asm")
    }
}
