package dev.sigo.plugin

import com.intellij.notification.Notification
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.notification.NotificationAction
import dev.sigo.plugin.settings.SigoConfigurable

internal object SigoNotifications {
    private const val GROUP = "SiGo"

    fun create(content: String, type: NotificationType): Notification =
        NotificationGroupManager.getInstance().getNotificationGroup(GROUP)
            .createNotification(SigoBundle.message("plugin.name"), content, type)

    fun error(project: Project?, content: String) {
        create(content, NotificationType.ERROR).addAction(openSettingsAction()).notify(project)
    }

    fun warning(project: Project?, content: String) {
        create(content, NotificationType.WARNING).notify(project)
    }

    fun info(project: Project?, content: String) {
        create(content, NotificationType.INFORMATION).notify(project)
    }

    fun openSettingsAction(): NotificationAction =
        NotificationAction.createSimple(SigoBundle.message("action.open.settings")) {
            ShowSettingsUtil.getInstance().showSettingsDialog(null, SigoConfigurable::class.java)
        }
}
