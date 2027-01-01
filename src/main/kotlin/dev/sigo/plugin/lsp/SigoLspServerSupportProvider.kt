package dev.sigo.plugin.lsp

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspServerManager
import com.intellij.platform.lsp.api.LspServerSupportProvider
import com.intellij.platform.lsp.api.ProjectWideLspServerDescriptor
import com.intellij.platform.lsp.api.customization.LspCompletionSupport
import com.intellij.platform.lsp.api.customization.LspFormattingSupport
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoFileClassifier
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Starts the built-in SiGo language server (`sigoc lsp`) for Go files in SiGo
 * projects/packages so GoLand gets live authoritative SiGo compiler, C-interop,
 * and `compiler/check` diagnostics.
 *
 * Completion, hover, and jump-to-definition are handled natively by GoLand's
 * Go engine backed by [dev.sigo.plugin.lang.SigoCImportResolver],
 * [dev.sigo.plugin.lang.SigoCStubGotoDeclarationHandler], and
 * [dev.sigo.plugin.lang.SigoCKeywordCompletionContributor] to avoid duplicate
 * popups on Go symbols.
 */
class SigoLspServerSupportProvider : LspServerSupportProvider {
    override fun fileOpened(
        project: Project,
        file: VirtualFile,
        serverStarter: LspServerSupportProvider.LspServerStarter,
    ) {
        if (!shouldServeFile(project, file)) return
        if (!supportsLsp()) return
        serverStarter.ensureServerStarted(SigoLspServerDescriptor(project))
    }

    companion object {
        private val LOG = logger<SigoLspServerSupportProvider>()

        @Volatile
        private var cachedCapability: Triple<String, Long, Boolean>? = null

        /**
         * Checks whether the located `sigoc` binary advertises the `"lsp"`
         * capability in `sigoc ide version --json`, cached per binary path and
         * mtime so older `sigoc` binaries never trigger an LSP startup failure.
         */
        internal fun supportsLsp(): Boolean {
            val bin = Sigoc.locate() ?: return false
            val keyPath = bin.toAbsolutePath().normalize().toString()
            val mtime = runCatching { Files.getLastModifiedTime(bin).toMillis() }.getOrDefault(0L)
            val prev = cachedCapability
            if (prev != null && prev.first == keyPath && prev.second == mtime) {
                return prev.third
            }
            val supported = runCatching { Sigoc.ideVersion().hasLsp }.getOrDefault(false)
            cachedCapability = Triple(keyPath, mtime, supported)
            return supported
        }

        fun shouldServeFile(project: Project, file: VirtualFile): Boolean {
            if (ApplicationManager.getApplication().isUnitTestMode) return false
            if (project.isDisposed || !file.isValid || file.isDirectory) return false
            if (!file.name.endsWith(".go", ignoreCase = true)) return false
            if (!SigoSettings.getInstance().enableLsp) return false
            if (Sigoc.locate() == null) return false

            val svc = SigoProjectService.getInstance(project)
            val context = SigoFileClassifier.classify(file, svc.state.sdkRoot, svc.resolveHostGoRoot())
            return when (context) {
                SdkContext.SIGO -> true
                SdkContext.HOST -> false
                null -> svc.isConfigured
            }
        }

        /**
         * Builds the CLI arguments for `sigoc lsp` from the project's active target state.
         */
        internal fun buildLspArgs(
            configFile: String?,
            core: String?,
            cpu: String?,
            floatMode: String?,
        ): List<String> {
            val args = mutableListOf("lsp")
            if (!configFile.isNullOrBlank()) {
                args += listOf("--config", configFile)
                if (!core.isNullOrBlank()) args += listOf("--core", core)
            } else {
                if (!cpu.isNullOrBlank()) args += listOf("--cpu", cpu)
                if (!floatMode.isNullOrBlank()) args += listOf("--float", floatMode)
            }
            return args
        }

        /**
         * Restarts any running `sigoc lsp` instance for [project] so it picks up
         * updated target, `cModules`, or toolchain settings.
         */
        fun restartForProject(project: Project) {
            if (project.isDisposed) return
            cachedCapability = null
            runCatching {
                LspServerManager.getInstance(project)
                    .stopAndRestartIfNeeded(SigoLspServerSupportProvider::class.java)
            }.onFailure { e ->
                LOG.debug("Could not restart sigoc lsp: ${e.message}")
            }
        }
    }
}

private class SigoLspServerDescriptor(project: Project) : ProjectWideLspServerDescriptor(project, "SiGo") {
    override fun isSupportedFile(file: VirtualFile): Boolean =
        SigoLspServerSupportProvider.shouldServeFile(project, file)

    // GoLand's native Go engine + SigoCImportResolver / SigoCStubGotoDeclarationHandler /
    // SigoCKeywordCompletionContributor / SigoFormattingService handle completion, hover,
    // go-to-definition, and formatting without duplicating popups on Go symbols.
    override val lspFormattingSupport: LspFormattingSupport? = null
    override val lspCompletionSupport: LspCompletionSupport? = null
    override val lspHoverSupport: Boolean = false
    override val lspGoToDefinitionSupport: Boolean = false

    override fun createCommandLine(): GeneralCommandLine {
        val svc = SigoProjectService.getInstance(project)
        val s = svc.state
        val args = SigoLspServerSupportProvider.buildLspArgs(
            configFile = s.configFile,
            core = s.core,
            cpu = s.cpu ?: s.appliedCpu,
            floatMode = s.float,
        )
        val workDir: Path? = s.configFile
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Paths.get(it).toAbsolutePath().normalize().parent }.getOrNull() }
            ?: svc.projectDir
        return Sigoc.commandLine(workDir, *args.toTypedArray())
    }
}
