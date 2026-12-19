package dev.sigo.plugin.debug.peripherals

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.MessageType
import com.intellij.ui.JBColor
import dev.sigo.plugin.debug.tableScrollPane
import com.intellij.ui.SearchTextField
import com.intellij.ui.dualView.TreeTableView
import com.intellij.ui.treeStructure.treetable.ListTreeTableModelOnColumns
import com.intellij.ui.treeStructure.treetable.TreeColumnInfo
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.ui.PopupHandler
import dev.sigo.plugin.SigoBundle
import java.awt.BorderLayout
import java.awt.Component
import java.util.concurrent.CompletableFuture
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.event.DocumentEvent
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellRenderer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/**
 * The debugger's Peripherals tab: the chip's peripherals, their registers
 * and fields (sigo/peripherals), with the registers of expanded peripherals
 * read on every stop (sigo/readRegisters) and editable while the target is
 * suspended (sigo/writeRegister).
 *
 * Only expanded peripherals are read: reading a register can have side
 * effects, such as popping a receive FIFO.
 */
class SigoPeripheralsPanel(
    private val session: XDebugSession,
    private val request: (command: String, arguments: Any?) -> CompletableFuture<JsonObject>,
    parent: Disposable,
    /** The memory views' numbers, and how to show an address in one. */
    private val memoryViews: () -> List<Int>,
    private val showInMemory: (address: Long, view: Int) -> Unit,
) : JPanel(BorderLayout()) {
    private val root = DefaultMutableTreeNode()
    private val model = ListTreeTableModelOnColumns(root, arrayOf(
        TreeColumnInfo(SigoBundle.message("debug.peripherals.column.name")),
        ValueColumn(),
        TextColumn(SigoBundle.message("debug.peripherals.column.address")) { node ->
            when (node) {
                is PeripheralNode -> hex(node.peripheral.base)
                is RegisterNode -> hex(node.register.address)
                is FieldNode -> node.field.bits
                else -> ""
            }
        },
        TextColumn(SigoBundle.message("debug.peripherals.column.access")) { node ->
            when (node) {
                is RegisterNode -> node.register.access
                is FieldNode -> node.field.access
                else -> ""
            }
        },
        TextColumn(SigoBundle.message("debug.peripherals.column.description")) { node ->
            when (node) {
                is PeripheralNode -> node.peripheral.description
                is RegisterNode -> node.register.description
                is FieldNode -> node.field.description
                else -> ""
            }
        },
    ))
    private val table = TreeTableView(model)
    private val search = SearchTextField(false)

    /** Every peripheral's node, kept across filtering so values persist. */
    private var nodes: List<PeripheralNode> = emptyList()
    @Volatile private var loading = false
    private var loaded = false

    init {
        table.setRootVisible(false)
        table.tree.showsRootHandles = true
        table.emptyText.text = SigoBundle.message("debug.peripherals.empty.running")
        table.columnModel.getColumn(0).preferredWidth = JBUI.scale(220)
        table.columnModel.getColumn(1).preferredWidth = JBUI.scale(160)
        table.columnModel.getColumn(2).preferredWidth = JBUI.scale(100)
        table.columnModel.getColumn(3).preferredWidth = JBUI.scale(50)
        table.columnModel.getColumn(4).preferredWidth = JBUI.scale(400)
        table.tree.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) {
                (event.path.lastPathComponent as? PeripheralNode)?.let { if (session.isSuspended) read(listOf(it)) }
            }

            override fun treeCollapsed(event: TreeExpansionEvent) {}
        })

        search.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = filter()
        })
        val actions = DefaultActionGroup(object : DumbAwareAction(
            SigoBundle.message("debug.peripherals.refresh"), null, AllIcons.Actions.Refresh,
        ) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = session.isSuspended && !loading
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        val toolbar = ActionManager.getInstance().createActionToolbar("SigoPeripherals", actions, true)
        toolbar.targetComponent = this
        val top = JPanel(BorderLayout())
        top.add(toolbar.component, BorderLayout.WEST)
        top.add(search, BorderLayout.CENTER)
        add(top, BorderLayout.NORTH)
        add(tableScrollPane(table), BorderLayout.CENTER)
        installMemoryMenu()

        session.addSessionListener(object : XDebugSessionListener {
            override fun sessionPaused() = onEdt { refresh() }
            override fun sessionResumed() = onEdt { markStale() }
            override fun sessionStopped() = onEdt { markStale() }
        }, parent)
    }

    /** Loads the register map the first time, then reads what's expanded. */
    /** The address of a peripheral (its base), a register, or a field's register. */
    private fun addressOf(node: Any?): Long? = when (node) {
        is PeripheralNode -> node.peripheral.base
        is RegisterNode -> node.register.address
        is FieldNode -> node.registerNode.register.address
        else -> null
    }

    /**
     * Show in Memory View, in the table's menu: a memory view shows the
     * selected row's address. With one memory view it acts at once; with
     * more, a submenu picks the view.
     */
    private fun installMemoryMenu() {
        val text = SigoBundle.message("action.Sigo.ShowInMemory.text")
        table.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: java.awt.Component, x: Int, y: Int) {
                // The row clicked is the one the menu is about. The menu is
                // built here, on the EDT, from the row and the views as they
                // are now.
                val row = table.rowAtPoint(java.awt.Point(x, y))
                if (row < 0) return
                table.setRowSelectionInterval(row, row)
                val address = addressOf(table.tree.getPathForRow(row)?.lastPathComponent) ?: return
                val views = memoryViews()
                if (views.isEmpty()) return
                fun show(text: String, view: Int) = object : DumbAwareAction(text) {
                    override fun actionPerformed(e: AnActionEvent) = showInMemory(address, view)
                    override fun update(e: AnActionEvent) {
                        e.presentation.isEnabled = session.isSuspended
                    }
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                }
                val menu = DefaultActionGroup()
                if (views.size == 1) {
                    menu.add(show(text, views.single()))
                } else {
                    menu.add(DefaultActionGroup(text, views.map { show(SigoBundle.message("debug.memory.view", it), it) }).apply { isPopup = true })
                }
                ActionManager.getInstance().createActionPopupMenu("SigoPeripheralsPopup", menu).component.show(comp, x, y)
            }
        })
    }

    private fun refresh() {
        if (!loaded) {
            load()
            return
        }
        read(expanded())
    }

    private fun load() {
        if (loading) return
        loading = true
        table.emptyText.text = SigoBundle.message("debug.peripherals.loading")
        request("sigo/peripherals", null).whenComplete { body, error ->
            onEdt {
                loading = false
                if (error != null) {
                    table.emptyText.text = SigoBundle.message("debug.peripherals.error", messageOf(error))
                    return@onEdt
                }
                val map = PeripheralMap.parse(body)
                nodes = map.peripherals.map(::PeripheralNode)
                loaded = true
                table.emptyText.text = SigoBundle.message("debug.peripherals.empty.none")
                filter()
            }
        }
    }

    /** Shows the peripherals whose name, type or a register's name contains the search text. */
    private fun filter() {
        val text = search.text.trim()
        val expanded = expanded().toSet()
        root.removeAllChildren()
        for (node in nodes) {
            val p = node.peripheral
            if (text.isEmpty() || p.name.contains(text, true) || p.type.contains(text, true) ||
                p.registers.any { it.name.contains(text, true) }
            ) root.add(node)
        }
        model.reload()
        for (node in expanded) if (node.parent === root) table.tree.expandPath(TreePath(node.path))
    }

    private fun expanded(): List<PeripheralNode> =
        root.children().toList().filterIsInstance<PeripheralNode>().filter { table.tree.isExpanded(TreePath(it.path)) }

    /** Reads the registers of [peripherals]. */
    private fun read(peripherals: List<PeripheralNode>) = readRegisters(peripherals.flatMap { it.registerNodes })

    /** Reads the readable ones of [nodes], one request for all. */
    private fun readRegisters(nodes: List<RegisterNode>) {
        val registers = nodes.filter { it.register.readable }
        if (registers.isEmpty()) return
        val args = mapOf("registers" to registers.map { mapOf("address" to it.register.address, "size" to it.register.size) })
        request("sigo/readRegisters", args).whenComplete { body, error ->
            onEdt {
                val values = body?.getAsJsonArray("values")
                registers.forEachIndexed { i, node ->
                    val v = values?.takeIf { i < it.size() }?.get(i)?.asJsonObject
                    node.update(
                        v?.get("value")?.takeIf { it.isJsonPrimitive }?.asLong,
                        v?.get("error")?.asString ?: error?.let(::messageOf),
                    )
                }
                table.repaint()
            }
        }
    }

    private fun markStale() {
        for (p in nodes) for (r in p.registerNodes) r.stale = true
        table.repaint()
    }

    /** Writes what the user typed into a register's or a field's value cell. */
    private fun write(node: DefaultMutableTreeNode, text: String) {
        val (registerNode, value) = when (node) {
            is RegisterNode -> node to (parseRegisterValue(node.register, text) ?: return invalid(text))
            is FieldNode -> {
                val fieldValue = node.field.parse(text) ?: return invalid(text)
                node.registerNode to composeFieldWrite(node.registerNode.register, node.registerNode.value ?: 0, node.field, fieldValue)
            }
            else -> return
        }
        val register = registerNode.register
        request("sigo/writeRegister", mapOf("address" to register.address, "size" to register.size, "value" to value))
            .whenComplete { _, error ->
                if (error != null) {
                    session.reportMessage(SigoBundle.message("debug.peripherals.write.failed", register.name, messageOf(error)), MessageType.ERROR)
                }
                onEdt { readRegisters(listOf(registerNode)) }
            }
    }

    private fun invalid(text: String) {
        session.reportMessage(SigoBundle.message("debug.peripherals.write.invalid", text), MessageType.ERROR)
    }

    private inner class ValueColumn : ColumnInfo<Any?, String>(SigoBundle.message("debug.peripherals.column.value")) {
        override fun valueOf(item: Any?): String = when (item) {
            is RegisterNode -> item.text()
            is FieldNode -> item.text()
            else -> ""
        }

        override fun isCellEditable(item: Any?): Boolean = session.isSuspended && when (item) {
            is RegisterNode -> item.register.writable
            is FieldNode -> item.field.writable && item.registerNode.register.writable
            else -> false
        }

        override fun setValue(item: Any?, value: String?) {
            if (value != null && item is DefaultMutableTreeNode && value != valueOf(item)) write(item, value)
        }

        override fun getRenderer(item: Any?): TableCellRenderer = valueRenderer
    }

    private val valueRenderer = object : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            val node = (table as? TreeTableView)?.tree?.getPathForRow(row)?.lastPathComponent
            val register = when (node) {
                is RegisterNode -> node
                is FieldNode -> node.registerNode
                else -> null
            }
            if (!isSelected && register != null) {
                foreground = when {
                    register.error != null -> JBColor.RED
                    register.stale -> UIUtil.getInactiveTextColor()
                    node is RegisterNode && register.changed() -> CHANGED
                    node is FieldNode && register.changed(node.field) -> CHANGED
                    else -> table.foreground
                }
            }
            toolTipText = register?.error
            return c
        }
    }

    private class TextColumn(name: String, private val text: (Any?) -> String) : ColumnInfo<Any?, String>(name) {
        override fun valueOf(item: Any?): String = text(item)
    }

    class PeripheralNode(val peripheral: Peripheral) : DefaultMutableTreeNode(peripheral) {
        val registerNodes: List<RegisterNode> = peripheral.registers.map(::RegisterNode)

        init {
            registerNodes.forEach(::add)
        }

        override fun toString() = peripheral.name
    }

    class RegisterNode(val register: Register) : DefaultMutableTreeNode(register) {
        var value: Long? = null
        var previous: Long? = null
        var error: String? = null
        var stale = false

        init {
            register.fields.forEach { add(FieldNode(it, this)) }
        }

        fun update(newValue: Long?, newError: String?) {
            if (newValue != null) {
                previous = value
                value = newValue
            }
            error = newError
            stale = false
        }

        fun changed(): Boolean = previous != null && value != previous

        fun changed(field: Field): Boolean {
            val p = previous ?: return false
            val v = value ?: return false
            return field.extract(p) != field.extract(v)
        }

        fun text(): String = when {
            !register.readable -> SigoBundle.message("debug.peripherals.write.only")
            error != null -> SigoBundle.message("debug.peripherals.unreadable")
            else -> value?.let(register::format).orEmpty()
        }

        override fun toString() = register.name
    }

    class FieldNode(val field: Field, val registerNode: RegisterNode) : DefaultMutableTreeNode(field) {
        fun text(): String {
            if (!field.readable || !registerNode.register.readable) return ""
            return registerNode.value?.let { field.format(field.extract(it)) }.orEmpty()
        }

        override fun toString() = field.name
    }

    companion object {
        private val CHANGED = JBColor(0x0050C8, 0x5C9DF5)

        private fun hex(value: Long) = "0x" + java.lang.Long.toHexString(value).uppercase().padStart(8, '0')

        private fun onEdt(block: () -> Unit) = ApplicationManager.getApplication().invokeLater(block)

        private fun messageOf(error: Throwable): String {
            var e: Throwable = error
            while ((e is java.util.concurrent.CompletionException || e is java.util.concurrent.ExecutionException) && e.cause != null) e = e.cause!!
            return e.message ?: e.toString()
        }
    }
}
