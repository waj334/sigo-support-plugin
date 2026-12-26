package dev.sigo.plugin.project.wizard

import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.StartupManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.UserDataHolderEx
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.run.SigoRunConfiguration
import dev.sigo.plugin.run.SigoRunConfigurationType
import dev.sigo.plugin.run.SigoRunKind
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import dev.sigo.plugin.target.SigoTarget
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Creates a new SiGo project's files and sets the project up. */
object SigoProjectCreator {
    private val LOG = logger<SigoProjectCreator>()

    /** A project the wizard is creating: its directory and settings, until it is set up. */
    private data class Pending(val dir: Path, val settings: SigoNewProjectSettings)

    private val PENDING = Key.create<Pending>("sigo.newProject")

    /** Whether the wizard is setting [project] up, so the startup activity leaves it alone. */
    fun isNew(project: Project): Boolean = project.getUserData(PENDING) != null

    /**
     * Writes the project's files into [dir] (keeping any that exist). Once
     * [project] is open ([setUpIfNew], from the startup activity), go.mod is
     * written, the chip module required, the project configured and a debug
     * configuration added.
     */
    fun create(project: Project, dir: Path, settings: SigoNewProjectSettings) {
        writeFiles(dir, settings)
        project.putUserData(PENDING, Pending(dir, settings))
        if (StartupManager.getInstance(project).postStartupActivityPassed()) {
            setUpIfNew(project)
            return
        }
        // IDEA's wizard can call this while the startup activities run, after
        // ours looked for PENDING: once the wizard closes, an open project is
        // set up here. One that isn't open yet is left to the startup activity.
        ApplicationManager.getApplication().invokeLater({
            if (project.isOpen) setUpIfNew(project)
        }, ModalityState.nonModal(), project.disposed)
    }

    /** Sets up [project] if the wizard created it and it isn't yet. */
    fun setUpIfNew(project: Project) {
        val pending = project.getUserData(PENDING) ?: return
        // Taken once, whether the startup activity or create gets here first.
        val taken = (project as? UserDataHolderEx)?.replace(PENDING, pending, null)
            ?: true.also { project.putUserData(PENDING, null) }
        if (!taken) return
        setUp(project, pending.dir, pending.settings)
    }

    fun writeFiles(dir: Path, settings: SigoNewProjectSettings) {
        Files.createDirectories(dir)
        for ((name, text) in SigoProjectTemplate.files(settings, dir.fileName.toString())) {
            val file = dir.resolve(name)
            Files.createDirectories(file.parent)
            if (!Files.exists(file)) Files.writeString(file, text)
        }
    }

