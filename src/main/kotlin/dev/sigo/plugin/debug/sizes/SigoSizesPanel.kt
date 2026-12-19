package dev.sigo.plugin.debug.sizes

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import dev.sigo.plugin.debug.tableScrollPane
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import com.intellij.util.ui.UIUtil
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.debug.SigoDebugProcess
import dev.sigo.plugin.debug.memory.hexAddress
import dev.sigo.plugin.debug.runtime.formatBytes
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.event.HierarchyEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.SwingConstants
import javax.swing.event.DocumentEvent
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellRenderer

/**
 * The debugger's Sizes tab: what the firmware takes of each memory region,
 * its images' sections, and each function's and data object's size
 * (sigo/sizes). A multi-core target's images are picked from a list; the
 * regions are every image's use together, with each one's share.
 *
 * Clicking a symbol shows its declaration in the editor; double-clicking
 * (or Enter) also moves the focus there.
 */
class SigoSizesPanel(private val process: SigoDebugProcess) : JPanel(BorderLayout()) {
    private val project: Project = process.session.project

    private val regionModel = ListTableModel<RegionUse>()
    private val regionTable = TableView(regionModel)
    private val sectionModel = ListTableModel<SectionUse>(
        Column<SectionUse>(SigoBundle.message("debug.sizes.column.section"), compare = compareBy { it.name }) { it.name },
        Column<SectionUse>(SigoBundle.message("debug.sizes.column.address"), compare = compareBy { it.address }) { hexAddress(it.address) },
        Column<SectionUse>(SigoBundle.message("debug.sizes.column.load"), compare = compareBy { it.loadAddress }) {
            if (it.loadAddress != it.address) hexAddress(it.loadAddress) else ""
        },
        Column<SectionUse>(SigoBundle.message("debug.sizes.column.size"), SwingConstants.RIGHT, compareBy { it.size }) { formatBytes(it.size) },
        Column<SectionUse>(SigoBundle.message("debug.sizes.column.kind"), compare = compareBy { it.kindText }) { it.kindText },
    )
    private val sectionTable = TableView(sectionModel)
    private val symbolModel = ListTableModel<SizedSymbol>(
        Column<SizedSymbol>(SigoBundle.message("debug.sizes.column.symbol"), compare = compareBy { it.name }) { it.name },
        Column<SizedSymbol>(SigoBundle.message("debug.sizes.column.size"), SwingConstants.RIGHT, compareBy { it.size }) { formatBytes(it.size) },
        Column<SizedSymbol>(SigoBundle.message("debug.sizes.column.kind"), compare = compareBy { it.kind }) {
            SigoBundle.message(if (it.isFunction) "debug.sizes.kind.function" else "debug.sizes.kind.data")
        },
        Column<SizedSymbol>(SigoBundle.message("debug.sizes.column.section"), compare = compareBy { it.section }) { it.section },
        Column<SizedSymbol>(SigoBundle.message("debug.sizes.column.address"), compare = compareBy { it.address }) { hexAddress(it.address) },
        LocationColumn(),
    )
    private val symbolTable = TableView(symbolModel)
    private val filter = SearchTextField(false)
    /** The section the symbols are filtered to; ALL_SECTIONS for none. */
    private val sectionBox = ComboBox<String>()
    private val symbolCount = JBLabel()
    private val imageBox = ComboBox<SizeImage>()
    private val totals = JBLabel()
    private val status = JBLabel()

    private var report: SizesReport? = null
    private var loaded = false
    /** Set while the image list is refilled, which selects images on its own. */
    private var filling = false
    @Volatile private var loading = false

