package dev.sigo.plugin.project

import com.intellij.openapi.project.Project
import dev.sigo.plugin.sigoc.Sigoc
import org.jetbrains.plugins.terminal.LocalTerminalCustomizer
import java.io.File

/**
 * Puts the directory holding sigoc first on PATH in the IDE's terminals in a
 * SiGo project, so `sigoc` there is the one the IDE uses.
 *
 * A shell's startup files can set PATH over what the terminal starts it
 * with. Shells with the IDE's shell integration (bash, zsh, fish,
 * PowerShell) prepend _INTELLIJ_FORCE_PREPEND_PATH to PATH after those
 * files run, so the directory goes there; other shells get it on PATH.
 *
 * Registered with order="last": up to 2025.1 the Go plugin's customizer
 * replaces _INTELLIJ_FORCE_PREPEND_PATH (with GOPATH/bin) instead of adding
 * to it, so this one runs after it and keeps what it set. Later releases
 * still run these customizers, before ShellExecOptionsCustomizer ones,
 * which add to the variable.
 */
class SigoTerminalPath : LocalTerminalCustomizer() {
    override fun customizeCommandAndEnvironment(
        project: Project,
        workingDirectory: String?,
        command: Array<String>,
        envs: MutableMap<String, String>,
    ): Array<String> {
        if (project.isDisposed) return command
        if (!SigoProjectService.getInstance(project).isConfigured && !SigoProjectDetector.isSigoProject(project)) return command
        val dir = Sigoc.locate()?.toAbsolutePath()?.parent ?: return command
        prependToPath(dir.toString(), command.firstOrNull(), envs)
        Sigoc.managedRoot()?.let { envs["SIGOROOT"] = it.toString() }
        return command
    }

    companion object {
        /** Set by the IDE's shell integration: prepended to PATH after the shell's startup files. */
        const val FORCE_PREPEND_PATH = "_INTELLIJ_FORCE_PREPEND_PATH"

        /** Shells the IDE has shell integration for, by executable name. */
        private val INTEGRATED_SHELLS = setOf("bash", "zsh", "fish", "powershell", "pwsh")

        /** Whether [shell], the terminal's command, runs with the IDE's shell integration. */
        fun hasShellIntegration(shell: String?): Boolean {
            val name = shell?.substringAfterLast('/')?.substringAfterLast('\\')?.removeSuffix(".exe") ?: return false
            return name in INTEGRATED_SHELLS
        }

        /**
         * Puts [dir] first on the PATH of a terminal running [shell], with
         * environment [envs]. Entries already set stay, after [dir].
         */
        fun prependToPath(
            dir: String,
            shell: String?,
            envs: MutableMap<String, String>,
            ideEnvironment: Map<String, String> = System.getenv(),
            separator: String = File.pathSeparator,
        ) {
            if (hasShellIntegration(shell)) {
                envs[FORCE_PREPEND_PATH] = join(dir, envs[FORCE_PREPEND_PATH], separator)
            } else {
                val key = envs.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
                envs[key] = join(dir, envs[key] ?: ideEnvironment["PATH"], separator)
            }
        }

        /** [dir] then the entries of [path] other than [dir]. */
        private fun join(dir: String, path: String?, separator: String): String =
            (listOf(dir) + path.orEmpty().split(separator).filter { it.isNotEmpty() && it != dir }).joinToString(separator)
    }
}