    private fun setUp(project: Project, dir: Path, settings: SigoNewProjectSettings) {
        object : Task.Backgroundable(project, SigoBundle.message("wizard.setup.progress"), false) {
            override fun run(indicator: ProgressIndicator) {
                val problems = mutableListOf<String>()
                try {
                    initModule(dir, settings, indicator)
                } catch (e: SigocException) {
                    LOG.info("Setting up the SiGo module failed", e)
                    problems += e.message.orEmpty()
                }
                VfsUtil.markDirtyAndRefresh(false, true, true, dir.toFile())
                ApplicationManager.getApplication().invokeLater({
                    val service = SigoProjectService.getInstance(project)
                    service.configure(SigoTarget(configFile = dir.resolve("target.yaml").toString()))
                    addDebugConfiguration(project, dir)
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir.resolve(SigoProjectTemplate.mainFile(settings)))?.let {
                        OpenFileDescriptor(project, it).navigate(true)
                    }
                    if (problems.isNotEmpty()) {
                        SigoNotifications.warning(project, SigoBundle.message("wizard.setup.failed", problems.joinToString("<br>")))
                    }
                }, project.disposed)
            }
        }.queue()
    }

    /**
     * Adds a SiGo debug configuration for the project, which builds, flashes
     * and debugs the status bar's target, and selects it.
     */
    internal fun addDebugConfiguration(project: Project, dir: Path): RunnerAndConfigurationSettings {
        val runManager = RunManager.getInstance(project)
        val factory = SigoRunConfigurationType.getInstance().factory(SigoRunKind.DEBUG)
        val settings = runManager.createConfiguration("", factory)
        (settings.configuration as SigoRunConfiguration).apply {
            options.workDir = dir.toString()
            options.useActiveTarget = true
            setGeneratedName()
        }
        runManager.addConfiguration(settings)
        runManager.selectedConfiguration = settings
        return settings
    }

    /**
     * Writes go.mod with the Go that sigoc builds with (`go mod init`), and
     * requires the newest chip module (`go get`). Without Go, go.mod is
     * written by hand and the chip requirement is left to the IDE's sync.
     */
    internal fun initModule(dir: Path, settings: SigoNewProjectSettings, indicator: ProgressIndicator) {
        val modulePath = SigoProjectTemplate.modulePath(settings, dir.fileName.toString())
        indicator.text = SigoBundle.message("wizard.setup.go")
        val go = try {
            goExecutable(dir)
        } catch (e: SigocException) {
            null
        }
        val modules = SigoProjectTemplate.modules(settings)
        val recommended = try {
            Sigoc.ideVersion().recommendedModules
        } catch (_: Exception) {
            emptyMap()
        }
        val moduleSpecs = modules.map { mod ->
            val ver = recommended[mod]?.takeIf { it.isNotBlank() } ?: "latest"
            "$mod@$ver"
        }

        val goMod = dir.resolve("go.mod")
        if (go == null) {
            if (!Files.exists(goMod)) Files.writeString(goMod, SigoProjectTemplate.fallbackGoMod(modulePath))
            throw SigocException(SigoBundle.message("wizard.setup.no.go", moduleSpecs.joinToString(" ")))
        }
        if (!Files.exists(goMod)) {
            val init = runGo(go, dir, "mod", "init", modulePath)
            if (init != null) {
                Files.writeString(goMod, SigoProjectTemplate.fallbackGoMod(modulePath))
                LOG.info("go mod init failed: $init")
            }
        }
        indicator.text = SigoBundle.message("wizard.setup.chip", modules.joinToString(", "))
        runGo(go, dir, "get", *moduleSpecs.toTypedArray())?.let {
            throw SigocException(SigoBundle.message("wizard.setup.get.failed", modules.joinToString(", "), it))
        }
        // go get marks the requirement indirect until a package imports it;
        // main.go does, which tidy sees.
        runGo(go, dir, "mod", "tidy")?.let { LOG.info("go mod tidy failed: $it") }
    }

    /** A go command, and the GOROOT it runs with (null: its own). */
    private data class GoTool(val exe: String, val goRoot: String?)

    /** The go command of the Go installation sigoc builds with, else go on PATH. */
    private fun goExecutable(dir: Path): GoTool {
        val exe = if (SystemInfo.isWindows) "go.exe" else "go"
        val hostRoot = Sigoc.ideInfo(dir, dir.resolve("target.yaml").toString(), null, null, null).hostGoRoot
        if (hostRoot.isNotEmpty()) {
            val go = Path.of(hostRoot, "bin", exe)
            if (Files.isRegularFile(go)) return GoTool(go.toString(), hostRoot)
        }
        System.getenv("PATH").orEmpty().split(File.pathSeparatorChar).filter { it.isNotBlank() }.forEach {
            val go = Path.of(it, exe)
            if (Files.isRegularFile(go) && Files.isExecutable(go)) return GoTool(go.toString(), null)
        }
        throw SigocException("Go not found")
    }

    /** Runs go with [args] in [dir]; returns null on success, else its error output. */
    private fun runGo(go: GoTool, dir: Path, vararg args: String): String? {
        val env = mutableMapOf("GOWORK" to "off", "GOFLAGS" to "-mod=mod")
        go.goRoot?.let { env["GOROOT"] = it }
        val cmd = GeneralCommandLine(go.exe).withParameters(*args).withWorkingDirectory(dir)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .withEnvironment(env)
        return try {
            val out = CapturingProcessHandler(cmd).runProcess(5 * 60_000)
            when {
                out.isTimeout -> "go ${args.joinToString(" ")} timed out"
                out.exitCode != 0 -> out.stderr.trim().ifEmpty { out.stdout.trim() }.ifEmpty { "exit status ${out.exitCode}" }
                else -> null
            }
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
    }
}
