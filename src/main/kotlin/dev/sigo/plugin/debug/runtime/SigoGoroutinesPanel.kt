package dev.sigo.plugin.debug.runtime

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import com.intellij.util.ui.UIUtil
import com.intellij.xdebugger.XDebugSessionListener
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.debug.SigoDebugProcess
import dev.sigo.plugin.debug.memory.hexAddress
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.SwingConstants
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellRenderer

/**
 * The debugger's Goroutines tab: every goroutine with its state, where it
 * is, and its stack's use and peak (sigo/goroutines; the peak is the
 * stack's high-water mark), above the heap's use
 * (sigo/heap). Read on each stop while the tab is showing.
 *
 * Double-clicking a goroutine selects it in the debugger's frames.
 */
class SigoGoroutinesPanel(private val process: SigoDebugProcess, parent: Disposable) : JPanel(BorderLayout()) {
    private val session = process.session
    private val model = ListTableModel<Goroutine>(
        IdColumn(),
        TextColumn(SigoBundle.message("debug.goroutines.column.function")) { it.function },
        TextColumn(SigoBundle.message("debug.goroutines.column.state")) { it.stateText },
        TextColumn(SigoBundle.message("debug.goroutines.column.where")) { it.whereText },
        TextColumn(SigoBundle.message("debug.goroutines.column.used"), SwingConstants.RIGHT) { g ->
            g.stackUsed?.let { formatBytes(it) } ?: "?"
        },
        PeakColumn(),
        TextColumn(SigoBundle.message("debug.goroutines.column.size"), SwingConstants.RIGHT) { formatBytes(it.stackSize) },
        TextColumn(SigoBundle.message("debug.goroutines.column.address")) { hexAddress(it.address) },
    )
    private val table = TableView(model)
    private val heapLabel = JBLabel()
    private val heapBar = HeapBar()
    private val heapFree = JBLabel()
    private val status = JBLabel()

    /** Set when the target has stopped since the last read. */
    @Volatile private var stale = true
    @Volatile private var loading = false
    private var running = false

