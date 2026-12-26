package dev.sigo.plugin.project

import com.goide.execution.extension.GoExecutorExtension
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Gives the IDE's terminals the user's own GOROOT in a SiGo project.
 *
 * SiGo points the project's Go SDK at its merged root (sigoc root) so the
 * editor resolves SiGo's standard library, and the Go plugin exports the
 * SDK as GOROOT into terminals, where it breaks the user's own Go builds.
 * sigoc needs only SIGOROOT. So a terminal gets the GOROOT the project had
 * before SiGo set its SDK, else the IDE's own GOROOT, else an empty one,
 * which the go command treats as unset.
 *
 * The Go plugin applies executor extensions' environment over its GOROOT
 * when it sets up a terminal, both before 2025.3 (GoLocalTerminalCustomizer)
 * and after (GoShellExecOptionsCustomizer). Its run configurations and
 * tools keep the SDK's GOROOT.
 */
class SigoTerminalGoRoot : GoExecutorExtension() {
    override fun getExtraEnvironment(project: Project, module: Module?, environment: MutableMap<String, String>): Map<String, String> {
        if (environment["TERMINAL_EMULATOR"] != TERMINAL) return emptyMap()
        val sdk = GoIntegration.sdkHome(project) ?: return emptyMap()
        if (!isSigoRoot(sdk)) return emptyMap()
        return mapOf("GOROOT" to userGoRoot(project))
    }

    companion object {
        /** What the JetBrains terminal sets TERMINAL_EMULATOR to. */
        private const val TERMINAL = "JetBrains-JediTerm"

        /** The GOROOT the user would have without SiGo, or "" for none. */
        fun userGoRoot(project: Project, ideEnvironment: Map<String, String> = System.getenv()): String {
            val state = project.getService(SigoProjectService::class.java)?.state
            return listOfNotNull(state?.userGoRoot, state?.hostGoRoot, ideEnvironment["GOROOT"])
                .firstOrNull { it.isNotBlank() && Files.isDirectory(Paths.get(it)) && !isSigoRoot(it) }
                .orEmpty()
        }

        /** Whether [path] is a SiGo root, which `sigoc root` marks with .sigo-version. */
        fun isSigoRoot(path: String): Boolean =
            runCatching { Files.exists(Paths.get(path, ".sigo-version")) }.getOrDefault(false)
    }
}
