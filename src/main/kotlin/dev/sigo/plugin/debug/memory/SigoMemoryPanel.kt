package dev.sigo.plugin.debug.memory

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.MessageType
import com.intellij.ui.JBColor
import dev.sigo.plugin.debug.tableScrollPane
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.xdebugger.XDebugSessionListener
import dev.sigo.plugin.SigoBundle
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.util.Base64
import java.util.concurrent.CompletableFuture
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/**
 * The debugger's Memory tab: up to [MAX_VIEWS] memory views, each showing a
 * range in hex and ASCII from an address, a symbol or an expression, read
 * again on every stop.
 */
class SigoMemoryPanel(private val context: SigoDebugContext, private val parent: Disposable) : JPanel(BorderLayout()) {
    private val tabs = JBTabbedPane()
    private val views = mutableListOf<MemoryView>()

    init {
        val actions = DefaultActionGroup(
            object : DumbAwareAction(SigoBundle.message("debug.memory.add"), null, AllIcons.General.Add) {
                override fun actionPerformed(e: AnActionEvent) = addView()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = views.size < MAX_VIEWS
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            },
            object : DumbAwareAction(SigoBundle.message("debug.memory.remove"), null, AllIcons.General.Remove) {
                override fun actionPerformed(e: AnActionEvent) = removeView()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = views.size > 1
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            },
        )
        val toolbar = ActionManager.getInstance().createActionToolbar("SigoMemory", actions, false)
        toolbar.targetComponent = this
        add(toolbar.component, BorderLayout.WEST)
        add(tabs, BorderLayout.CENTER)
        addView()

        context.session.addSessionListener(object : XDebugSessionListener {
            override fun sessionPaused() = onEdt { views.forEach { it.refresh() } }
            override fun sessionResumed() = onEdt { views.forEach { it.markStale() } }
            override fun sessionStopped() = onEdt { views.forEach { it.markStale() } }
        }, parent)
    }

    /** The views' numbers, in tab order. */
    val viewNumbers: List<Int> get() = views.map { it.number }

    /** Selects view [number] and has it show [address]. */
    fun show(number: Int, address: Long) {
        val view = views.firstOrNull { it.number == number } ?: return
        tabs.selectedComponent = view
        view.show(address)
    }

    private fun addView() {
        if (views.size >= MAX_VIEWS) return
        // Number views 1 to 4, reusing a removed view's number.
        val number = (1..MAX_VIEWS).first { n -> views.none { it.number == n } }
        val view = MemoryView(number)
        views += view
        views.sortBy { it.number }
        tabs.insertTab(SigoBundle.message("debug.memory.view", number), null, view, null, views.indexOf(view))
        tabs.selectedComponent = view
    }

    private fun removeView() {
        val view = tabs.selectedComponent as? MemoryView ?: return
        if (views.size <= 1) return
        views -= view
        tabs.remove(view)
    }

