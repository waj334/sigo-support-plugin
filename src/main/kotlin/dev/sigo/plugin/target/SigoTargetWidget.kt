package dev.sigo.plugin.target

import com.goide.project.GoModuleSettings
import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.Consumer
import com.intellij.util.concurrency.AppExecutorUtil
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.project.GoIntegration
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoProjectDetector
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import dev.sigo.plugin.sigoc.TargetSummary
import java.awt.Component
import java.awt.Point
import java.awt.event.MouseEvent

class SigoTargetWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = SigoTargetWidget.ID

    override fun getDisplayName(): String = SigoBundle.message("widget.name")

    override fun isAvailable(project: Project): Boolean = SigoProjectDetector.isSigoProject(project)

    override fun createWidget(project: Project): StatusBarWidget = SigoTargetWidget(project)
}

/** "SiGo: target.yaml [cm7]" in the status bar; a click switches the target. */
class SigoTargetWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    private var statusBar: StatusBar? = null

    override fun ID(): String = ID

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        val connection = project.messageBus.connect(this)
        connection.subscribe(SigoProjectService.TOPIC, SigoProjectService.Listener { update() })
        connection.subscribe(GoModuleSettings.BUILD_TARGET_TOPIC, GoModuleSettings.BuildTargetListener { _, _ -> update() })
    }

    private fun update() {
        ApplicationManager.getApplication().invokeLater({ statusBar?.updateWidget(ID) }, project.disposed)
    }

    private val service get() = SigoProjectService.getInstance(project)

    /** The module's tags differ from those SiGo last wrote: edited by hand. */
    private fun tagsEdited(): Boolean {
        if (!service.isConfigured || service.activeContext != SdkContext.SIGO) return false
        val module = ModuleManager.getInstance(project).modules.firstOrNull() ?: return false
        return GoIntegration.customTags(module) != service.appliedTags
    }

    override fun getText(): String {
        val target = service.activeTarget?.label(service.projectDir)
        return when {
            !service.isConfigured -> SigoBundle.message("widget.not.configured")
            target == null -> SigoBundle.message("widget.no.target")
            tagsEdited() -> SigoBundle.message("widget.target.edited", target)
            else -> SigoBundle.message("widget.target", target)
        }
    }

    override fun getTooltipText(): String = buildString {
        append(SigoBundle.message("widget.tooltip"))
        if (service.activeContext == SdkContext.HOST) {
            append("\n").append(SigoBundle.message("widget.tooltip.host"))
        } else if (tagsEdited()) {
            append("\n").append(SigoBundle.message("widget.tooltip.edited"))
        }
        if (service.appliedTags.isNotEmpty()) append("\n").append(service.appliedTags.joinToString(" "))
    }

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { event -> showTargets(event.component) }

    private fun showTargets(component: Component) {
        ReadAction.nonBlocking<List<SigoTarget>> { SigoTargetDiscovery.discover(project) }
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(ModalityState.any()) { targets -> showPopup(component, targets) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun showPopup(component: Component, targets: List<SigoTarget>) {
        val active = service.activeTarget
        val group = DefaultActionGroup()
        for (target in targets) {
            group.add(TargetAction(target, target == active))
        }
        active?.takeIf { !it.isConfig }?.let { group.add(TargetAction(it, true)) }
        group.addSeparator()
        group.add(object : DumbAwareAction(SigoBundle.message("widget.choose.cpu")) {
            override fun actionPerformed(e: AnActionEvent) = chooseCpu(component)
        })
        group.add(object : DumbAwareAction(SigoBundle.message("widget.reconfigure"), null, AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = service.configure(quiet = false)
        })
        ActionManager.getInstance().getAction("Sigo.OpenSettings")?.let { group.add(it) }

        val popup = JBPopupFactory.getInstance().createActionGroupPopup(
            SigoBundle.message("widget.popup.title"),
            group,
            DataManager.getInstance().getDataContext(component),
            JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
            true,
        )
        showAbove(popup, component)
    }

    private inner class TargetAction(private val target: SigoTarget, active: Boolean) :
        DumbAwareAction(target.label(service.projectDir), null, if (active) AllIcons.Actions.Checked else null) {
        override fun actionPerformed(e: AnActionEvent) = service.selectTarget(target)
    }

    /** Picks a bare CPU from `sigoc targets`, using hardfp when it has an FPU. */
    private fun chooseCpu(component: Component) {
        object : Task.Backgroundable(project, SigoBundle.message("widget.loading.cpus"), true) {
            override fun run(indicator: ProgressIndicator) {
                val targets = try {
                    Sigoc.targets(service.projectDir)
                } catch (e: SigocException) {
                    SigoNotifications.error(project, e.message.orEmpty())
                    return
                }
                ApplicationManager.getApplication().invokeLater({ showCpuPopup(component, targets) }, project.disposed)
            }
        }.queue()
    }

    private fun showCpuPopup(component: Component, targets: List<TargetSummary>) {
        val popup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(targets.sortedBy { it.cpu })
            .setTitle(SigoBundle.message("widget.choose.cpu.title"))
            .setRenderer(textListCellRenderer { t -> t?.let { "${it.cpu}  ${it.series} ${it.core}" } })
            .setNamerForFiltering { it.cpu + " " + it.series }
            .setItemChosenCallback { t ->
                val float = if (t.fpu.isEmpty() || t.fpu == "none") "softfp" else "hardfp"
                service.selectTarget(SigoTarget(cpu = t.cpu, float = float))
            }
            .createPopup()
        showAbove(popup, component)
    }

    private fun showAbove(popup: JBPopup, component: Component) {
        val height = popup.content.preferredSize.height
        popup.show(RelativePoint(component, Point(0, -height)))
    }

    override fun dispose() {
        statusBar = null
    }

    companion object {
        const val ID = "SigoTarget"
    }
}