    init {
        table.emptyText.text = SigoBundle.message("debug.goroutines.empty.running")
        table.setShowGrid(false)
        val widths = intArrayOf(60, 260, 110, 240, 80, 150, 70, 100)
        widths.forEachIndexed { i, w -> table.columnModel.getColumn(i).preferredWidth = JBUI.scale(w) }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && session.isSuspended) table.selectedObject?.threadId?.let { process.selectThread(it) }
            }
        })

        val actions = DefaultActionGroup(
            object : DumbAwareAction(SigoBundle.message("debug.goroutines.refresh"), null, AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = read()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = session.isSuspended && !loading
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            },
            object : DumbAwareAction(
                SigoBundle.message("debug.goroutines.resetPeaks"),
                SigoBundle.message("debug.goroutines.resetPeaks.description"),
                AllIcons.Actions.Rollback,
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    process.request("sigo/resetStackPeaks").whenComplete { _, error ->
                        onEdt { if (error != null) showError(error) else read() }
                    }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = session.isSuspended && !loading
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            },
        )
        val toolbar = ActionManager.getInstance().createActionToolbar("SigoGoroutines", actions, true)
        toolbar.targetComponent = this
        val top = JPanel(BorderLayout())
        top.add(toolbar.component, BorderLayout.WEST)
        // Heap: [bar: used of total (%)] free in blocks; without a heap size,
        // the label alone says what's known.
        val heap = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0))
        heap.border = JBUI.Borders.emptyLeft(2)
        heap.add(heapLabel)
        heap.add(heapBar)
        heap.add(heapFree)
        heapBar.isVisible = false
        val centered = JPanel(java.awt.GridBagLayout())
        centered.add(heap, java.awt.GridBagConstraints().apply { weightx = 1.0; anchor = java.awt.GridBagConstraints.WEST })
        top.add(centered, BorderLayout.CENTER)
        add(top, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(table), BorderLayout.CENTER)
        status.border = JBUI.Borders.empty(2, 8)
        status.foreground = UIUtil.getContextHelpForeground()
        add(status, BorderLayout.SOUTH)

        // Read when the tab is first shown after a stop.
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing && stale && session.isSuspended) read()
        }
        session.addSessionListener(object : XDebugSessionListener {
            override fun sessionPaused() = onEdt {
                running = false
                stale = true
                if (isShowing) read()
            }
            override fun sessionResumed() = onEdt {
                running = true
                table.repaint()
            }
            override fun sessionStopped() = onEdt {
                running = true
                table.repaint()
            }
        }, parent)
    }

    private fun read() {
        if (loading || !session.isSuspended) return
        loading = true
        stale = false
        val goroutines = process.request("sigo/goroutines")
        val heap = process.request("sigo/heap")
        goroutines.whenComplete { body, error ->
            onEdt {
                loading = false
                if (error != null) {
                    showError(error)
                    return@onEdt
                }
                show(GoroutineReport.parse(body))
            }
        }
        heap.whenComplete { body, error ->
            onEdt { showHeap(if (error != null) null else HeapStats.parse(body)) }
        }
    }

    private fun show(report: GoroutineReport) {
        val selected = table.selectedObject?.address
        model.items = report.goroutines
        table.emptyText.text = report.message.ifEmpty { SigoBundle.message("debug.goroutines.empty.none") }
        status.text = if (report.goroutines.isNotEmpty() && !report.peaks) {
            SigoBundle.message("debug.goroutines.noPeaks")
        } else {
            SigoBundle.message("debug.goroutines.peaks")
        }
        report.goroutines.indexOfFirst { it.address == selected }.takeIf { it >= 0 }?.let { table.setRowSelectionInterval(it, it) }
    }

    private fun showError(error: Throwable) {
        model.items = emptyList()
        table.emptyText.text = SigoBundle.message("debug.goroutines.error", messageOf(error))
        status.text = ""
    }

    private fun showHeap(heap: HeapStats?) {
        val bounded = heap != null && heap.message.isEmpty() && heap.total > 0
        heapBar.isVisible = bounded
        heapFree.isVisible = bounded
        heapLabel.text = when {
            heap == null -> ""
            heap.message.isNotEmpty() -> heap.message
            bounded -> SigoBundle.message("debug.heap.label")
            else -> SigoBundle.message("debug.heap.summary.unbounded", formatBytes(heap.used), formatBytes(heap.free), heap.freeBlocks)
        }
        if (heap == null || !bounded) return
        val fraction = heap.used.toDouble() / heap.total
        heapBar.fraction = fraction
        heapBar.text = SigoBundle.message(
            "debug.heap.bar", formatBytes(heap.used), formatBytes(heap.total),
            String.format(java.util.Locale.ROOT, "%.1f", 100.0 * fraction),
        )
        heapBar.toolTipText = SigoBundle.message("debug.heap.bar.tooltip", heap.used, heap.total)
        heapFree.text = SigoBundle.message("debug.heap.free", formatBytes(heap.free), heap.freeBlocks)
        heapBar.revalidate()
        heapBar.repaint()
    }

    /** The heap's use as a bar, like the stack peaks', with the numbers on it. */
    private inner class HeapBar : JComponent() {
        var fraction = 0.0
        var text = ""

        override fun getPreferredSize(): Dimension {
            val fm = getFontMetrics(font ?: UIUtil.getLabelFont())
            val textWidth = fm.stringWidth(text) + JBUI.scale(16)
            return Dimension(maxOf(JBUI.scale(220), textWidth), fm.height + JBUI.scale(4))
        }

        override fun paintComponent(g: Graphics) {
            val inset = JBUI.scale(1)
            g.color = TRACK
            g.fillRect(0, inset, width, height - 2 * inset)
            g.color = barColor(fraction)
            g.fillRect(0, inset, (width * fraction.coerceIn(0.0, 1.0)).toInt(), height - 2 * inset)
            val fm = g.getFontMetrics(font ?: UIUtil.getLabelFont())
            g.font = font ?: UIUtil.getLabelFont()
            g.color = if (running) UIUtil.getInactiveTextColor() else UIUtil.getLabelForeground()
            val (tx, ty) = (width - fm.stringWidth(text)) / 2 to (height - fm.height) / 2 + fm.ascent
            com.intellij.util.ui.GraphicsUtil.setupAntialiasing(g)
            g.drawString(text, tx, ty)
        }
    }

    private inner class IdColumn : ColumnInfo<Goroutine, Int>(SigoBundle.message("debug.goroutines.column.id")) {
        override fun valueOf(item: Goroutine): Int = item.id

        override fun getRenderer(item: Goroutine): TableCellRenderer = object : ColoredTableCellRenderer() {
            override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
                icon = when {
                    item.current -> AllIcons.Debugger.ThreadCurrent
                    item.core != null -> AllIcons.Debugger.ThreadRunning
                    else -> AllIcons.Debugger.ThreadSuspended
                }
                append(item.id.toString(), attributes(item))
            }
        }
    }

    private inner class TextColumn(
        name: String,
        private val alignment: Int = SwingConstants.LEFT,
        private val text: (Goroutine) -> String,
    ) : ColumnInfo<Goroutine, String>(name) {
        override fun valueOf(item: Goroutine): String = text(item)

        override fun getRenderer(item: Goroutine): TableCellRenderer = object : ColoredTableCellRenderer() {
            override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
                setTextAlign(alignment)
                append(value?.toString().orEmpty(), attributes(item))
            }
        }
    }

    private fun attributes(g: Goroutine): SimpleTextAttributes = when {
        running -> SimpleTextAttributes.GRAYED_ATTRIBUTES
        g.current -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
        else -> SimpleTextAttributes.REGULAR_ATTRIBUTES
    }

    /** The peak as a bar across the cell, colored by how full the stack got. */
    private inner class PeakColumn : ColumnInfo<Goroutine, String>(SigoBundle.message("debug.goroutines.column.peak")) {
        override fun valueOf(item: Goroutine): String {
            val peak = item.stackPeak ?: return "?"
            val pct = (item.peakFraction ?: 0.0) * 100
            return "${formatBytes(peak)} (${pct.toInt()}%)"
        }

        override fun getRenderer(item: Goroutine): TableCellRenderer = PeakRenderer(item.peakFraction)
    }

    private inner class PeakRenderer(private val fraction: Double?) : DefaultTableCellRenderer() {
        init {
            horizontalAlignment = SwingConstants.RIGHT
        }

        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            // The bar is painted under the text, over the background.
            isOpaque = false
            if (!isSelected) foreground = if (running) UIUtil.getInactiveTextColor() else table.foreground
            toolTipText = if (fraction == null) SigoBundle.message("debug.goroutines.peak.unknown") else null
            return this
        }

        override fun paintComponent(g: Graphics) {
            g.color = background
            g.fillRect(0, 0, width, height)
            val f = fraction
            if (f != null) {
                g.color = barColor(f)
                val inset = JBUI.scale(2)
                g.fillRect(inset, inset, ((width - 2 * inset) * f.coerceIn(0.0, 1.0)).toInt(), height - 2 * inset)
            }
            super.paintComponent(g)
        }
    }

    companion object {
        private val NORMAL = JBColor(0xC9E4C5, 0x3A5235)
        private val HIGH = JBColor(0xF5DEB0, 0x5E4A23)
        private val FULL = JBColor(0xF2B8B5, 0x6B2E2B)
        private val TRACK = JBColor(0xE6E6E6, 0x393B40)

        private fun barColor(f: Double) = when {
            f >= 0.9 -> FULL
            f >= 0.75 -> HIGH
            else -> NORMAL
        }

        private fun onEdt(block: () -> Unit) = ApplicationManager.getApplication().invokeLater(block)

        private fun messageOf(error: Throwable): String {
            var e: Throwable = error
            while ((e is java.util.concurrent.CompletionException || e is java.util.concurrent.ExecutionException) && e.cause != null) e = e.cause!!
            return e.message ?: e.toString()
        }
    }
}
