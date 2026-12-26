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
import java.nio.file.Path
import java.nio.file.Paths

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
        var sigoc by string(null)
        /** The tags SiGo last wrote, space-separated. */
        var appliedTags by string(null)
        /** The project's Go SDK before SiGo set it: what terminals get as GOROOT (SigoTerminalGoRoot). */
        var userGoRoot by string(null)
        /** The status bar's debug backend (sigoc gdb -p); null: the run configuration's. */
        var debugger by string(null)
    }

    fun interface Listener {
        /** The active target, the SDK or the applied tags changed. */
        fun changed()
    }

    @Volatile
    private var lastInfo: IdeInfo? = null

    /** The last `sigoc ide info` for the active target, if any yet. */
    val info: IdeInfo? get() = lastInfo

    val projectDir: Path? get() = project.guessProjectDir()?.toNioPath()

    val isConfigured: Boolean get() = state.configured

    var declined: Boolean
        get() = state.declined
        set(value) {
            state.declined = value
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
    }

    private fun apply(target: SigoTarget?, info: IdeInfo, quiet: Boolean) {
        val s = state
        GoIntegration.sdkHome(project)?.takeUnless { SigoTerminalGoRoot.isSigoRoot(it) }?.let { s.userGoRoot = it }
        GoIntegration.setSdkHome(project, info.sdkRoot)
        lastInfo = info
        s.configured = true
        s.sdkRoot = info.sdkRoot
        s.sigoc = info.sigoc
        s.configFile = target?.configFile
        s.core = target?.core?.takeIf { it.isNotEmpty() } ?: info.core.takeIf { it.isNotEmpty() }
        s.cpu = target?.cpu
        s.float = target?.float
        if (info.targetError.isEmpty()) {
            GoIntegration.setBuildTarget(project, info.activeTags, info.goos, info.goarch)
            s.appliedTags = info.activeTags.joinToString(" ")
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
    }
}
