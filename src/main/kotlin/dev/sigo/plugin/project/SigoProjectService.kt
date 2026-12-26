package dev.sigo.plugin.project

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.messages.Topic
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.lang.SigoDirectives
import dev.sigo.plugin.yaml.SigoTargetSchemas
import dev.sigo.plugin.sigoc.IdeInfo
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import dev.sigo.plugin.target.SigoTarget
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * A project's SiGo setup: whether it is configured, its active target and
 * the tags last written for it. Saved in the workspace file, like the Go
 * plugin's GOROOT, since the SDK path is per machine.
 */
@Service(Service.Level.PROJECT)
@State(name = "SigoProject", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class SigoProjectService(private val project: Project) :
    SimplePersistentStateComponent<SigoProjectService.State>(State()) {

    class State : BaseState() {
        var configured by property(false)
        /** The user dismissed the "Configure SiGo" notification. */
        var declined by property(false)
        var configFile by string(null)
        var core by string(null)
        var cpu by string(null)
        var float by string(null)
        var sdkRoot by string(null)
        /** The host Go SDK reported by `sigoc ide info` (fallback when userGoRoot was not captured). */
        var hostGoRoot by string(null)
        var sigoc by string(null)
        /** The tags SiGo last wrote, space-separated. */
        var appliedTags by string(null)
        /** The GOOS and GOARCH SiGo last wrote. */
        var appliedGoos by string(null)
        var appliedGoarch by string(null)
        /** The target CPU of the active SiGo configuration (e.g. "atsamd21g18a", "stm32h747xi"). */
        var appliedCpu by string(null)
        /** The project's Go SDK before SiGo set it: what terminals and host Go editors get as GOROOT. */
        var userGoRoot by string(null)
        /** The project's build tags / GOOS / GOARCH before SiGo set them. */
        var userTags by string(null)
        var userGoos by string(null)
        var userGoarch by string(null)
        /** The status bar's debug backend (sigoc gdb -p); null: the run configuration's. */
        var debugger by string(null)
        /** Status bar SDK override: "auto" (follow focused editor), "go", or "sigo". */
        var sdkMode by string(SdkMode.AUTO.id)
    }

    fun interface Listener {
        /** The active target, the SDK or the applied tags changed. */
        fun changed()
    }

    @Volatile
    private var lastInfo: IdeInfo? = null

    private data class TargetCacheKey(val configFile: String, val core: String)
    private data class CachedIdeInfo(val mtimeMillis: Long, val info: IdeInfo)
    private val ideInfoCache = ConcurrentHashMap<TargetCacheKey, CachedIdeInfo>()
    private val focusGeneration = AtomicLong()

    /** Whether GoLand's GOROOT and build tags currently hold SiGo's or the host Go's settings; null before first apply. */
    @Volatile
    var activeContext: SdkContext? = null
        private set

    /** The last `sigoc ide info` for the active target, if any yet. */
    val info: IdeInfo? get() = lastInfo

    val projectDir: Path? get() = runCatching { project.guessProjectDir()?.toNioPath() }.getOrNull()

    val isConfigured: Boolean get() = state.configured

    var declined: Boolean
        get() = state.declined
        set(value) {
            state.declined = value
        }

    /** Status bar SDK mode: Auto (follow focused editor), Go (force host), or SiGo (force SiGo). */
    var sdkMode: SdkMode
        get() = SdkMode.fromId(state.sdkMode)
        set(value) {
            state.sdkMode = value.id
            if (state.configured) {
                val applyNow = {
                    when (value) {
                        SdkMode.GO -> applyContext(SdkContext.HOST)
                        SdkMode.SIGO -> applyContext(SdkContext.SIGO)
                        SdkMode.AUTO -> {
                            val focused = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
                            val classified = focused?.let {
                                SigoFileClassifier.classifyWithTarget(it, sdkRoot = state.sdkRoot, hostGoRoot = resolveHostGoRoot())
                            }
                            when {
                                classified?.context == SdkContext.HOST && resolveHostGoRoot() != null ->
                                    applyContext(SdkContext.HOST)
                                classified?.targetFile != null ->
                                    activateTargetForFile(
                                        classified.targetFile,
                                        runCatching { focused.toNioPath().toAbsolutePath().normalize() }.getOrNull(),
                                    )
                                else -> applyContext(SdkContext.SIGO)
                            }
                        }
                    }
                }
                if (ApplicationManager.getApplication().isDispatchThread) {
                    applyNow()
                } else {
                    ApplicationManager.getApplication().invokeLater(applyNow, project.disposed)
                }
            }
            project.messageBus.syncPublisher(TOPIC).changed()
        }

    /** The status bar's debug backend, used over the run configuration's; null when unset. */
    var debugger: String?
        get() = state.debugger?.takeIf { it.isNotEmpty() }
        set(value) {
            state.debugger = value?.takeIf { it.isNotEmpty() }
            project.messageBus.syncPublisher(TOPIC).changed()
        }

    val activeTarget: SigoTarget?
        get() {
            val s = state
            if (!s.configFile.isNullOrEmpty() || !s.cpu.isNullOrEmpty()) {
                return SigoTarget(s.configFile, s.core, s.cpu, s.float)
            }
            return null
        }

    val appliedTags: List<String>
        get() = state.appliedTags.orEmpty().split(' ').filter { it.isNotEmpty() }

    /** The target CPU configured for the active SiGo target (e.g. "atsamd21g18a"), or null if unknown. */
    val activeCpu: String?
        get() = state.appliedCpu?.takeIf { it.isNotBlank() } ?: state.cpu?.takeIf { it.isNotBlank() }

    /** The target used until one is chosen: the project's top-level target.yaml. */
    fun defaultTarget(): SigoTarget? =
        SigoProjectDetector.defaultTargetFile(project)?.let { SigoTarget(configFile = it.toNioPath().toString()) }

    /**
     * Configures the project in the background: checks sigoc, stages the SDK
     * when its stamp is stale, sets GOROOT, and writes [target]'s build tags.
     * [quiet] reports only failures.
     */
    fun configure(target: SigoTarget? = activeTarget ?: defaultTarget(), quiet: Boolean = false) {
        object : Task.Backgroundable(project, SigoBundle.message("configure.progress"), true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val result = resolve(target, indicator)
                    ApplicationManager.getApplication().invokeLater({ apply(target, result, quiet) }, project.disposed)
                } catch (e: SigocException) {
                    LOG.info("SiGo configuration failed", e)
                    SigoNotifications.error(project, SigoBundle.message("configure.failed", e.message.orEmpty()))
                }
            }
        }.queue()
    }

    private fun resolve(target: SigoTarget?, indicator: ProgressIndicator): IdeInfo {
        indicator.text = SigoBundle.message("configure.progress.version")
        val version = Sigoc.ideVersion()
        if (version.ideInterface < Sigoc.MIN_IDE_INTERFACE) {
            throw SigocException(
                SigoBundle.message("sigoc.too.old", version.sigoc, version.ideInterface, Sigoc.MIN_IDE_INTERFACE)
            )
        }
        checkInstallation(indicator)
        indicator.text = SigoBundle.message("configure.progress.target")
        val dir = target?.workDir(projectDir ?: Paths.get(".")) ?: projectDir
            ?: throw SigocException("the project has no directory")
        val info = Sigoc.ideInfo(dir, target?.configFile, target?.core, target?.cpu, target?.float)
        if (info.sdkStatus != "ok") {
            indicator.text = SigoBundle.message("configure.progress.sdk", info.sdkRoot)
            Sigoc.stageRoot(info.sdkRoot)
        }
        cacheIdeInfo(target, info)
        return info
    }

    /**
     * Runs `sigoc doctor` once per IDE session and warns about failed checks
     * (a missing toolchain or sysroot), which would otherwise only show up as
     * build errors.
     */
    private fun checkInstallation(indicator: ProgressIndicator) {
        if (doctorChecked) return
        doctorChecked = true
        indicator.text = SigoBundle.message("configure.progress.doctor")
        val failed = try {
            Sigoc.doctor().filter { it.status == "FAIL" }
        } catch (e: SigocException) {
            LOG.info("sigoc doctor failed", e)
            return
        }
        if (failed.isNotEmpty()) {
            val items = failed.joinToString("") { "<li>${it.name}: ${StringUtil.escapeXmlEntities(it.detail)}</li>" }
            SigoNotifications.warning(project, SigoBundle.message("configure.doctor.failed", items))
        }
    }

    @Volatile
    private var doctorChecked = false

    internal fun resetDoctorCheck() {
        doctorChecked = false
        ideInfoCache.clear()
    }

    internal fun cacheIdeInfo(target: SigoTarget?, info: IdeInfo) {
        val cfg = target?.configFile?.takeIf { it.isNotBlank() } ?: return
        val path = runCatching { Paths.get(cfg).toAbsolutePath().normalize() }.getOrNull() ?: return
        val mtime = fileMtime(path) ?: return
        val norm = path.toString()
        val entry = CachedIdeInfo(mtime, info)
        ideInfoCache[TargetCacheKey(norm, target.core.orEmpty())] = entry
        if (info.core.isNotEmpty()) {
            ideInfoCache[TargetCacheKey(norm, info.core)] = entry
        }
    }

    internal fun lookupCachedIdeInfo(targetFile: Path, core: String = ""): IdeInfo? {
        val norm = targetFile.toAbsolutePath().normalize()
        val mtime = fileMtime(norm) ?: return null
        val cached = ideInfoCache[TargetCacheKey(norm.toString(), core)] ?: return null
        return if (cached.mtimeMillis == mtime) cached.info else null
    }

    /** Returns true if [targetFile] (and its matching core for [focusedFile], if multi-core) is already active. */
    internal fun isSameActiveTarget(targetFile: Path, focusedFile: Path?): Boolean {
        if (!sameNormalizedPath(state.configFile, targetFile)) return false
        val info = lastInfo ?: return true
        val desiredCore = matchingCore(info, focusedFile) ?: return true
        return desiredCore == state.core
    }

    /**
     * Switches the active target to [targetFile] (selecting the matching core for
     * [focusedFile] on multi-core AMP targets), using the in-memory `IdeInfo` cache
     * when fresh so tab switching between examples is instant. Call on the EDT.
     */
    internal fun activateTargetForFile(targetFile: Path, focusedFile: Path?) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (project.isDisposed || !state.configured) return
        val norm = targetFile.toAbsolutePath().normalize()

        if (sameNormalizedPath(state.configFile, norm)) {
            val info = lastInfo
            val desiredCore = info?.let { matchingCore(it, focusedFile) }
            if (desiredCore == null || desiredCore == state.core) {
                applyContext(SdkContext.SIGO)
                return
            }
            lookupCachedIdeInfo(norm, desiredCore)?.let { cached ->
                apply(SigoTarget(configFile = norm.toString(), core = desiredCore), cached, quiet = true)
                return
            }
            resolveTargetInBackground(norm, desiredCore, focusedFile)
            return
        }

        val cachedBase = lookupCachedIdeInfo(norm, "")
        if (cachedBase != null) {
            val desiredCore = matchingCore(cachedBase, focusedFile)
            if (desiredCore == null || desiredCore == cachedBase.core) {
                val core = desiredCore ?: cachedBase.core.takeIf { it.isNotEmpty() }
                apply(SigoTarget(configFile = norm.toString(), core = core), cachedBase, quiet = true)
                return
            }
            val cachedCore = lookupCachedIdeInfo(norm, desiredCore)
            if (cachedCore != null) {
                apply(SigoTarget(configFile = norm.toString(), core = desiredCore), cachedCore, quiet = true)
                return
            }
            resolveTargetInBackground(norm, desiredCore, focusedFile)
            return
        }

        resolveTargetInBackground(norm, null, focusedFile)
    }

    private fun resolveTargetInBackground(targetFile: Path, requestedCore: String?, focusedFile: Path?) {
        val generation = focusGeneration.incrementAndGet()
        val initialTarget = SigoTarget(configFile = targetFile.toString(), core = requestedCore)
        object : Task.Backgroundable(project, SigoBundle.message("configure.progress"), true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    var target = initialTarget
                    var info = resolve(target, indicator)
                    if (requestedCore == null && info.cores.size > 1) {
                        val desiredCore = matchingCore(info, focusedFile)
                        if (desiredCore != null && desiredCore != info.core) {
                            target = SigoTarget(configFile = targetFile.toString(), core = desiredCore)
                            info = resolve(target, indicator)
                        }
                    }
                    ApplicationManager.getApplication().invokeLater({
                        if (!project.isDisposed && sdkMode == SdkMode.AUTO && focusGeneration.get() == generation) {
                            apply(target, info, quiet = true)
                        }
                    }, project.disposed)
                } catch (e: SigocException) {
                    LOG.info("Auto-switching SiGo target to $targetFile failed: ${e.message}")
                }
            }
        }.queue()
    }

    private fun fileMtime(path: Path): Long? =
        runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrNull()

    private fun sameNormalizedPath(existing: String?, target: Path): Boolean {
        if (existing.isNullOrBlank()) return false
        val a = runCatching { Paths.get(existing).toAbsolutePath().normalize() }.getOrNull() ?: return false
        val b = target.toAbsolutePath().normalize()
        return a == b
    }

    /** Best-effort path to the host Go SDK (never a SiGo merged root), or null if unknown. */
    fun resolveHostGoRoot(): String? {
        val candidates = listOfNotNull(
            state.userGoRoot,
            state.hostGoRoot,
            lastInfo?.hostGoRoot,
            System.getenv("GOROOT"),
        )
        return candidates.firstOrNull { path ->
            path.isNotBlank() &&
                runCatching { Files.isDirectory(Paths.get(path)) }.getOrDefault(false) &&
                !SigoTerminalGoRoot.isSigoRoot(path)
        }
    }

    /**
     * Switches GoLand's GOROOT and build target to [context] (SiGo's staged SDK +
     * target tags, or the host Go SDK + host defaults). Must be called on the EDT.
     */
    fun applyContext(context: SdkContext) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (project.isDisposed || !state.configured) return
        focusGeneration.incrementAndGet()
        val s = state
        when (context) {
            SdkContext.SIGO -> {
                val root = s.sdkRoot?.takeIf { it.isNotBlank() } ?: return
                // Update build tags/OS/Arch before switching GOROOT so GoSdkService's
                // async library root update never runs against stale build constraints.
                if (appliedTags.isNotEmpty() || !s.appliedGoos.isNullOrEmpty() || !s.appliedGoarch.isNullOrEmpty()) {
                    GoIntegration.setBuildTarget(project, appliedTags, s.appliedGoos.orEmpty(), s.appliedGoarch.orEmpty())
                }
                val sdkChanged = GoIntegration.setSdkHome(project, root)
                if (sdkChanged) {
                    project.service<SigoEditorContextManager>().onSdkSwitched()
                }
                if (activeContext != SdkContext.SIGO) {
                    activeContext = SdkContext.SIGO
                    project.messageBus.syncPublisher(TOPIC).changed()
                }
            }
            SdkContext.HOST -> {
                val hostRoot = resolveHostGoRoot() ?: return
                val (defaultOs, defaultArch) = GoIntegration.defaultOsArch()
                val hostTags = s.userTags.orEmpty().split(' ').filter { it.isNotEmpty() }
                val hostOs = s.userGoos?.takeIf { it.isNotBlank() } ?: defaultOs
                val hostArch = s.userGoarch?.takeIf { it.isNotBlank() } ?: defaultArch
                GoIntegration.setBuildTarget(project, hostTags, hostOs, hostArch)
                val sdkChanged = GoIntegration.setSdkHome(project, hostRoot)
                if (sdkChanged) {
                    project.service<SigoEditorContextManager>().onSdkSwitched()
                }
                if (activeContext != SdkContext.HOST) {
                    activeContext = SdkContext.HOST
                    project.messageBus.syncPublisher(TOPIC).changed()
                }
            }
        }
    }

    private fun captureUserHostDefaults() {
        val s = state
        GoIntegration.sdkHome(project)?.takeUnless { SigoTerminalGoRoot.isSigoRoot(it) }?.let { s.userGoRoot = it }
        if (s.userGoos == null && s.userGoarch == null) {
            val module = ModuleManager.getInstance(project).modules.firstOrNull()
            if (module != null) {
                val tags = GoIntegration.customTags(module)
                if ("baremetal" !in tags) {
                    val (os, arch) = GoIntegration.osArch(module)
                    s.userTags = tags.joinToString(" ")
                    s.userGoos = os
                    s.userGoarch = arch
                }
            }
        }
    }

    private fun apply(target: SigoTarget?, info: IdeInfo, quiet: Boolean) {
        val s = state
        captureUserHostDefaults()
        if (info.hostGoRoot.isNotBlank() && !SigoTerminalGoRoot.isSigoRoot(info.hostGoRoot)) {
            s.hostGoRoot = info.hostGoRoot
        }
        lastInfo = info
        s.configured = true
        s.sdkRoot = info.sdkRoot
        s.sigoc = info.sigoc
        s.configFile = target?.configFile
        s.core = target?.core?.takeIf { it.isNotEmpty() } ?: info.core.takeIf { it.isNotEmpty() }
        s.cpu = target?.cpu
        s.float = target?.float
        if (info.targetError.isEmpty()) {
            s.appliedTags = info.activeTags.joinToString(" ")
            s.appliedGoos = info.goos
            s.appliedGoarch = info.goarch
            val activeCore = s.core
            s.appliedCpu = info.cores.firstOrNull { !activeCore.isNullOrEmpty() && it.name == activeCore }?.cpu
                ?.takeIf { it.isNotBlank() }
                ?: info.cores.firstOrNull()?.cpu?.takeIf { it.isNotBlank() }
                ?: target?.cpu?.takeIf { it.isNotBlank() }
        }

        // Respect the user's SDK mode override (Auto | Go | SiGo).
        val wantContext = when (sdkMode) {
            SdkMode.GO -> if (resolveHostGoRoot() != null) SdkContext.HOST else SdkContext.SIGO
            SdkMode.SIGO -> SdkContext.SIGO
            SdkMode.AUTO -> {
                val focusedFile = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
                val focusedContext = focusedFile?.let {
                    SigoFileClassifier.classify(it, sdkRoot = info.sdkRoot, hostGoRoot = resolveHostGoRoot())
                }
                if (quiet && focusedContext == SdkContext.HOST && resolveHostGoRoot() != null) {
                    SdkContext.HOST
                } else {
                    SdkContext.SIGO
                }
            }
        }
        activeContext = wantContext
        when (wantContext) {
            SdkContext.SIGO -> {
                if (info.targetError.isEmpty()) {
                    GoIntegration.setBuildTarget(project, info.activeTags, info.goos, info.goarch)
                }
                if (GoIntegration.setSdkHome(project, info.sdkRoot)) {
                    project.service<SigoEditorContextManager>().onSdkSwitched()
                }
            }
            SdkContext.HOST -> applyContext(SdkContext.HOST)
        }
        project.messageBus.syncPublisher(TOPIC).changed()

        SigoDirectives.getInstance().refresh()
        projectDir?.let { dir -> SigoTargetSchemas.refresh(project, target?.workDir(dir) ?: dir) }

        when {
            info.targetError.isNotEmpty() -> SigoNotifications.warning(
                project, SigoBundle.message("configure.no.target", info.sdkRoot, info.targetError)
            )
            !quiet -> SigoNotifications.info(
                project,
                SigoBundle.message("configure.done", activeTarget?.label(projectDir) ?: "", info.sdkRoot, info.activeTags.joinToString(" ")),
            )
        }
    }

    /** Makes [target] active and applies its tags. */
    fun selectTarget(target: SigoTarget) = configure(target, quiet = true)

    companion object {
        private val LOG = logger<SigoProjectService>()

        @Topic.ProjectLevel
        val TOPIC = Topic.create("SiGo project", Listener::class.java)

        fun getInstance(project: Project): SigoProjectService = project.service()

        /**
         * On a multi-core AMP target, returns the name of the core whose
         * `packageDir` contains [focusedFile] (longest prefix match), or null.
         */
        internal fun matchingCore(info: IdeInfo, focusedFile: Path?): String? {
            if (focusedFile == null || info.cores.size <= 1) return null
            val normFile = focusedFile.toAbsolutePath().normalize()
            val configParent = info.targetConfig.takeIf { it.isNotBlank() }
                ?.let { runCatching { Paths.get(it).toAbsolutePath().normalize().parent }.getOrNull() }
            return info.cores
                .filter { it.name.isNotBlank() && it.packageDir.isNotBlank() }
                .mapNotNull { core ->
                    val raw = runCatching { Paths.get(core.packageDir) }.getOrNull() ?: return@mapNotNull null
                    val dir = (if (raw.isAbsolute) raw else configParent?.resolve(raw))
                        ?.toAbsolutePath()?.normalize() ?: return@mapNotNull null
                    if (normFile.startsWith(dir)) core.name to dir.nameCount else null
                }
                .maxByOrNull { (_, depth) -> depth }
                ?.first
        }
    }
}
