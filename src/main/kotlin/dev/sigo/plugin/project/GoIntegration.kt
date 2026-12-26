package dev.sigo.plugin.project

import com.goide.project.GoBuildTargetSettings
import com.goide.project.GoModuleSettings
import com.goide.sdk.GoSdk
import com.goide.sdk.GoSdkService
import com.goide.util.GoUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.util.xmlb.XmlSerializerUtil
import java.nio.file.Paths

/**
 * The Go plugin settings SiGo drives: the project's GOROOT, and each
 * module's build target (Settings | Go | GOROOT and Go | Build Tags): custom
 * tags, OS and Arch. OS and Arch matter because the Go plugin matches
 * GOARCH file name suffixes (_arm.go) against Arch alone, not the tags, so
 * they must be what sigoc loads packages with. Compiler and cgo are left as
 * they are.
 */
internal object GoIntegration {
    /** The project's Go SDK home, or null when none is set. */
    fun sdkHome(project: Project): String? {
        val module = ModuleManager.getInstance(project).modules.firstOrNull() ?: return null
        val url = GoSdkService.getInstance(project).getSdk(module).homeUrl?.takeIf { it.isNotEmpty() } ?: return null
        return VfsUtilCore.urlToPath(url).takeIf { it.isNotEmpty() }
    }

    /**
     * Points the project's GOROOT at [home]. Returns true if the SDK actually
     * changed. Call on the EDT.
     */
    fun setSdkHome(project: Project, home: String): Boolean {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (sameFile(sdkHome(project), home)) return false
        val sdk = GoSdk.fromHomePath(home).takeIf { it.isValid } ?: GoSdk.fromHomePath(home, true)
        if (!sdk.isValid) return false
        GoSdkService.getInstance(project).setSdk(sdk)
        // GoSdkService.setSdk schedules GoLibrariesUtil.updateLibraries via invokeLater
        // and calls cleanResolveCache *before* the new SDK roots are attached/indexed.
        // Schedule a follow-up cache drop after that invokeLater and smart mode complete.
        ApplicationManager.getApplication().invokeLater({
            if (project.isDisposed) return@invokeLater
            DumbService.getInstance(project).smartInvokeLater {
                if (!project.isDisposed) cleanResolveCache(project)
            }
        }, project.disposed)
        return true
    }

    /** Drops Go PSI/resolve caches and restarts code analysis in [project]. */
    fun cleanResolveCache(project: Project) {
        if (!project.isDisposed) GoUtil.cleanResolveCache(project)
    }

    /**
     * Turns on Go support in [module] (the Go plugin's "Go support is disabled
     * in module" banner) unless it is on. Call on the EDT, as the Go plugin does.
     */
    fun enableGoSupport(module: Module) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (module.isDisposed) return
        val settings = GoModuleSettings.getInstance(module)
        if (!settings.isGoSupportEnabled) settings.isGoSupportEnabled = true
    }

    /** The custom build tags of [module]. */
    fun customTags(module: Module): List<String> =
        GoModuleSettings.getInstance(module).buildTargetSettings.customFlags.orEmpty().toList()

    /** The OS and Arch of [module]'s build target. */
    fun osArch(module: Module): Pair<String?, String?> =
        GoModuleSettings.getInstance(module).buildTargetSettings.let { it.os to it.arch }

    /** The Go plugin's default host OS and Arch values ("default"). */
    fun defaultOsArch(): Pair<String, String> =
        GoBuildTargetSettings().let { it.os to it.arch }

    /**
     * Sets every module's custom build tags to [tags], and its OS and Arch
     * to [os] and [arch] unless they are empty. The Go plugin re-resolves
     * files and refreshes highlighting when they change. Call on the EDT.
     */
    fun setBuildTarget(project: Project, tags: List<String>, os: String = "", arch: String = "") {
        ApplicationManager.getApplication().assertIsDispatchThread()
        for (module in ModuleManager.getInstance(project).modules) {
            val settings = GoModuleSettings.getInstance(module)
            val current = settings.buildTargetSettings
            val wantOs = os.ifEmpty { current.os }
            val wantArch = arch.ifEmpty { current.arch }
            if (current.customFlags.orEmpty().toList() == tags && current.os == wantOs && current.arch == wantArch) continue
            settings.buildTargetSettings = GoBuildTargetSettings().also { copy ->
                XmlSerializerUtil.copyBean(current, copy)
                copy.customFlags = tags.toTypedArray()
                copy.os = wantOs
                copy.arch = wantArch
            }
        }
    }

    private fun sameFile(a: String?, b: String): Boolean =
        !a.isNullOrEmpty() && runCatching { Paths.get(a).toRealPath() == Paths.get(b).toRealPath() }.getOrDefault(a == b)
}
