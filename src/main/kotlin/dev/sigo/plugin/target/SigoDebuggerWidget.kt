package dev.sigo.plugin.target

import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.Consumer
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.device.SigoDeviceService
import dev.sigo.plugin.project.SigoProjectDetector
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.run.SigoCommand
import java.awt.Component
import java.awt.Point
import java.awt.event.MouseEvent

class SigoDebuggerWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = SigoDebuggerWidget.ID

    override fun getDisplayName(): String = SigoBundle.message("debugger.widget.name")

    override fun isAvailable(project: Project): Boolean = SigoProjectDetector.isSigoProject(project)

    override fun createWidget(project: Project): StatusBarWidget = SigoDebuggerWidget(project)
}

/**
 * "Debugger: jlink" in the status bar; a click picks the debug backend every
 * SiGo debug session uses, or leaves it to each run configuration.
 */
class SigoDebuggerWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    private var statusBar: StatusBar? = null

    private val service get() = SigoProjectService.getInstance(project)

    override fun ID(): String = ID

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        val connection = project.messageBus.connect(this)
        connection.subscribe(SigoProjectService.TOPIC, SigoProjectService.Listener { update() })
        connection.subscribe(SigoDeviceService.TOPIC, SigoDeviceService.Listener { update() })
    }

    private fun update() {
        ApplicationManager.getApplication().invokeLater({ statusBar?.updateWidget(ID) }, project.disposed)
    }

    override fun getText(): String =
        SigoBundle.message("debugger.widget.text", service.debugger ?: SigoBundle.message("debugger.widget.config"))

    override fun getTooltipText(): String = SigoBundle.message("debugger.widget.tooltip") + "\n" +
        SigoBundle.message(if (service.debugger == null) "debugger.widget.tooltip.config" else "debugger.widget.tooltip.set")

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { event -> showPopup(event.component) }

    private fun showPopup(component: Component) {
        val active = service.debugger
        val group = DefaultActionGroup()
        group.add(choice(SigoBundle.message("debugger.widget.use.config"), null, active == null))
        group.addSeparator()
        // The toolbar device's backends first, under its name.
        val device = SigoDeviceService.getInstance(project).selected
        val supported = device?.debugBackends.orEmpty()
        if (supported.isNotEmpty()) {
            group.addSeparator(SigoBundle.message("debugger.widget.supported", device!!.label))
            supported.forEach { group.add(choice(it, it, it == active)) }
            group.addSeparator()
        }
        (SigoCommand.DEBUG_BACKENDS - supported.toSet()).forEach { group.add(choice(it, it, it == active)) }
        // A backend typed into a run configuration that the list lacks.
        if (active != null && active !in SigoCommand.DEBUG_BACKENDS && active !in supported) {
            group.add(choice(active, active, true))
        }
        val popup = JBPopupFactory.getInstance().createActionGroupPopup(
            SigoBundle.message("debugger.widget.popup.title"),
            group,
            DataManager.getInstance().getDataContext(component),
            JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
            true,
        )
        popup.show(RelativePoint(component, Point(0, -popup.content.preferredSize.height)))
    }

    private fun choice(text: String, backend: String?, selected: Boolean) =
        object : DumbAwareAction(text, null, if (selected) AllIcons.Actions.Checked else null) {
            override fun actionPerformed(e: AnActionEvent) {
                service.debugger = backend
            }
        }

    override fun dispose() {
        statusBar = null
    }

    companion object {
        const val ID = "SigoDebugger"
    }
}
