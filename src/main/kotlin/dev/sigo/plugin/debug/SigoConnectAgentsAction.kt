package dev.sigo.plugin.debug

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.vfs.LocalFileSystem
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Tools | Share SiGo Debugging with AI Agents: debug sessions start through
 * `sigoc daemon` from now on, and the project's `.mcp.json` gets a `sigo`
 * server that reaches the same daemon (`sigoc mcp --connect`). The bridge
 * finds the daemon itself, so no token is written to the file.
 */
class SigoConnectAgentsAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val base = project.basePath ?: return
        val file = Path.of(base, ".mcp.json")
        val command = try {
            sigocCommand()
        } catch (ex: SigocException) {
            SigoNotifications.error(project, ex.message.orEmpty())
            return
        }
        try {
            val root = if (Files.exists(file)) JsonParser.parseString(Files.readString(file)).asJsonObject else JsonObject()
            val servers = root.getAsJsonObject("mcpServers") ?: JsonObject().also { root.add("mcpServers", it) }
            servers.add("sigo", JsonObject().apply {
                addProperty("command", command)
                add("args", JsonArray().apply { add("mcp"); add("--connect") })
            })
            Files.writeString(file, GsonBuilder().setPrettyPrinting().create().toJson(root) + "\n")
        } catch (ex: Exception) {
            SigoNotifications.error(project, SigoBundle.message("agents.mcp.json.invalid", file, ex.message.orEmpty()))
            return
        }
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)
        SigoSettings.getInstance().shareWithAgents = true
        SigoNotifications.info(project, SigoBundle.message("agents.connected", ".mcp.json", command))
    }

    /** sigoc by name when the agent finds it on PATH, else its path. */
    private fun sigocCommand(): String {
        val path = Sigoc.requireSigoc()
        val onPath = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparator)
            .any { dir -> dir.isNotEmpty() && runCatching { Files.isSameFile(Path.of(dir, path.fileName.toString()), path) }.getOrDefault(false) }
        return if (onPath) path.fileName.toString().removeSuffix(".exe") else path.toString()
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.basePath != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