    init {
        regionTable.emptyText.text = SigoBundle.message("debug.sizes.loading")
        sectionTable.emptyText.text = ""
        symbolTable.emptyText.text = ""
        for (t in listOf(regionTable, sectionTable, symbolTable)) t.setShowGrid(false)
        sectionModel.isSortable = true
        symbolModel.isSortable = true
        widths(sectionTable, 160, 100, 100, 80, 110)
        widths(symbolTable, 420, 80, 70, 100, 100, 220)

        imageBox.renderer = object : ColoredListCellRenderer<SizeImage>() {
            override fun customizeCellRenderer(list: JList<out SizeImage>, image: SizeImage?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (image == null) return
                append(image.displayName)
                if (image.cpu.isNotEmpty()) append(" (${image.cpu})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (image.primary) append(" " + SigoBundle.message("debug.sizes.image.debugged"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        imageBox.addActionListener { if (!filling) (imageBox.selectedItem as? SizeImage)?.let { showImage(it) } }

        filter.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = applyFilter()
        })
        sectionBox.renderer = object : ColoredListCellRenderer<String>() {
            override fun customizeCellRenderer(list: JList<out String>, section: String?, index: Int, selected: Boolean, hasFocus: Boolean) {
                if (section == null) return
                val image = imageBox.selectedItem as? SizeImage
                val symbols = image?.symbols.orEmpty().filter { section == ALL_SECTIONS || it.section == section }
                append(if (section == ALL_SECTIONS) SigoBundle.message("debug.sizes.section.all") else section)
                append("  " + SigoBundle.message("debug.sizes.section.count", symbols.size, formatBytes(symbols.sumOf { it.size })),
                    SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        sectionBox.addActionListener { if (!filling) applyFilter() }
        // Double-clicking a section shows its symbols.
        sectionTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.clickCount != 2) return
                val name = sectionTable.selectedObject?.name ?: return
                if ((0 until sectionBox.itemCount).any { sectionBox.getItemAt(it) == name }) sectionBox.selectedItem = name
            }
        })

        symbolTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && e.clickCount in 1..2) {
                    symbolTable.selectedObject?.let { navigate(it, focus = e.clickCount == 2) }
                }
            }
        })
        symbolTable.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    symbolTable.selectedObject?.let { navigate(it, focus = true) }
                    e.consume()
                }
            }
        })

        val actions = DefaultActionGroup(object : DumbAwareAction(SigoBundle.message("debug.sizes.refresh"), null, AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = load()
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = !loading
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        val toolbar = ActionManager.getInstance().createActionToolbar("SigoSizes", actions, true)
        toolbar.targetComponent = this
        val header = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0))
        header.add(toolbar.component)
        header.add(imageBox)
        header.add(totals)

        val regionsAndSections = JBSplitter(false, "SigoSizes.top", 0.55f)
        regionsAndSections.firstComponent = tableScrollPane(regionTable)
        regionsAndSections.secondComponent = tableScrollPane(sectionTable)
        val symbols = JPanel(BorderLayout())
        filter.textEditor.emptyText.text = SigoBundle.message("debug.sizes.filter")
        val filters = JPanel(BorderLayout(JBUI.scale(6), 0))
        filters.add(filter, BorderLayout.CENTER)
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0))
        right.add(sectionBox)
        right.add(symbolCount)
        filters.add(right, BorderLayout.EAST)
        symbols.add(filters, BorderLayout.NORTH)
        symbols.add(tableScrollPane(symbolTable), BorderLayout.CENTER)
        val split = JBSplitter(true, "SigoSizes.split", 0.35f)
        split.firstComponent = regionsAndSections
        split.secondComponent = symbols

        add(header, BorderLayout.NORTH)
        add(split, BorderLayout.CENTER)
        status.border = JBUI.Borders.empty(2, 8)
        status.foreground = UIUtil.getContextHelpForeground()
        add(status, BorderLayout.SOUTH)

        // The image doesn't change during the session: read it the first
        // time the tab is shown.
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing && !loaded) load()
        }
    }

    private fun load() {
        if (loading) return
        loading = true
        loaded = true
        process.request("sigo/sizes").whenComplete { body, error ->
            ApplicationManager.getApplication().invokeLater {
                loading = false
                if (error != null) {
                    showError(error)
                } else {
                    show(SizesReport.parse(body))
                }
            }
        }
    }

    private fun show(r: SizesReport) {
        report = r
        val selected = (imageBox.selectedItem as? SizeImage)?.path
        val image = r.images.firstOrNull { it.path == selected } ?: r.images.firstOrNull { it.primary } ?: r.images.firstOrNull()
        filling = true
        try {
            imageBox.removeAllItems()
            r.images.forEach { imageBox.addItem(it) }
            imageBox.selectedItem = image
        } finally {
            filling = false
        }
        imageBox.isVisible = r.images.size > 1
        if (image == null) {
            regionModel.items = emptyList()
            regionTable.emptyText.text = SigoBundle.message("debug.sizes.none")
            return
        }
        showImage(image)
    }

    private fun showImage(image: SizeImage) {
        val r = report ?: return
        val combined = r.combinedRegions
        regionModel.columnInfos = regionColumns(combined != null)
        regionTable.setModelAndUpdateColumns(regionModel)
        widths(regionTable, *(if (combined != null) intArrayOf(150, 100, 190, 80, 260) else intArrayOf(150, 100, 190, 80)))
        regionModel.items = (combined ?: image.regions).filter { it.used > 0 || it.size > 0 }
        regionTable.emptyText.text = if (image.error.isNotEmpty()) image.error else SigoBundle.message("debug.sizes.noRegions")

        sectionModel.items = image.sections
        symbolTable.emptyText.text = SigoBundle.message("debug.sizes.noSymbols")
        fillSections(image)
        applyFilter()

        totals.text = image.totals?.let {
            SigoBundle.message("debug.sizes.totals", formatBytes(it.text), formatBytes(it.data), formatBytes(it.bss))
        }.orEmpty()
        status.text = when {
            image.error.isNotEmpty() -> SigoBundle.message("debug.sizes.imageError", image.displayName, image.error)
            !image.built -> SigoBundle.message("debug.sizes.notBuilt", image.displayName)
            else -> SigoBundle.message("debug.sizes.hint")
        }
    }

    /** Lists the image's sections that have symbols, in address order, keeping the one picked if it has. */
    private fun fillSections(image: SizeImage) {
        val picked = sectionBox.selectedItem as? String ?: ALL_SECTIONS
        val withSymbols = image.symbols.mapTo(HashSet()) { it.section }
        val names = image.sections.sortedBy { it.address }.map { it.name }.filter { it in withSymbols } +
            withSymbols.filter { name -> name.isNotEmpty() && image.sections.none { it.name == name } }.sorted()
        filling = true
        try {
            sectionBox.removeAllItems()
            sectionBox.addItem(ALL_SECTIONS)
            names.forEach { sectionBox.addItem(it) }
            sectionBox.selectedItem = if (picked in names) picked else ALL_SECTIONS
        } finally {
            filling = false
        }
    }

    private fun applyFilter() {
        val image = imageBox.selectedItem as? SizeImage ?: return
        val text = filter.text.trim()
        val section = sectionBox.selectedItem as? String ?: ALL_SECTIONS
        val shown = image.symbols.filter {
            (section == ALL_SECTIONS || it.section == section) && (text.isEmpty() || it.name.contains(text, ignoreCase = true))
        }
        symbolModel.items = shown
        symbolCount.text = SigoBundle.message("debug.sizes.section.count", shown.size, formatBytes(shown.sumOf { it.size }))
    }

    private fun showError(error: Throwable) {
        report = null
        regionModel.items = emptyList()
        sectionModel.items = emptyList()
        symbolModel.items = emptyList()
        sectionBox.removeAllItems()
        symbolCount.text = ""
        regionTable.emptyText.text = SigoBundle.message("debug.sizes.error", messageOf(error))
        totals.text = ""
        status.text = ""
    }

    private fun navigate(symbol: SizedSymbol, focus: Boolean) {
        if (symbol.path.isEmpty()) return
        val file = LocalFileSystem.getInstance().findFileByPath(symbol.path) ?: return
        OpenFileDescriptor(project, file, (symbol.line - 1).coerceAtLeast(0), 0).navigate(focus)
    }

    private fun regionColumns(combined: Boolean): Array<ColumnInfo<RegionUse, *>> {
        val columns = mutableListOf<ColumnInfo<RegionUse, *>>(
            Column<RegionUse>(SigoBundle.message("debug.sizes.column.region")) { it.name },
            Column<RegionUse>(SigoBundle.message("debug.sizes.column.origin")) { hexAddress(it.origin) },
            UsedColumn(),
            Column<RegionUse>(SigoBundle.message("debug.sizes.column.size"), SwingConstants.RIGHT) { if (it.size > 0) formatBytes(it.size) else "" },
        )
        if (combined) {
            columns += Column<RegionUse>(SigoBundle.message("debug.sizes.column.images")) { r ->
                r.images.joinToString("  ·  ") { (name, used) -> "$name ${formatBytes(used)}" }
            }
        }
        return columns.toTypedArray()
    }

    /** A text column, sortable when given a comparator. */
    private class Column<T>(
        name: String,
        private val alignment: Int = SwingConstants.LEFT,
        private val compare: Comparator<T>? = null,
        private val text: (T) -> String,
    ) : ColumnInfo<T, String>(name) {
        override fun valueOf(item: T): String = text(item)

        override fun getComparator(): Comparator<T>? = compare

        override fun getRenderer(item: T): TableCellRenderer = object : ColoredTableCellRenderer() {
            override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
                setTextAlign(alignment)
                append(value?.toString().orEmpty())
            }
        }
    }

    /** Where a symbol is declared, as a link when it can be shown. */
    private class LocationColumn : ColumnInfo<SizedSymbol, String>(SigoBundle.message("debug.sizes.column.location")) {
        override fun valueOf(item: SizedSymbol): String = item.locationText

        override fun getComparator(): Comparator<SizedSymbol> = compareBy({ it.path }, { it.line })

        override fun getRenderer(item: SizedSymbol): TableCellRenderer = object : ColoredTableCellRenderer() {
            override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
                if (item.path.isEmpty() && item.note.isNotEmpty()) {
                    append(item.note, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    toolTipText = SigoBundle.message("debug.sizes.note.tooltip")
                } else if (item.path.isEmpty()) {
                    append(SigoBundle.message("debug.sizes.noSource"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    toolTipText = SigoBundle.message("debug.sizes.noSource.tooltip")
                } else {
                    append(item.locationText, if (selected) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.LINK_ATTRIBUTES)
                    toolTipText = "${item.path}:${item.line}"
                }
            }
        }
    }

    /** A region's use as a bar across the cell, colored by how full it is. */
    private class UsedColumn : ColumnInfo<RegionUse, String>(SigoBundle.message("debug.sizes.column.used")) {
        override fun valueOf(item: RegionUse): String {
            val f = item.fraction ?: return formatBytes(item.used)
            return "${formatBytes(item.used)} (${String.format(java.util.Locale.ROOT, "%.1f", f * 100)}%)"
        }

        override fun getRenderer(item: RegionUse): TableCellRenderer = BarRenderer(item.fraction)
    }

    private class BarRenderer(private val fraction: Double?) : DefaultTableCellRenderer() {
        init {
            horizontalAlignment = SwingConstants.RIGHT
        }

        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            isOpaque = false
            if (!isSelected) foreground = table.foreground
            return this
        }

        override fun paintComponent(g: Graphics) {
            g.color = background
            g.fillRect(0, 0, width, height)
            val f = fraction
            if (f != null) {
                g.color = when {
                    f >= 0.9 -> FULL
                    f >= 0.75 -> HIGH
                    else -> NORMAL
                }
                val inset = JBUI.scale(2)
                g.fillRect(inset, inset, ((width - 2 * inset) * f.coerceIn(0.0, 1.0)).toInt(), height - 2 * inset)
            }
            super.paintComponent(g)
        }
    }

    companion object {
        /** The section filter's "every section" item. */
        private const val ALL_SECTIONS = ""

        private val NORMAL = JBColor(0xC9E4C5, 0x3A5235)
        private val HIGH = JBColor(0xF5DEB0, 0x5E4A23)
        private val FULL = JBColor(0xF2B8B5, 0x6B2E2B)

        private fun widths(table: JTable, vararg widths: Int) {
            widths.forEachIndexed { i, w ->
                if (i < table.columnModel.columnCount) table.columnModel.getColumn(i).preferredWidth = JBUI.scale(w)
            }
        }

        private fun messageOf(error: Throwable): String {
            var e: Throwable = error
            while ((e is java.util.concurrent.CompletionException || e is java.util.concurrent.ExecutionException) && e.cause != null) e = e.cause!!
            return e.message ?: e.toString()
        }
    }
}