    /**
     * One memory view: an address field, its options, and the dump. The dump
     * is a window of [WINDOW_ROWS] rows of the address space around the
     * address shown; rows are read in [CHUNK_BYTES] chunks as they scroll into
     * view, and the window moves along as the view nears either end, so the
     * whole address space scrolls past.
     */
    private inner class MemoryView(val number: Int) : JPanel(BorderLayout()) {
        private val addressField = JBTextField(24).apply {
            emptyText.text = SigoBundle.message("debug.memory.address.hint")
            addActionListener { goTo() }
        }
        private val unitBox = ComboBox(arrayOf(1, 2, 4)).apply {
            renderer = textRenderer<Int> { SigoBundle.message("debug.memory.unit", it) }
            addActionListener { dumpModel.fireTableStructureChanged(); sizeColumns() }
        }
        private val status = JBLabel()
        private val dumpModel = DumpModel()
        private val table = JBTable(dumpModel)
        private val scroll = tableScrollPane(table)

        /** The address of the window's first row; null until an address is shown. */
        private var windowStart: Long? = null
        /** The address asked for, marked in the dump. */
        private var target: Long? = null
        /** Chunks read since the last stop, and those of the stop before, by address. */
        private var chunks = HashMap<Long, Chunk>()
        private var previous = HashMap<Long, Chunk>()
        private val loading = HashSet<Long>()
        /** Counts stops, so a read from before one is dropped. */
        private var generation = 0
        private var stale = false
        private var shifting = false

        private val unit: Int get() = unitBox.selectedItem as Int

        init {
            table.font = EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN)
            table.setShowGrid(false)
            table.tableHeader.reorderingAllowed = false
            table.autoResizeMode = JTable.AUTO_RESIZE_OFF
            table.setDefaultRenderer(Any::class.java, CellRenderer())
            table.emptyText.text = SigoBundle.message("debug.memory.empty")
            sizeColumns()

            val top = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0))
            top.add(JBLabel(SigoBundle.message("debug.memory.address")))
            top.add(addressField)
            top.add(unitBox)
            val nav = DefaultActionGroup(
                pageAction(SigoBundle.message("debug.memory.previous"), AllIcons.Actions.Back, -1),
                pageAction(SigoBundle.message("debug.memory.next"), AllIcons.Actions.Forward, 1),
                object : DumbAwareAction(SigoBundle.message("debug.memory.refresh"), null, AllIcons.Actions.Refresh) {
                    override fun actionPerformed(e: AnActionEvent) = goTo()
                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled = context.session.isSuspended
                    }
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                },
            )
            val navBar = ActionManager.getInstance().createActionToolbar("SigoMemoryView", nav, true)
            navBar.targetComponent = this
            top.add(navBar.component)
            top.add(status)
            add(top, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
            scroll.viewport.addChangeListener { onScroll() }
        }

        /** Scrolls a page up ([direction] -1) or down (1). */
        private fun pageAction(text: String, icon: javax.swing.Icon, direction: Int) =
            object : DumbAwareAction(text, null, icon) {
                override fun actionPerformed(e: AnActionEvent) {
                    val viewport = scroll.viewport
                    val p = viewport.viewPosition
                    val y = (p.y + direction * viewport.extentSize.height).coerceIn(0, maxOf(0, table.height - viewport.extentSize.height))
                    viewport.viewPosition = java.awt.Point(p.x, y)
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = windowStart != null
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            }

        /** Shows [address]. */
        fun show(address: Long) {
            addressField.text = hexAddress(address)
            goTo()
        }

        /** Resolves the address field (an expression may have changed) and scrolls to it. */
        private fun goTo() {
            val text = addressField.text.trim()
            if (text.isEmpty() || !context.session.isSuspended) return
            status.text = ""
            context.resolve(text).whenComplete { address, error ->
                onEdt {
                    if (error != null) {
                        status.text = SigoBundle.message("debug.memory.error", messageOf(error))
                        status.foreground = JBColor.RED
                        return@onEdt
                    }
                    val masked = address and ADDRESS_MASK
                    target = masked
                    reload()
                    val row = masked / BYTES_PER_ROW
                    setWindow(row - WINDOW_ROWS / 4)
                    scrollToRow((row - windowStart!! / BYTES_PER_ROW).toInt())
                    context.symbols().thenAccept { onEdt { table.repaint() } }
                }
            }
        }

        /** The target stopped: what is shown is read again; what changed is marked. */
        fun refresh() {
            if (windowStart == null || !context.session.isSuspended) return
            reload()
            loadVisible()
        }

        private fun reload() {
            previous = if (chunks.isEmpty()) previous else chunks
            chunks = HashMap()
            loading.clear()
            generation++
            stale = false
            table.repaint()
        }

        fun markStale() {
            stale = true
            table.repaint()
        }

        /** Places the window's first row at [firstRow] (a row of the address space), within it. */
        private fun setWindow(firstRow: Long) {
            val rows = ADDRESS_SPACE / BYTES_PER_ROW
            val first = firstRow.coerceIn(0, maxOf(0, rows - WINDOW_ROWS))
            val changed = windowStart == null
            windowStart = first * BYTES_PER_ROW
            if (changed) dumpModel.fireTableDataChanged() else table.repaint()
        }

        private fun scrollToRow(row: Int) {
            // The table takes the window's height only once laid out.
            scroll.validate()
            shifting = true
            try {
                val p = scroll.viewport.viewPosition
                scroll.viewport.viewPosition = java.awt.Point(p.x, row * table.rowHeight)
            } finally {
                shifting = false
            }
            loadVisible()
        }

        /**
         * Near either end of the window it moves by half a window, and the
         * view by as many rows the other way, so the same rows stay in view.
         */
        private fun onScroll() {
            if (shifting) return
            val start = windowStart ?: return
            val rowHeight = table.rowHeight
            val viewport = scroll.viewport
            val firstVisible = viewport.viewPosition.y / rowHeight
            val visibleRows = viewport.extentSize.height / rowHeight + 1
            val margin = WINDOW_ROWS / 8
            val shift = when {
                firstVisible < margin && start > 0 -> -WINDOW_ROWS / 2
                firstVisible + visibleRows > WINDOW_ROWS - margin && start + WINDOW_ROWS.toLong() * BYTES_PER_ROW < ADDRESS_SPACE -> WINDOW_ROWS / 2
                else -> 0
            }
            if (shift != 0) {
                val before = start
                setWindow(start / BYTES_PER_ROW + shift)
                val moved = ((windowStart!! - before) / BYTES_PER_ROW).toInt()
                if (moved != 0) {
                    shifting = true
                    try {
                        val p = viewport.viewPosition
                        viewport.viewPosition = java.awt.Point(p.x, p.y - moved * rowHeight)
                    } finally {
                        shifting = false
                    }
                }
            }
            loadVisible()
        }

        /** Reads the chunks of the rows in view, and a chunk either side. */
        private fun loadVisible() {
            val start = windowStart ?: return
            if (!context.session.isSuspended) return
            val rowHeight = table.rowHeight
            val viewport = scroll.viewport
            val first = maxOf(0, viewport.viewPosition.y / rowHeight)
            val last = minOf(WINDOW_ROWS - 1, first + viewport.extentSize.height / rowHeight + 1)
            val from = (start + first.toLong() * BYTES_PER_ROW) / CHUNK_BYTES * CHUNK_BYTES - CHUNK_BYTES
            val to = start + last.toLong() * BYTES_PER_ROW + CHUNK_BYTES
            var chunk = maxOf(0, from)
            while (chunk < minOf(to, ADDRESS_SPACE)) {
                load(chunk)
                chunk += CHUNK_BYTES
            }
        }

        private fun load(address: Long) {
            if (chunks.containsKey(address) || !loading.add(address)) return
            val gen = generation
            read(address, CHUNK_BYTES).whenComplete { result, _ ->
                onEdt {
                    if (gen != generation) return@onEdt
                    loading.remove(address)
                    val (bytes, ok) = result ?: (ByteArray(CHUNK_BYTES) to BooleanArray(CHUNK_BYTES))
                    chunks[address] = Chunk(bytes, ok)
                    val start = windowStart ?: return@onEdt
                    val firstRow = ((address - start) / BYTES_PER_ROW).toInt()
                    val lastRow = firstRow + CHUNK_BYTES / BYTES_PER_ROW - 1
                    if (lastRow >= 0 && firstRow < WINDOW_ROWS) {
                        dumpModel.fireTableRowsUpdated(maxOf(0, firstRow), minOf(WINDOW_ROWS - 1, lastRow))
                    }
                }
            }
        }

        /** The byte at [address] from [from], or null if not read or unreadable. */
        private fun byteAt(from: Map<Long, Chunk>, address: Long): Int? {
            val chunk = from[address / CHUNK_BYTES * CHUNK_BYTES] ?: return null
            val i = (address % CHUNK_BYTES).toInt()
            return if (chunk.readable[i]) chunk.bytes[i].toInt() and 0xFF else null
        }

        /** Whether [address] has been read: unread bytes show blank, unreadable ones as ?. */
        private fun isRead(address: Long) = chunks.containsKey(address / CHUNK_BYTES * CHUNK_BYTES)

        private fun rowAddress(row: Int): Long = (windowStart ?: 0) + row.toLong() * BYTES_PER_ROW

        /**
         * Reads [count] bytes from [address]. GDB fails a read that touches
         * unreadable memory, so a failed read is retried in 64-byte pieces
         * and the pieces that fail are marked unreadable.
         */
        private fun read(address: Long, count: Int): CompletableFuture<Pair<ByteArray, BooleanArray>> =
            readOnce(address, count).thenApply { it to BooleanArray(count) { true } }.exceptionallyCompose {
                val bytes = ByteArray(count)
                val ok = BooleanArray(count)
                var chain = CompletableFuture.completedFuture<Unit>(Unit)
                for (offset in 0 until count step CHUNK) {
                    val n = minOf(CHUNK, count - offset)
                    chain = chain.thenCompose {
                        readOnce(address + offset, n).handle { chunk, error ->
                            if (error == null) {
                                chunk.copyInto(bytes, offset)
                                for (i in offset until offset + chunk.size) ok[i] = true
                            }
                        }
                    }
                }
                chain.thenApply { bytes to ok }
            }

        private fun readOnce(address: Long, count: Int): CompletableFuture<ByteArray> =
            context.request("readMemory", mapOf("memoryReference" to hexAddress(address), "count" to count)).thenApply { body ->
                val data = body.get("data")?.asString.orEmpty()
                val bytes = Base64.getDecoder().decode(data)
                if (bytes.size < count) throw IllegalStateException("short read")
                bytes
            }

        private fun write(address: Long, bytes: ByteArray) {
            context.request("writeMemory", mapOf("memoryReference" to hexAddress(address), "data" to Base64.getEncoder().encodeToString(bytes)))
                .whenComplete { _, error ->
                    if (error != null) {
                        context.session.reportMessage(SigoBundle.message("debug.memory.write.failed", hexAddress(address), messageOf(error)), MessageType.ERROR)
                    }
                    onEdt {
                        // Read the chunk again: the target may not have taken the value.
                        chunks.remove(address / CHUNK_BYTES * CHUNK_BYTES)
                        loadVisible()
                    }
                }
        }

        private fun sizeColumns() {
            val columns = table.columnModel
            if (columns.columnCount < 3) return
            val char = table.getFontMetrics(table.font).charWidth('0')
            columns.getColumn(0).preferredWidth = char * 12
            columns.getColumn(1).preferredWidth = char * 24
            for (i in 2 until columns.columnCount - 1) columns.getColumn(i).preferredWidth = char * (unit * 2 + 2)
            columns.getColumn(columns.columnCount - 1).preferredWidth = char * (BYTES_PER_ROW + 2)
        }

        private inner class DumpModel : AbstractTableModel() {
            val cells: Int get() = BYTES_PER_ROW / unit

            override fun getRowCount() = if (windowStart == null) 0 else WINDOW_ROWS

            override fun getColumnCount() = cells + 3

            override fun getColumnName(column: Int): String = when (column) {
                0 -> SigoBundle.message("debug.memory.column.address")
                1 -> SigoBundle.message("debug.memory.column.symbol")
                columnCount - 1 -> SigoBundle.message("debug.memory.column.ascii")
                else -> "%X".format((column - 2) * unit)
            }

            override fun getValueAt(row: Int, column: Int): Any {
                val address = rowAddress(row)
                if (column == 0) return hexAddress(address)
                if (column == 1) return context.symbols().getNow(null)?.describe(address).orEmpty()
                if (!isRead(address)) return ""
                return when (column) {
                    columnCount - 1 -> (0 until BYTES_PER_ROW).joinToString("") { i ->
                        val c = byteAt(chunks, address + i)
                        if (c == null) "?" else if (c in 0x20..0x7E) c.toChar().toString() else "."
                    }
                    else -> {
                        val at = address + (column - 2) * unit
                        val bytes = (0 until unit).map { byteAt(chunks, at + it) }
                        if (bytes.any { it == null }) "?".repeat(unit * 2)
                        else "%0${unit * 2}X".format(bytes.foldIndexed(0L) { i, v, b -> v or (b!!.toLong() shl (8 * i)) })
                    }
                }
            }

            override fun isCellEditable(row: Int, column: Int): Boolean {
                if (column < 2 || column == columnCount - 1 || !context.session.isSuspended) return false
                val at = rowAddress(row) + (column - 2) * unit
                return (0 until unit).all { byteAt(chunks, at + it) != null }
            }

            override fun setValueAt(value: Any?, row: Int, column: Int) {
                val text = value?.toString()?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: return
                val v = text.toULongOrNull(16)?.toLong()
                if (v == null || (unit < 8 && (v ushr (unit * 8)) != 0L)) {
                    context.session.reportMessage(SigoBundle.message("debug.memory.write.invalid", value.toString()), MessageType.ERROR)
                    return
                }
                write(rowAddress(row) + (column - 2) * unit, ByteArray(unit) { i -> (v ushr (8 * i)).toByte() })
            }

            /** Whether the unit at [address] changed since the last stop. */
            fun changed(address: Long): Boolean = (0 until unit).any {
                val now = byteAt(chunks, address + it)
                val before = byteAt(previous, address + it)
                now != null && before != null && now != before
            }
        }

        private inner class CellRenderer : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
            ): Component {
                super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                val address = rowAddress(row)
                val t = target
                val isTarget = t != null && t >= address && t < address + BYTES_PER_ROW
                if (!isSelected) {
                    val dataColumn = column >= 2 && column < dumpModel.columnCount - 1
                    foreground = when {
                        stale -> UIUtil.getInactiveTextColor()
                        column == 0 && isTarget -> table.foreground
                        column < 2 -> UIUtil.getContextHelpForeground()
                        dataColumn && dumpModel.changed(address + (column - 2) * unit) -> CHANGED
                        else -> table.foreground
                    }
                }
                font = if (isTarget && column == 0) table.font.deriveFont(java.awt.Font.BOLD) else table.font
                horizontalAlignment = LEFT
                return this
            }
        }
    }

    /** One chunk read from the target: its bytes, and which could be read. */
    private class Chunk(val bytes: ByteArray, val readable: BooleanArray)

    companion object {
        const val MAX_VIEWS = 4
        private const val BYTES_PER_ROW = 16
        private const val CHUNK = 64
        /** The bytes read at a time as rows come into view. */
        private const val CHUNK_BYTES = 256
        /** The rows of the address space the table holds at once (64 KiB). */
        private const val WINDOW_ROWS = 4096
        /** The targets' 32-bit address space. */
        private const val ADDRESS_SPACE = 1L shl 32
        private const val ADDRESS_MASK = ADDRESS_SPACE - 1
        private val CHANGED = JBColor(0x0050C8, 0x5C9DF5)

        /** The little-endian value of the [unit] bytes at [offset]. */
        internal fun word(bytes: ByteArray, offset: Int, unit: Int): Long =
            (0 until unit).fold(0L) { v, i -> v or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i)) }

        private fun onEdt(block: () -> Unit) = ApplicationManager.getApplication().invokeLater(block)

        private fun <T> textRenderer(text: (T) -> String) = object : javax.swing.DefaultListCellRenderer() {
            @Suppress("UNCHECKED_CAST")
            override fun getListCellRendererComponent(
                list: javax.swing.JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean,
            ): Component {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                if (value != null) setText(text(value as T))
                return this
            }
        }
    }
}
