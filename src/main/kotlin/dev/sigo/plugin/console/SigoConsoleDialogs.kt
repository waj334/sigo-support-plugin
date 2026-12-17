package dev.sigo.plugin.console

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.device.SigoDeviceService
import dev.sigo.plugin.settings.SigoSettings
import javax.swing.JComponent

/** Choosing and configuring a console port. */
object SigoConsoleDialogs {
    val BAUD_RATES = listOf(9600, 19200, 38400, 57600, 115200, 230400, 460800, 921600, 1000000, 2000000)
    val EOLS = listOf("lf", "cr", "crlf")

    /** Asks for a port's settings, starting from [spec]. Null when cancelled. */
    fun editSpec(project: Project, spec: SerialPortSpec): SerialPortSpec? {
        var port = spec.port
        var baud = spec.baud
        var eol = spec.eol
        val ok = object : DialogWrapper(project) {
            init {
                title = SigoBundle.message("console.settings.title")
                init()
            }

            override fun createCenterPanel(): JComponent = panel {
                row(SigoBundle.message("console.port")) {
                    textField().bindText({ port }, { port = it.trim() }).align(AlignX.FILL)
                        .comment(SigoBundle.message("console.port.comment"))
                }
                row(SigoBundle.message("settings.console.baud")) {
                    comboBox(BAUD_RATES).bindItem({ baud }, { baud = it ?: baud })
                        .applyToComponent { isEditable = true }
                }
                row(SigoBundle.message("settings.console.eol")) {
                    comboBox(EOLS, textListCellRenderer { it?.uppercase() }).bindItem({ eol }, { eol = it ?: eol })
                }
            }
        }.showAndGet()
        if (!ok) return null
        val title = if (port == spec.port) spec.title else port.ifEmpty { SigoBundle.message("console.tab.auto") }
        return SerialPortSpec(port, baud, eol, title)
    }

    /** Lets the user pick an attached serial port, or enter one, and opens it. */
    fun chooseAndOpen(project: Project, anchor: JComponent? = null) {
        val devices = SigoDeviceService.getInstance(project)
        devices.refreshNow()
        val ports = devices.devices.filter { it.console && it.port.isNotEmpty() }
        val other = SigoBundle.message("console.open.other")
        val items = ports.map { "${it.label} — ${it.port}" } + other
        val popup = JBPopupFactory.getInstance().createPopupChooserBuilder(items)
            .setTitle(SigoBundle.message("console.open.title"))
            .setItemChosenCallback { chosen ->
                val settings = SigoSettings.getInstance()
                val service = SigoSerialConsoleService.getInstance(project)
                if (chosen == other) {
                    editSpec(project, SerialPortSpec("", settings.consoleBaud, settings.consoleEol))?.let { service.open(it) }
                } else {
                    val device = ports[items.indexOf(chosen)]
                    service.open(SerialPortSpec(device.port, settings.consoleBaud, settings.consoleEol, device.product.ifEmpty { device.port }))
                }
            }
            .createPopup()
        if (anchor != null) popup.showUnderneathOf(anchor) else popup.showCenteredInCurrentWindow(project)
    }
}
