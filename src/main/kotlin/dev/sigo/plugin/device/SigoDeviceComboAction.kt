package dev.sigo.plugin.device

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.sigoc.ConnectedDevice
import javax.swing.Icon
import javax.swing.JComponent

/** The main toolbar's device picker: where SiGo Flash and Test configurations program. */
class SigoDeviceComboAction : ComboBoxAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val visible = project != null && SigoProjectService.getInstance(project).isConfigured
        e.presentation.isEnabledAndVisible = visible
        if (!visible) return
        val service = SigoDeviceService.getInstance(project!!)
        service.startPolling()
        val selected = service.selected
        when {
            service.selectedId == null -> {
                e.presentation.text = SigoBundle.message("device.auto")
                e.presentation.icon = AllIcons.General.ExternalTools
            }
            selected != null -> {
                e.presentation.text = selected.label
                e.presentation.icon = iconOf(selected)
            }
            else -> {
                e.presentation.text = SigoBundle.message("device.missing", service.selectedLabel ?: service.selectedId!!)
                e.presentation.icon = AllIcons.General.Warning
            }
        }
        e.presentation.description = SigoBundle.message("device.description")
    }

    override fun createPopupActionGroup(button: JComponent, context: com.intellij.openapi.actionSystem.DataContext): DefaultActionGroup {
        val project = context.getData(com.intellij.openapi.actionSystem.CommonDataKeys.PROJECT)
            ?: return DefaultActionGroup()
        val service = SigoDeviceService.getInstance(project)
        service.refresh()
        val group = DefaultActionGroup()
        group.add(SelectAction(project, null, SigoBundle.message("device.auto"), AllIcons.General.ExternalTools))
        val devices = service.devices
        if (devices.isNotEmpty()) group.add(Separator.create(SigoBundle.message("device.attached")))
        for (device in devices) {
            group.add(SelectAction(project, device, device.label, iconOf(device)))
        }
        if (devices.isEmpty()) {
            group.add(DumbAwareAction.create(service.lastError ?: SigoBundle.message("device.none")) {}.apply {
                templatePresentation.isEnabled = false
            })
        }
        group.add(Separator.create())
        group.add(DumbAwareAction.create(SigoBundle.message("device.refresh"), AllIcons.Actions.Refresh) { service.refresh() })
        return group
    }

    private class SelectAction(
        private val project: Project,
        private val device: ConnectedDevice?,
        text: String,
        icon: Icon,
    ) : DumbAwareToggleAction(text, describe(device), icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT

        override fun isSelected(e: AnActionEvent): Boolean =
            SigoDeviceService.getInstance(project).selectedId == device?.id

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            SigoDeviceService.getInstance(project).select(device)
        }
    }

    companion object {
        fun iconOf(device: ConnectedDevice): Icon = when (device.kind) {
            "probe" -> AllIcons.Actions.StartDebugger
            "serial" -> AllIcons.Nodes.Console
            "uf2" -> AllIcons.Nodes.Folder
            else -> AllIcons.Nodes.Deploy
        }

        private fun describe(device: ConnectedDevice?): String? {
            device ?: return SigoBundle.message("device.auto.description")
            val parts = mutableListOf(device.kind)
            if (device.vid.isNotEmpty()) parts += "${device.vid}:${device.pid}"
            if (device.port.isNotEmpty() && device.port != device.id) parts += device.port
            if (device.programmers.isNotEmpty()) parts += device.programmers.joinToString(", ")
            return parts.joinToString(" · ")
        }
    }
}
