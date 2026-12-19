package dev.sigo.plugin.debug

import com.intellij.ui.ScrollPaneFactory
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JViewport

/**
 * A scroll pane for a debugger tab's table. The viewport repaints what it
 * shows on every scroll instead of blitting: in the debugger's tabs a blit
 * copies stale pixels (border strokes, old rows) past the table's columns,
 * and they stay until something repaints the whole view.
 */
fun tableScrollPane(table: JTable): JScrollPane {
    table.fillsViewportHeight = true
    return ScrollPaneFactory.createScrollPane(table).apply {
        viewport.scrollMode = JViewport.SIMPLE_SCROLL_MODE
        viewport.background = table.background
    }
}
