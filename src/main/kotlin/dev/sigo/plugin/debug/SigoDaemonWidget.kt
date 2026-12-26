package dev.sigo.plugin.debug

import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.Consumer
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoIcons
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.project.SigoProjectDetector
import dev.sigo.plugin.settings.SigoConfigurable
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc
import java.awt.Component
import java.awt.Point
import java.awt.event.MouseEvent
import javax.swing.Icon

class SigoDaemonWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = SigoDaemonWidget.ID

    override fun getDisplayName(): String = SigoBundle.message("daemon.widget.name")

    override fun isAvailable(project: Project): Boolean = SigoProjectDetector.isSigoProject(project)

    override fun createWidget(project: Project): StatusBarWidget = SigoDaemonWidget(project)
}

/**
 * The boards' state in the status bar while debugging is shared with AI
 * agents: each debug session's (running, halted, faulted), who drives it,
 * the agents connected and the probes kept connected; a click lists them,
 * with the daemon's log and a way to stop it. Gray while sharing is off,
 * when its popup offers to turn it on.
 */
class SigoDaemonWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.IconPresentation {
    private var statusBar: StatusBar? = null
    private val watcher get() = SigoDaemonWatcher.getInstance(project)

    override fun ID(): String = ID

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        val connection = project.messageBus.connect(this)
        connection.subscribe(SigoDaemonWatcher.TOPIC, SigoDaemonWatcher.Listener { update() })
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(SigoSettings.SHARING_TOPIC, SigoSettings.SharingListener { update() })
        watcher.update()
    }

    private fun update() {
        ApplicationManager.getApplication().invokeLater({ statusBar?.updateWidget(ID) }, project.disposed)
    }

    override fun getIcon(): Icon? {
        if (!SigoSettings.getInstance().shareWithAgents) return SigoIcons.SIGO_IDLE
        val st = watcher.status ?: return SigoIcons.SIGO_IDLE
        return when {
            !st.running -> SigoIcons.SIGO_IDLE
            st.sessions.any { it.faulted } -> SigoIcons.SIGO_FAULTED
            st.sessions.any { it.state == "stopped" } -> SigoIcons.SIGO_HALTED
            st.sessions.any { it.state == "running" || it.state == "launching" } -> SigoIcons.SIGO_RUNNING
            else -> SigoIcons.SIGO_IDLE
        }
    }

    override fun getTooltipText(): String = describe(watcher.status).joinToString("<br>", "<html>", "</html>") { escape(it) }

    /** What the widget says about [st], a line each. */
    private fun describe(st: DaemonStatus?): List<String> {
        if (!SigoSettings.getInstance().shareWithAgents) return listOf(SigoBundle.message("daemon.widget.off"))
        if (st == null || !st.running) return listOf(SigoBundle.message("daemon.widget.none"))
        val lines = mutableListOf<String>()
        if (st.sessions.isEmpty()) lines += SigoBundle.message("daemon.widget.no.session")
        for (s in st.sessions) lines += sessionLine(s)
        for (k in st.kept.filter { !it.inUse }) lines += SigoBundle.message("daemon.widget.kept", k.board, k.backend)
        lines += SigoBundle.message("daemon.widget.clients", st.agents, st.ides)
        st.serial?.takeIf { it.running }?.let { lines += SigoBundle.message("daemon.widget.serial", it.port.ifEmpty { "auto" }) }
        return lines
    }

    private fun sessionLine(s: DaemonSession): String {
        val state = when {
            s.faulted -> SigoBundle.message("daemon.widget.faulted", s.description.ifEmpty { s.reason })
            s.state == "stopped" -> SigoBundle.message("daemon.widget.halted", s.reason)
            s.state == "running" -> SigoBundle.message("daemon.widget.running")
            s.state == "launching" -> SigoBundle.message("daemon.widget.launching")
            else -> s.state
        }
        val at = s.location?.takeIf { s.state == "stopped" && it.file.isNotEmpty() }
            ?.let { " " + SigoBundle.message("daemon.widget.at", it.file.substringAfterLast('/'), it.line) }.orEmpty()
        val driver = when (s.controller) {
            "ide" -> " " + SigoBundle.message("daemon.widget.driver.ide")
            "agent" -> " " + SigoBundle.message("daemon.widget.driver.agent")
            else -> ""
        }
        return "${s.board}: $state$at$driver"
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { event -> showPopup(event.component) }

    private fun showPopup(component: Component) {
        val st = watcher.status
        val group = DefaultActionGroup()
        for (line in describe(st)) group.add(info(line))
        group.addSeparator()
        if (!SigoSettings.getInstance().shareWithAgents) {
            ActionManager.getInstance().getAction("Sigo.ConnectAgents")?.let { group.add(it) }
        }
        if (st != null && st.running && st.log.isNotEmpty()) {
            group.add(object : DumbAwareAction(SigoBundle.message("daemon.widget.log"), null, AllIcons.Actions.ShowAsTree) {
                override fun actionPerformed(e: AnActionEvent) {
                    val file = LocalFileSystem.getInstance().refreshAndFindFileByPath(st.log) ?: return
                    FileEditorManager.getInstance(project).openFile(file, true)
                }
            })
            group.add(object : DumbAwareAction(SigoBundle.message("daemon.widget.stop"), null, AllIcons.Actions.Suspend) {
                override fun actionPerformed(e: AnActionEvent) = stopDaemon()
            })
        }
        group.add(object : DumbAwareAction(SigoBundle.message("daemon.widget.settings"), null, AllIcons.General.Settings) {
            override fun actionPerformed(e: AnActionEvent) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, SigoConfigurable::class.java)
            }
        })
        val popup = JBPopupFactory.getInstance().createActionGroupPopup(
            SigoBundle.message("daemon.widget.popup.title"),
            group,
            DataManager.getInstance().getDataContext(component),
            JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
            true,
        )
        popup.show(RelativePoint(component, Point(0, -popup.content.preferredSize.height)))
    }

    private fun info(text: String) = object : DumbAwareAction(text) {
        override fun actionPerformed(e: AnActionEvent) {}
    }

    private fun stopDaemon() {
        val base = project.basePath ?: return
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, SigoBundle.message("daemon.widget.stopping")) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val out = com.intellij.execution.process.CapturingProcessHandler(
                        Sigoc.commandLine(null, "daemon", "stop", "--project", base),
                    ).runProcess(30_000)
                    if (out.exitCode != 0) SigoNotifications.error(project, out.stderr.trim().ifEmpty { out.stdout.trim() })
                } catch (e: Exception) {
                    SigoNotifications.error(project, e.message.orEmpty())
                }
            }
        })
    }

    override fun dispose() {
        statusBar = null
    }

    companion object {
        const val ID = "SigoDaemon"
    }
}
