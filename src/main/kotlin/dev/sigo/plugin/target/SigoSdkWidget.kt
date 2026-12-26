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
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SdkMode
import dev.sigo.plugin.project.SigoProjectDetector
import dev.sigo.plugin.project.SigoProjectService
import java.awt.Component
import java.awt.Point
import java.awt.event.MouseEvent

class SigoSdkWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = SigoSdkWidget.ID

    override fun getDisplayName(): String = SigoBundle.message("sdk.widget.name")

    override fun isAvailable(project: Project): Boolean = SigoProjectDetector.isSigoProject(project)

    override fun createWidget(project: Project): StatusBarWidget = SigoSdkWidget(project)
}

/**
 * "SDK: Auto (SiGo)" / "SDK: Auto (Go)" / "SDK: Go" / "SDK: SiGo" in the
 * status bar; a click switches between Auto, Go, and SiGo GOROOT modes.
 */
class SigoSdkWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    private var statusBar: StatusBar? = null

    private val service get() = SigoProjectService.getInstance(project)

    override fun ID(): String = ID

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        val connection = project.messageBus.connect(this)
        connection.subscribe(SigoProjectService.TOPIC, SigoProjectService.Listener { update() })
    }

    private fun update() {
        ApplicationManager.getApplication().invokeLater({ statusBar?.updateWidget(ID) }, project.disposed)
    }

    override fun getText(): String {
        val cpu = service.activeCpu
        val label = when (service.sdkMode) {
            SdkMode.AUTO -> {
                if (service.activeContext == SdkContext.HOST) {
                    SigoBundle.message("sdk.widget.auto.active", SigoBundle.message("sdk.widget.mode.go"))
                } else {
                    val sigo = SigoBundle.message("sdk.widget.mode.sigo")
                    val active = if (cpu != null) "$sigo · $cpu" else sigo
                    SigoBundle.message("sdk.widget.auto.active", active)
                }
            }
            SdkMode.GO -> SigoBundle.message("sdk.widget.mode.go")
            SdkMode.SIGO -> {
                val sigo = SigoBundle.message("sdk.widget.mode.sigo")
                if (cpu != null) "$sigo ($cpu)" else sigo
            }
        }
        return SigoBundle.message("sdk.widget.text", label)
    }

    override fun getTooltipText(): String = buildString {
        append(SigoBundle.message("sdk.widget.tooltip"))
        append("\n")
        append(
            when (service.sdkMode) {
                SdkMode.AUTO -> SigoBundle.message("sdk.widget.tooltip.auto")
                SdkMode.GO -> SigoBundle.message("sdk.widget.tooltip.go")
                SdkMode.SIGO -> SigoBundle.message("sdk.widget.tooltip.sigo")
            }
        )
        if (service.activeContext != SdkContext.HOST) {
            service.activeCpu?.let { cpu ->
                append("\n").append(SigoBundle.message("sdk.widget.tooltip.cpu", cpu))
            }
        }
    }

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { event -> showPopup(event.component) }

    private fun showPopup(component: Component) {
        val current = service.sdkMode
        val group = DefaultActionGroup()
        group.add(choice(SigoBundle.message("sdk.widget.mode.auto"), SigoBundle.message("sdk.widget.tooltip.auto"), SdkMode.AUTO, current == SdkMode.AUTO))
        group.add(choice(SigoBundle.message("sdk.widget.mode.go"), SigoBundle.message("sdk.widget.tooltip.go"), SdkMode.GO, current == SdkMode.GO))
        group.add(choice(SigoBundle.message("sdk.widget.mode.sigo"), SigoBundle.message("sdk.widget.tooltip.sigo"), SdkMode.SIGO, current == SdkMode.SIGO))

        val popup = JBPopupFactory.getInstance().createActionGroupPopup(
            SigoBundle.message("sdk.widget.popup.title"),
            group,
            DataManager.getInstance().getDataContext(component),
            JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
            true,
        )
        popup.show(RelativePoint(component, Point(0, -popup.content.preferredSize.height)))
    }

    private fun choice(text: String, description: String, mode: SdkMode, selected: Boolean) =
        object : DumbAwareAction(text, description, if (selected) AllIcons.Actions.Checked else null) {
            override fun actionPerformed(e: AnActionEvent) {
                service.sdkMode = mode
            }
        }

    override fun dispose() {
        statusBar = null
    }

    companion object {
        const val ID = "SigoSdk"
    }
}
