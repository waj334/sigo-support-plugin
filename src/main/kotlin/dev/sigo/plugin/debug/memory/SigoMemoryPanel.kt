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
import com.intellij.ui.ScrollPaneFactory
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

    /** One memory view: an address field, its options, and the dump. */
    private inner class MemoryView(val number: Int) : JPanel(BorderLayout()) {
        private val addressField = JBTextField(24).apply {
            emptyText.text = SigoBundle.message("debug.memory.address.hint")
            addActionListener { refresh() }
        }
        private val unitBox = ComboBox(arrayOf(1, 2, 4)).apply {
            renderer = textRenderer<Int> { SigoBundle.message("debug.memory.unit", it) }
            addActionListener { dumpModel.fireTableStructureChanged(); sizeColumns() }
        }
        private val sizeBox = ComboBox(arrayOf(256, 1024, 4096)).apply {
            selectedItem = 256
            renderer = textRenderer<Int> { if (it >= 1024) "${it / 1024} KB" else "$it B" }
            addActionListener { refresh() }
        }
        private val status = JBLabel()
        private val dumpModel = DumpModel()
        private val table = JBTable(dumpModel)

        /** The address shown, the bytes read and which of them could be read. */
        private var base: Long? = null
        private var data = ByteArray(0)
        private var readable = BooleanArray(0)
        private var previous: ByteArray? = null
        private var stale = false

        private val unit: Int get() = unitBox.selectedItem as Int
        private val size: Int get() = sizeBox.selectedItem as Int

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
            top.add(sizeBox)
            val nav = DefaultActionGroup(
                pageAction(SigoBundle.message("debug.memory.previous"), AllIcons.Actions.Back, -1),
                pageAction(SigoBundle.message("debug.memory.next"), AllIcons.Actions.Forward, 1),
                object : DumbAwareAction(SigoBundle.message("debug.memory.refresh"), null, AllIcons.Actions.Refresh) {
                    override fun actionPerformed(e: AnActionEvent) = refresh()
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
            add(ScrollPaneFactory.createScrollPane(table), BorderLayout.CENTER)
        }

        private fun pageAction(text: String, icon: javax.swing.Icon, direction: Int) =
            object : DumbAwareAction(text, null, icon) {
                override fun actionPerformed(e: AnActionEvent) {
                    val b = base ?: return
                    addressField.text = hexAddress(b + direction.toLong() * size)
                    refresh()
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = base != null && context.session.isSuspended
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            }

        /** Resolves the address again (an expression may have changed) and reads the range. */
        fun refresh() {
            val text = addressField.text.trim()
            if (text.isEmpty() || !context.session.isSuspended) return
            status.text = ""
            context.resolve(text).thenCompose { address ->
                val count = size
                read(address, count).thenApply { (bytes, ok) -> Triple(address, bytes, ok) }
            }.whenComplete { result, error ->
                onEdt {
                    if (error != null) {
                        status.text = SigoBundle.message("debug.memory.error", messageOf(error))
                        status.foreground = JBColor.RED
                        return@onEdt
                    }
                    val (address, bytes, ok) = result
                    previous = if (address == base && data.size == bytes.size) data else null
                    base = address
                    data = bytes
                    readable = ok
                    stale = false
                    status.foreground = UIUtil.getContextHelpForeground()
                    status.text = if (ok.all { it }) "" else SigoBundle.message("debug.memory.partial")
                    dumpModel.fireTableDataChanged()
                    context.symbols().thenAccept { onEdt { dumpModel.fireTableDataChanged() } }
                }
            }
        }

        fun markStale() {
            stale = true
            table.repaint()
        }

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
                    onEdt { refresh() }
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

            override fun getRowCount() = if (base == null) 0 else (data.size + BYTES_PER_ROW - 1) / BYTES_PER_ROW

            override fun getColumnCount() = cells + 3

            override fun getColumnName(column: Int): String = when (column) {
                0 -> SigoBundle.message("debug.memory.column.address")
                1 -> SigoBundle.message("debug.memory.column.symbol")
                columnCount - 1 -> SigoBundle.message("debug.memory.column.ascii")
                else -> "%X".format((column - 2) * unit)
            }

            override fun getValueAt(row: Int, column: Int): Any {
                val b = base ?: return ""
                val start = row * BYTES_PER_ROW
                return when (column) {
                    0 -> hexAddress(b + start)
                    1 -> context.symbols().getNow(null)?.describe(b + start).orEmpty()
                    columnCount - 1 -> (start until minOf(start + BYTES_PER_ROW, data.size)).joinToString("") { i ->
                        val c = data[i].toInt() and 0xFF
                        if (!readable[i]) "?" else if (c in 0x20..0x7E) c.toChar().toString() else "."
                    }
                    else -> {
                        val offset = start + (column - 2) * unit
                        if (offset + unit > data.size || (offset until offset + unit).any { !readable[it] }) "?".repeat(unit * 2)
                        else "%0${unit * 2}X".format(word(data, offset, unit))
                    }
                }
            }

            override fun isCellEditable(row: Int, column: Int): Boolean {
                if (column < 2 || column == columnCount - 1 || !context.session.isSuspended) return false
                val offset = row * BYTES_PER_ROW + (column - 2) * unit
                return offset + unit <= data.size && (offset until offset + unit).all { readable[it] }
            }

            override fun setValueAt(value: Any?, row: Int, column: Int) {
                val b = base ?: return
                val text = value?.toString()?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: return
                val v = text.toULongOrNull(16)?.toLong()
                if (v == null || (unit < 8 && (v ushr (unit * 8)) != 0L)) {
                    context.session.reportMessage(SigoBundle.message("debug.memory.write.invalid", value.toString()), MessageType.ERROR)
                    return
                }
                val offset = row * BYTES_PER_ROW + (column - 2) * unit
                write(b + offset, ByteArray(unit) { i -> (v ushr (8 * i)).toByte() })
            }

            /** Whether the unit at [offset] changed since the last stop. */
            fun changed(offset: Int): Boolean {
                val p = previous ?: return false
                return (offset until minOf(offset + unit, data.size)).any { it < p.size && p[it] != data[it] }
            }
        }

        private inner class CellRenderer : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
            ): Component {
                super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                if (!isSelected) {
                    val dataColumn = column >= 2 && column < dumpModel.columnCount - 1
                    foreground = when {
                        stale -> UIUtil.getInactiveTextColor()
                        column < 2 -> UIUtil.getContextHelpForeground()
                        dataColumn && dumpModel.changed(row * BYTES_PER_ROW + (column - 2) * unit) -> CHANGED
                        else -> table.foreground
                    }
                }
                horizontalAlignment = LEFT
                return this
            }
        }
    }

    companion object {
        const val MAX_VIEWS = 4
        private const val BYTES_PER_ROW = 16
        private const val CHUNK = 64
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
